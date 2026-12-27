package com.finaxis.platform.payments.application.settlement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentChangeRecorder
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.treasury.TreasuryEnd
import com.finaxis.platform.payments.application.treasury.TreasuryTransferStore
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The bank accounts, mobile-money floats and cheque-clearing accounts money moves through (#568,
 * ADR 0067 M2, M3): one person proposes, a second approves or rejects, and the proposer may
 * withdraw. What an approval decided on never changes; its settings are edited, and it is closed
 * for good. Every method checks its permission first, tenant-wide.
 */
@Service
class SettlementAccountService(
    private val guard: PaymentPermissionGuard,
    private val accounts: SettlementAccountStore,
    private val checks: SettlementAccountChecks,
    private val decisions: SettlementAccountDecisions,
    private val changes: PaymentChangeRecorder,
    private val transfers: TreasuryTransferStore,
) {
    /** Proposes an account, which waits as `PENDING` for a second person. */
    @Transactional
    fun propose(
        actor: PaymentActor,
        proposal: SettlementProposal,
    ): SettlementAccount {
        val organisation = actor.organisationId
        require(actor, PaymentPermissions.SETTLEMENT_PROPOSE)
        checks.requireStorable(proposal)
        val ledger = checks.ledgerOf(organisation, proposal.mappingSetId)
        checks.requireActiveBranch(organisation, proposal.branchId)
        checks.requireSettings(organisation, proposal.settings, ledger.currencyCode)
        val account =
            try {
                accounts.insert(organisation, proposal, ledger, actor.actorId)
            } catch (ex: DataIntegrityViolationException) {
                throw refusal(ex)
            }
        changes.settlementProposed(actor.actorId, account)
        return account
    }

    /** Withdraws a pending account; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_PROPOSE)
        return decisions.withdraw(actor, accountId)
    }

    /** Approves a pending account another person proposed; see [SettlementAccountDecisions]. */
    @Transactional
    fun approve(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_APPROVE)
        return decisions.approve(actor, accountId)
    }

    /** Rejects a pending account another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: PaymentActor,
        accountId: UUID,
        reason: String?,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_APPROVE)
        return decisions.reject(actor, accountId, reason)
    }

    /**
     * Replaces the settings of an approved account, which decide nothing about where money is
     * booked and so need no second person. [rowVersion] is the one the caller read.
     */
    @Transactional
    fun updateSettings(
        actor: PaymentActor,
        accountId: UUID,
        rowVersion: Long,
        settings: SettlementSettings,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_PROPOSE)
        val before = lockApproved(actor, accountId)
        if (before.rowVersion != rowVersion) {
            conflict(
                PaymentErrors.SETTLEMENT_STALE,
                "The settlement account changed since it was read.",
            )
        }
        checks.requireSettings(actor.organisationId, settings, before.ledger.currencyCode)
        if (settings.statementExpected && !before.settings.statementExpected) {
            checks.requireOpenDay(actor.organisationId)
        }
        val after = accounts.updateSettings(before, settings, actor.actorId)
        changes.settlementUpdated(actor.actorId, before, after)
        return after
    }

    /**
     * Closes an approved account for good; its code is never used again. An account that still
     * pays a batch stays open until the batch is settled, rejected or withdrawn.
     */
    @Transactional
    fun close(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_APPROVE)
        val account = lockApproved(actor, accountId)
        // Preparing a batch holds the account, so none can start while this decides.
        if (accounts.isPayingOut(account)) {
            conflict(
                PaymentErrors.SETTLEMENT_PAYING_OUT,
                "A payout batch out of this account is not finished.",
            )
        }
        if (transfers.hasOpen(actor.organisationId, TreasuryEnd.Account(accountId))) {
            conflict(
                PaymentErrors.SETTLEMENT_IN_USE,
                "A transfer from or to this account is still open.",
            )
        }
        val closed = accounts.close(account, actor.actorId)
        changes.settlementClosed(actor.actorId, closed)
        return closed
    }

    /** One account of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        require(actor, PaymentPermissions.SETTLEMENT_VIEW)
        return accounts.find(actor.organisationId, accountId) ?: throw ResourceNotFoundException()
    }

    /** A page of the tenant's accounts by code. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: PaymentActor,
        status: SettlementAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<SettlementAccount> {
        require(actor, PaymentPermissions.SETTLEMENT_VIEW)
        requireValidPage(page, size)
        return accounts.list(actor.organisationId, status, page, size)
    }

    private fun lockApproved(
        actor: PaymentActor,
        accountId: UUID,
    ): SettlementAccount {
        val account =
            accounts.find(actor.organisationId, accountId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (account.status != SettlementAccountStatus.APPROVED) {
            conflict(
                PaymentErrors.SETTLEMENT_NOT_APPROVED,
                "The settlement account is not approved.",
            )
        }
        return account
    }

    /** What the database's refusal of a proposal means, or the refusal itself if it is another. */
    private fun refusal(ex: DataIntegrityViolationException): RuntimeException =
        when {
            ex.names(GL_ACCOUNT_KEY) -> {
                InvalidOperationException(
                    code = PaymentErrors.SETTLEMENT_CURRENCY,
                    safeDetail = "The mapped account is not in the functional currency.",
                    cause = ex,
                )
            }

            ex !is DuplicateKeyException -> {
                ex
            }

            ex.names(GL_ACCOUNT_INDEX) -> {
                ConflictException(
                    code = PaymentErrors.SETTLEMENT_GL_ACCOUNT_TAKEN,
                    safeDetail = "Another settlement account already uses this GL account.",
                    cause = ex,
                )
            }

            else -> {
                ConflictException(
                    code = PaymentErrors.SETTLEMENT_CODE_TAKEN,
                    safeDetail = "A settlement account with this code already exists.",
                    cause = ex,
                )
            }
        }

    /** Whether the database refused over [constraint]. */
    private fun DataIntegrityViolationException.names(constraint: String): Boolean =
        mostSpecificCause.message.orEmpty().contains(constraint)

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) {
        guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
    }

    private companion object {
        const val GL_ACCOUNT_INDEX = "uq_settlement_account_gl_account"
        const val GL_ACCOUNT_KEY = "fk_settlement_account_gl_account"
    }
}

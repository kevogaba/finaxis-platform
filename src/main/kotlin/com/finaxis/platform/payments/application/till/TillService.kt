package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentName
import com.finaxis.platform.payments.application.treasury.TreasuryEnd
import com.finaxis.platform.payments.application.treasury.TreasuryTransferStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillStatus
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** A till's new name and limit, for the version the caller read. */
data class UpdateTillCommand(
    val tillId: UUID,
    val rowVersion: Long,
    val name: String,
    val cashLimit: BigDecimal?,
)

/**
 * Sets up the tills and vaults of the tenant's branches (#570, ADR 0067 M10), one
 * person at the branch under `till.manage`. A till is created empty and closed empty, for good.
 */
@Service
@Transactional
@Suppress("LongParameterList") // Each is used directly.
class TillService(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val transfers: TreasuryTransferStore,
    private val auditService: AuditService,
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Creates an empty till or vault in an active branch, in the tenant's own currency. */
    fun create(
        actor: PaymentActor,
        till: NewTill,
    ): Till {
        val organisation = actor.organisationId
        val visibility = visibility(actor)
        if (!visibility.covers(till.branchId)) throw unseen(visibility)
        if (!CODE.matches(till.code)) {
            invalid(
                PaymentErrors.TILL_INVALID,
                "A till's code is 1 to 20 of A-Z, 0-9, _ and -, starting with a letter.",
            )
        }
        val currency =
            checkNotNull(tenants.functionalCurrency(organisation)) { "Unknown organisation." }
        requireSettings(till.kind, till.name, till.cashLimit, currency)
        if (tenants.lockBranchIsActive(organisation, till.branchId) != true) {
            invalid(PaymentErrors.TILL_BRANCH, "The branch is not an active branch.")
        }
        val created =
            try {
                tills.insert(organisation, till, currency, actor.actorId)
            } catch (duplicate: DuplicateKeyException) {
                throw duplicate.asTillConflict()
            }
        recorded(
            PaymentAuditActions.TILL_CREATE,
            actor,
            created,
            listOf(
                ColumnChange.added("branch_id", created.branchId),
                ColumnChange.added("code", created.code),
                ColumnChange.added("name", created.name),
                ColumnChange.added("kind", created.kind),
                ColumnChange.added("cash_limit", created.cashLimit),
                ColumnChange.added("status", created.status),
            ),
        )
        return created
    }

    /** Changes a till's name and limit. A lower limit may leave it over the limit. */
    fun update(
        actor: PaymentActor,
        command: UpdateTillCommand,
    ): Till {
        val till = lockActive(actor, command.tillId)
        if (till.rowVersion != command.rowVersion) {
            conflict(PaymentErrors.TILL_STALE, "The till changed since it was read.")
        }
        requireSettings(till.kind, command.name, command.cashLimit, till.currencyCode)
        val after = tills.update(till, command.name, command.cashLimit, actor.actorId)
        recorded(
            PaymentAuditActions.TILL_UPDATE,
            actor,
            after,
            listOf(
                ColumnChange.modified("name", till.name, after.name),
                ColumnChange.modified("cash_limit", till.cashLimit, after.cashLimit),
            ),
        )
        return after
    }

    /**
     * Closes a till that is empty, in nobody's hands and at no end of an open transfer: what it
     * sent may still come back. Its code is never used again.
     */
    fun close(
        actor: PaymentActor,
        tillId: UUID,
    ): Till {
        val till = lockActive(actor, tillId)
        if (sessions.hasLive(actor.organisationId, tillId)) {
            conflict(PaymentErrors.TILL_IN_SESSION, "The till has a session that is not closed.")
        }
        if (till.cashBalance.signum() != 0) {
            conflict(PaymentErrors.TILL_NOT_EMPTY, "The till still holds cash.")
        }
        if (transfers.hasOpen(actor.organisationId, TreasuryEnd.Vault(tillId))) {
            conflict(PaymentErrors.TILL_IN_USE, "A transfer from or to this till is still open.")
        }
        val after = tills.close(till, actor.actorId)
        recorded(
            PaymentAuditActions.TILL_CLOSE,
            actor,
            after,
            listOf(ColumnChange.modified("status", till.status, after.status)),
        )
        return after
    }

    private fun lockActive(
        actor: PaymentActor,
        tillId: UUID,
    ): Till {
        val visibility = visibility(actor)
        val till =
            tills
                .lock(actor.organisationId, setOf(tillId))
                .singleOrNull()
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        if (till.status != TillStatus.ACTIVE) {
            conflict(PaymentErrors.TILL_CLOSED, "The till is closed.")
        }
        return till
    }

    private fun requireSettings(
        kind: TillKind,
        name: String,
        cashLimit: BigDecimal?,
        currencyCode: String,
    ) {
        requirePaymentName(name)
        val admissible =
            if (cashLimit == null) {
                kind == TillKind.VAULT
            } else {
                cashLimit.signum() > 0 && PaymentAmounts.fits(cashLimit, currencyCode)
            }
        if (!admissible) {
            invalid(
                PaymentErrors.TILL_INVALID,
                "A limit is positive and fits the currency; only a vault may have none.",
            )
        }
    }

    private fun visibility(actor: PaymentActor) =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.TILL_MANAGE,
        )

    private fun DuplicateKeyException.asTillConflict(): RuntimeException =
        if (mostSpecificCause.message.orEmpty().contains(VAULT_INDEX)) {
            ConflictException(
                code = PaymentErrors.VAULT_EXISTS,
                safeDetail = "The branch already has an active vault.",
            )
        } else {
            ConflictException(
                code = PaymentErrors.TILL_CODE_TAKEN,
                safeDetail = "A till of this code exists.",
            )
        }

    private fun recorded(
        action: String,
        actor: PaymentActor,
        till: Till,
        columns: List<ColumnChange>,
    ) {
        auditService.record(PaymentAuditCommands.till(action, actor.actorId, till))
        recorder.record(
            ConfigurationChange(
                organisationId = till.organisationId,
                actorId = actor.actorId,
                module = "payments",
                entityType = "TILL",
                entityId = till.id,
                tableAffected = "till",
                columns = columns,
            ),
        )
    }

    private companion object {
        val CODE = Regex("[A-Z][A-Z0-9_-]{0,19}")
        const val VAULT_INDEX = "uq_till_active_vault"
    }
}

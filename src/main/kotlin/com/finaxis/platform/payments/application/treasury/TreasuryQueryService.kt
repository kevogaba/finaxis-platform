package com.finaxis.platform.payments.application.treasury

import com.finaxis.platform.accounting.LedgerAccountBalances
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentBranchVisibility
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.FloatPosition
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What a settlement account holds against the limits it was given. */
data class AccountFloat(
    val account: SettlementAccount,
    val balance: BigDecimal,
    val position: FloatPosition,
)

/**
 * The reads of treasury (#576): the transfers, in the branches where the caller holds `till.view`
 * at either end, and what an account holds, for who may read settlement accounts.
 */
@Service
@Transactional(readOnly = true)
class TreasuryQueryService(
    private val guard: PaymentPermissionGuard,
    private val transfers: TreasuryTransferStore,
    private val accounts: SettlementAccountStore,
    private val balances: LedgerAccountBalances,
) {
    /** A page of transfers, latest first. */
    @GatedRead
    fun transfers(
        actor: PaymentActor,
        filter: TreasuryTransferFilter,
        page: Int,
        size: Int,
    ): PaymentPage<TreasuryTransfer> {
        val visibility = visibility(actor)
        requireValidPage(page, size)
        return transfers.list(actor.organisationId, filter, visibility.restriction, page, size)
    }

    /** One transfer. */
    @GatedRead
    fun transfer(
        actor: PaymentActor,
        transferId: UUID,
    ): TreasuryTransfer {
        val visibility = visibility(actor)
        return transfers.findVisible(actor.organisationId, transferId, visibility.restriction)
            ?: throw unseen(visibility)
    }

    /** What the account holds in the books at the end of the business date. */
    @GatedRead
    fun float(
        actor: PaymentActor,
        settlementAccountId: UUID,
    ): AccountFloat {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.SETTLEMENT_VIEW,
        )
        val account =
            accounts.find(actor.organisationId, settlementAccountId)
                ?: throw ResourceNotFoundException()
        val balance =
            balances.current(actor.organisationId, account.ledger.glAccountId) ?: BigDecimal.ZERO
        val (minimum, maximum) = account.settings.run { floatMinimum to floatMaximum }
        return AccountFloat(account, balance, FloatPosition.of(balance, minimum, maximum))
    }

    private fun visibility(actor: PaymentActor): PaymentBranchVisibility {
        val visibility =
            guard.branchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.TILL_VIEW,
            )
        if (visibility.restriction?.isEmpty() == true) {
            throw MissingPermissionException(PaymentPermissions.TILL_VIEW)
        }
        return visibility
    }
}

package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProductErrors
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Money a decision of the society takes from an account or puts back, named for good. */
data class DecidedMovement(
    val type: DepositMovementType,
    val event: DepositPostingEvent,
    /** Always positive; [DepositRemovals] signs it. */
    val amount: BigDecimal,
    val reference: String,
    /** The business date the caller holds. */
    val today: LocalDate,
    val actorId: UUID,
) {
    override fun toString(): String = "DecidedMovement(type=$type, event=$event)"
}

/**
 * Moves what a second person decided on, not the member (#599): the balance of unclaimed savings,
 * what a member who came back gets again, the refund of one who leaves and what pays a loan (#600).
 * The caller holds the account and has judged the act; the mapping set of the product's terms in
 * force posts it, once it is seen to map the event.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class DepositRemovals(
    private val versions: DepositProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val positions: DepositPositionStore,
    private val ledger: DepositLedgerPosting,
    private val auditService: AuditService,
) {
    /** Takes [movement] out of the locked [account]. */
    fun remove(
        account: DepositAccount,
        movement: DecidedMovement,
    ): DepositMovement = move(account, movement, movement.amount.negate(), post(account, movement))

    /** Takes [movement] out of the locked [account] for a loan kept in [loanBranchId]. */
    fun payLoan(
        account: DepositAccount,
        movement: DecidedMovement,
        loanBranchId: UUID,
    ): PostingReceipt {
        val receipt = ledger.payLoan(posting(account, movement), loanBranchId)
        move(account, movement, movement.amount.negate(), receipt)
        return receipt
    }

    /** Puts [movement] into the locked [account]. */
    fun putBack(
        account: DepositAccount,
        movement: DecidedMovement,
    ): DepositMovement = move(account, movement, movement.amount, post(account, movement))

    /**
     * Posts [movement] for [account], which may be closed: the money is no longer in it, so nothing
     * moves there.
     */
    fun postOnly(
        account: DepositAccount,
        movement: DecidedMovement,
    ): PostingReceipt {
        val receipt = post(account, movement)
        check(!receipt.replayed) { "The ledger holds a decision that was not recorded." }
        return receipt
    }

    private fun move(
        account: DepositAccount,
        movement: DecidedMovement,
        signed: BigDecimal,
        receipt: PostingReceipt,
    ): DepositMovement {
        check(!receipt.replayed) { "The ledger holds a decision that has no movement." }
        val applied =
            positions.apply(
                account,
                NewDepositMovement(
                    type = movement.type,
                    amount = signed,
                    valueDate = receipt.businessDate,
                    sourceReference = movement.reference,
                    journalEntryId = receipt.journalEntryId,
                    actorId = movement.actorId,
                ),
            )
        auditService.record(
            DepositAuditCommands.moved(
                DepositAuditActions.MOVEMENT_DECIDED,
                movement.actorId,
                account,
                applied,
            ),
        )
        return applied
    }

    private fun post(
        account: DepositAccount,
        movement: DecidedMovement,
    ): PostingReceipt = ledger.post(posting(account, movement))

    private fun posting(
        account: DepositAccount,
        movement: DecidedMovement,
    ): DepositPosting {
        check(movement.amount.signum() > 0) { "Nothing is moved." }
        return DepositPosting(
            account = account,
            event = movement.event,
            amount = movement.amount,
            reference = movement.reference,
            mappingSetId = mappingSetFor(account, movement),
            actorId = movement.actorId,
        )
    }

    /** These events are not asked for when terms are approved: most societies never need them. */
    private fun mappingSetFor(
        account: DepositAccount,
        movement: DecidedMovement,
    ): UUID {
        val organisationId = account.organisationId
        val set =
            versions
                .inForce(
                    FamilyScope(organisationId, account.family),
                    account.depositProductId,
                    movement.today,
                )?.terms
                ?.mappingSetId
                ?: conflict(
                    DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                    "No approved terms of the product are in force.",
                )
        mappingSets.requireCovers(
            organisationId = organisationId,
            mappingSetId = set,
            eventCodes = setOf(movement.event.name),
            productClass = account.productType.name,
            date = movement.today,
        )
        val policy = FamilyPolicy.of(account.family)
        val role = policy.controlRole
        val kind = policy.controlKind
        if (!mappingSets.mapsControl(organisationId, set, role, kind)) {
            conflict(
                DepositProductErrors.CONTROL_ACCOUNT_WRONG,
                "The mapping set must map ${role.name} to the ${kind.name} control account.",
            )
        }
        return set
    }
}

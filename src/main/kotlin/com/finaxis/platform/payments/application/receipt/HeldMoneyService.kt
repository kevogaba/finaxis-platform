package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.application.payout.PayoutStore
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Held money of a member to give back. */
data class PayHeldMoneyBack(
    val memberId: UUID,
    /** The branch whose books hold it. */
    val branchId: UUID,
    val amount: BigDecimal,
    /** The caller's own name for the act, so that a repeat pays it once. */
    val reference: String,
    /** Null for the way the member prefers. */
    val channel: PayoutChannel?,
) {
    override fun toString(): String = "PayHeldMoneyBack(memberId=$memberId)"
}

/** The amount to pay back, at the minor unit, and its currency. */
private data class HeldAmount(
    val amount: BigDecimal,
    val currencyCode: String,
)

/** Requires that at least [amount] is held for the member in [branchId]. */
internal fun ReceiptStore.requireHeld(
    organisationId: UUID,
    memberId: UUID,
    branchId: UUID,
    amount: BigDecimal,
) {
    val held =
        heldFor(organisationId, memberId).firstOrNull { it.branchId == branchId }?.amount
            ?: BigDecimal.ZERO
    if (held < amount) {
        conflict(
            PaymentErrors.HELD_MONEY_INSUFFICIENT,
            "The society holds less than this for the member in this branch.",
        )
    }
}

/**
 * Pays a member back what the society holds for them (#573, ADR 0067 M6), as a payout like any
 * product's: it is batched and approved, or cancelled, where payouts are. It serves an applicant
 * whose application was refused and a member who has left too.
 *
 * Locks: the member, then the business date.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class HeldMoneyService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
    private val dispatcher: PayoutDispatcher,
    private val payouts: PayoutStore,
    private val auditService: AuditService,
) {
    /** Moves the money to payouts clearing and asks for the payout, once for each reference. */
    fun payBack(
        actor: PaymentActor,
        command: PayHeldMoneyBack,
    ): Payout {
        val organisation = actor.organisationId
        requireBranch(actor, command.branchId)
        val currency = checks.currencyOf(organisation)
        val amount = checks.amount(command.amount, currency)
        val reference = "$PREFIX${checks.reference(command.reference)}"
        checks.holdMember(actor, command.memberId)
        payouts.findBySource(organisation, TillCash.SOURCE_MODULE, reference)?.let {
            if (!it.isFor(command, amount)) {
                conflict(
                    PaymentErrors.PAYOUT_SOURCE_CONFLICT,
                    "This reference was used for another payout.",
                )
            }
            return it
        }
        checks.openDay(organisation)
        receipts.requireHeld(organisation, command.memberId, command.branchId, amount)
        val ticket =
            actingFor(organisation, actor.actorId, command.branchId) {
                val journal =
                    posting.post(
                        entry(actor, command, HeldAmount(amount, currency), reference),
                    )
                dispatcher.dispatch(
                    PayoutRequest(
                        organisationId = organisation,
                        actorId = actor.actorId,
                        sourceModule = TillCash.SOURCE_MODULE,
                        sourceReference = reference,
                        memberId = command.memberId,
                        branchId = command.branchId,
                        amount = amount,
                        currencyCode = currency,
                        channel = command.channel,
                        sourceJournalId = journal.journalEntryId,
                    ),
                )
            }
        val payout = checkNotNull(payouts.find(organisation, ticket.payoutId))
        auditService.record(
            PayoutAuditCommands.payout(
                PaymentAuditActions.HELD_MONEY_PAY_OUT,
                actor.actorId,
                payout,
            ),
        )
        return payout
    }

    /** What leaves held money for payouts clearing. */
    private fun entry(
        actor: PaymentActor,
        command: PayHeldMoneyBack,
        money: HeldAmount,
        reference: String,
    ) = ReceiptEntry(
        organisationId = actor.organisationId,
        actorId = actor.actorId,
        branchId = command.branchId,
        event = PaymentPostingEvent.HELD_MONEY_PAYOUT,
        mappingSetId = posting.tenantSet(actor.organisationId),
        sourceId = uuidV7(), // The payout has no id before it is dispatched.
        key = reference,
        amount = money.amount,
        currencyCode = money.currencyCode,
        facts =
            listOf(
                ReceiptFact(
                    ReceiptAllocating.HELD,
                    command.branchId,
                    command.memberId.toString(),
                ),
            ),
        narrative = "Money held for a member, paid back",
    )

    private fun requireBranch(
        actor: PaymentActor,
        branchId: UUID,
    ) {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.PAYOUT_PREPARE,
            )
        if (!visibility.covers(branchId)) throw unseen(visibility)
    }

    private fun Payout.isFor(
        command: PayHeldMoneyBack,
        amount: BigDecimal,
    ): Boolean =
        memberId == command.memberId &&
            branchId == command.branchId &&
            this.amount.compareTo(amount) == 0

    private companion object {
        /** Keeps the references of held money apart from any other payout of this module. */
        const val PREFIX = "held-money:"
    }
}

/**
 * Takes held money back when its payout is cancelled or fails (#573): the member is owed it again,
 * because a payout that is over in that way no longer counts against what is held.
 */
@Component
class HeldMoneyPayoutSource(
    private val posting: ReceiptPosting,
) : PayoutSource {
    override val sourceModule: String = TillCash.SOURCE_MODULE

    @Transactional(propagation = Propagation.MANDATORY)
    override fun returned(payout: ReturnedPayout) {
        posting.reverse(
            organisationId = payout.organisationId,
            actorId = payout.actorId,
            branchId = payout.branchId,
            journalId = payout.sourceJournalId,
            reason = "The payout did not reach the member",
        )
    }
}

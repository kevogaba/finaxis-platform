package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.ReceiptAuditCommands
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.allocation.AllocationPlanner
import com.finaxis.platform.payments.application.allocation.AllocationRequest
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.suspense.SuspenseKeeping
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PaymentReferences
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptSplit
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.receiptChannel
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Money a person says arrived. Text of the payer is personal data: [toString] shows neither. */
data class RecordReceipt(
    val settlementAccountId: UUID,
    /** Null when nobody knows who paid: the money then waits in suspense (M8). */
    val memberId: UUID?,
    val amount: BigDecimal,
    /** The bank's or provider's own reference. */
    val reference: String,
    /** The day the bank or provider says it moved; the business date when null. */
    val valueDate: LocalDate?,
    val payerReference: String?,
    /** Null to follow the by-laws. */
    val split: RequestedSplit?,
) {
    override fun toString(): String = "RecordReceipt(settlementAccountId=$settlementAccountId)"
}

/** Held money of a member to apply. */
data class ApplyHeldMoney(
    val memberId: UUID,
    /** The branch whose books hold it. */
    val branchId: UUID,
    val amount: BigDecimal,
    /** The caller's own name for the act, so that a repeat applies it once. */
    val reference: String,
    val split: RequestedSplit?,
) {
    override fun toString(): String = "ApplyHeldMoney(memberId=$memberId)"
}

/** A receipt and its parts. */
data class ReceiptWithParts(
    val receipt: Receipt,
    val parts: List<ReceiptPart>,
)

/** What is known of the money of a receipt before any of it is posted. */
internal data class IncomingMoney(
    val actor: PaymentActor,
    val memberId: UUID?,
    val branchId: UUID,
    val account: SettlementAccount?,
    val amount: BigDecimal,
    val currencyCode: String,
    val reference: String,
    val split: RequestedSplit?,
)

/** How the money itself is posted, and what the receipt says of it. */
private data class Booking(
    val channel: ReceiptChannel,
    val businessDate: LocalDate,
    val valueDate: LocalDate,
    val payerReference: String?,
    val event: PaymentPostingEvent,
    val mappingSetId: UUID,
) {
    override fun toString(): String = "Booking(channel=$channel)"
}

/** What a receipt must satisfy before anything is posted. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptChecks(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val standings: MemberStandings,
    private val accounts: SettlementAccountStore,
) {
    /** The account, in a branch where [actor] may record receipts. */
    fun accountFor(
        actor: PaymentActor,
        id: UUID,
    ): SettlementAccount {
        val visibility = visibility(actor)
        return accounts
            .find(actor.organisationId, id)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }

    /** Holds the member until the transaction ends and says where they stand. */
    fun holdMember(
        actor: PaymentActor,
        memberId: UUID,
    ): MemberStandingStatus =
        standings.lockForAct(actor.organisationId, memberId)?.status
            ?: throw ResourceNotFoundException()

    /** The open business date, held so until the transaction ends. */
    fun openDay(organisationId: UUID): LocalDate =
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")

    /** Requires an account in use that takes money of a kind a person records. */
    fun requireReceiving(account: SettlementAccount): ReceiptChannel {
        if (account.status != SettlementAccountStatus.APPROVED) {
            conflict(PaymentErrors.SETTLEMENT_NOT_APPROVED, "The settlement account is not in use.")
        }
        return account.kind.receiptChannel()
            ?: invalid(
                PaymentErrors.RECEIPT_ACCOUNT_INVALID,
                "Only a bank account or a mobile-money float receives money here.",
            )
    }

    /** The tenant's functional currency. */
    fun currencyOf(organisationId: UUID): String =
        checkNotNull(tenants.functionalCurrency(organisationId)) { "Unknown organisation." }

    /** [amount] at the minor unit, once it is positive and fits the currency. */
    fun amount(
        amount: BigDecimal,
        currencyCode: String,
    ): BigDecimal {
        if (amount.signum() <= 0 || !PaymentAmounts.fits(amount, currencyCode)) {
            invalid(PaymentErrors.AMOUNT_INVALID, "The amount is positive and fits the currency.")
        }
        return PaymentAmounts.atMinorUnit(amount, currencyCode)
    }

    /** [text] in the one form in which two references are compared. */
    fun reference(text: String): String =
        PaymentReferences.normalised(text)
            ?: invalid(
                PaymentErrors.RECEIPT_REFERENCE_INVALID,
                "A reference is 1 to 100 characters.",
            )

    private fun visibility(actor: PaymentActor) =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.RECEIPT_RECORD,
        )
}

/**
 * Records money received and what it pays (#573, ADR 0067 M5 to M7), and applies money already
 * held. The receipt, the settlement posting and every part are one posting transaction, which the
 * route opens. The act is authorised at the branch that holds the money, and everything is posted
 * under a context for that branch.
 *
 * Locks: the member, the business date, then what each product locks.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of two acts; each is used directly.
class ReceiptService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val planner: AllocationPlanner,
    private val posting: ReceiptPosting,
    private val allocating: ReceiptAllocating,
    private val suspense: SuspenseKeeping,
    private val receipts: ReceiptStore,
    private val auditService: AuditService,
) {
    /**
     * Records money that arrived in a settlement account, in suspense when no member is named. A
     * repeat of a reference with the same facts answers with the first receipt and writes nothing.
     */
    fun record(
        actor: PaymentActor,
        command: RecordReceipt,
    ): ReceiptWithParts {
        val account = checks.accountFor(actor, command.settlementAccountId)
        val currency = account.ledger.currencyCode
        val money =
            IncomingMoney(
                actor = actor,
                memberId = command.memberId,
                branchId = account.branchId,
                account = account,
                amount = checks.amount(command.amount, currency),
                currencyCode = currency,
                reference = checks.reference(command.reference),
                split = command.split,
            )
        requirePayerReference(command.payerReference)
        if (command.memberId == null && command.split != null) {
            invalid(PaymentErrors.SPLIT_WITHOUT_MEMBER, "Only a member's money is split.")
        }
        val standing = command.memberId?.let { checks.holdMember(actor, it) }
        replayOf(money)?.let { return it }
        requireStaying(standing)
        val channel = checks.requireReceiving(account)
        val today = checks.openDay(actor.organisationId)
        val valueDate = valueDateOf(command, today)
        posting.requireClearing(actor.organisationId, account.mappingSetId)
        return book(
            money,
            command.memberId?.let { planFor(money, today, it) },
            Booking(
                channel = channel,
                businessDate = today,
                valueDate = valueDate,
                payerReference = command.payerReference?.trim(),
                event = PaymentPostingEvent.RECEIPT_RECORDED,
                mappingSetId = account.mappingSetId,
            ),
        )
    }

    /**
     * Applies money the society holds for a member to what they owe. All of it has to be applied:
     * what nothing takes simply stays held, so it is not asked for.
     */
    fun applyHeld(
        actor: PaymentActor,
        command: ApplyHeldMoney,
    ): ReceiptWithParts {
        requireBranch(actor, command.branchId)
        val organisation = actor.organisationId
        val currency = checks.currencyOf(organisation)
        val money =
            IncomingMoney(
                actor = actor,
                memberId = command.memberId,
                branchId = command.branchId,
                account = null,
                amount = checks.amount(command.amount, currency),
                currencyCode = currency,
                reference = checks.reference(command.reference),
                split = command.split,
            )
        val standing = checks.holdMember(actor, command.memberId)
        replayOf(money)?.let { return it }
        requireStaying(standing)
        val today = checks.openDay(organisation)
        receipts.requireHeld(organisation, command.memberId, command.branchId, money.amount)
        val plan = planFor(money, today, command.memberId)
        if (plan.held.signum() > 0) notApplied()
        val stored =
            book(
                money,
                plan,
                Booking(
                    channel = ReceiptChannel.INTERNAL,
                    businessDate = today,
                    valueDate = today,
                    payerReference = null,
                    event = PaymentPostingEvent.HELD_MONEY_APPLIED,
                    mappingSetId = posting.tenantSet(organisation),
                ),
            )
        if (stored.parts.any { it.type.obligation() == null }) notApplied()
        return stored
    }

    private fun requireBranch(
        actor: PaymentActor,
        branchId: UUID,
    ) {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.RECEIPT_RECORD,
            )
        if (!visibility.covers(branchId)) throw unseen(visibility)
    }

    /** Posts the money itself, then the receipt it names and everything it pays. */
    private fun book(
        money: IncomingMoney,
        plan: AllocationPlan?,
        booking: Booking,
    ): ReceiptWithParts {
        val actor = money.actor
        return actingFor(actor.organisationId, actor.actorId, money.branchId) {
            val id = uuidV7() // The posting that comes first names the receipt.
            val number = receipts.nextNumber(actor.organisationId)
            val journal = posting.post(entry(money, id, number, booking)).journalEntryId
            store(
                money,
                plan,
                NewReceipt(
                    id = id,
                    number = number,
                    channel = booking.channel,
                    branchId = money.branchId,
                    settlementAccountId = money.account?.id,
                    memberId = money.memberId,
                    amount = money.amount,
                    currencyCode = money.currencyCode,
                    businessDate = booking.businessDate,
                    valueDate = booking.valueDate,
                    reference = money.reference,
                    payerReference = booking.payerReference,
                    split = splitOf(money),
                    settlementJournalId = journal,
                ),
            )
        }
    }

    private fun store(
        money: IncomingMoney,
        plan: AllocationPlan?,
        new: NewReceipt,
    ): ReceiptWithParts {
        val actor = money.actor
        val receipt =
            try {
                receipts.insert(actor.organisationId, new, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                // Another request recorded it meanwhile; a repeat of this one finds it.
                throw ConflictException(
                    code = PaymentErrors.RECEIPT_CONFLICT,
                    safeDetail = "This reference was recorded at the same moment.",
                    cause = ex,
                )
            }
        if (plan == null) {
            suspense.open(receipt, new.businessDate, actor.actorId)
        } else {
            val tenantSet = posting.tenantSet(actor.organisationId)
            allocating.carryOut(receipt, plan, actor.actorId, tenantSet)
        }
        val parts = receipts.partsOf(receipt)
        auditService.record(ReceiptAuditCommands.recorded(actor.actorId, receipt, parts))
        return ReceiptWithParts(receipt, parts)
    }

    /** The receipt a repeat answers with, null when the reference is new. */
    private fun replayOf(money: IncomingMoney): ReceiptWithParts? {
        val organisation = money.actor.organisationId
        val known =
            receipts.findByReference(organisation, money.account?.id, money.reference)
                ?: return null
        val parts = receipts.partsOf(known)
        val same =
            known.memberId == money.memberId &&
                known.branchId == money.branchId &&
                known.amount.compareTo(money.amount) == 0 &&
                known.isSplitAs(money.split, parts)
        if (!same) {
            conflict(
                PaymentErrors.RECEIPT_CONFLICT,
                "This reference was recorded before, with other facts.",
            )
        }
        return ReceiptWithParts(known, parts)
    }

    private fun Receipt.isSplitAs(
        asked: RequestedSplit?,
        parts: List<ReceiptPart>,
    ): Boolean =
        if (asked == null) {
            split != ReceiptSplit.EXPLICIT
        } else {
            split == ReceiptSplit.EXPLICIT &&
                asked.parts
                    .map { Triple(it.type, it.reference, it.amount.stripTrailingZeros()) }
                    .toSet() ==
                parts
                    .mapNotNull { part ->
                        part.type.obligation()?.let {
                            Triple(it, part.reference, part.amount.stripTrailingZeros())
                        }
                    }.toSet()
        }

    private fun planFor(
        money: IncomingMoney,
        today: LocalDate,
        memberId: UUID,
    ): AllocationPlan =
        planner.plan(
            AllocationRequest(
                query = ObligationQuery(money.actor.organisationId, memberId, today),
                amount = money.amount,
                currencyCode = money.currencyCode,
                split = money.split,
            ),
        )

    private fun entry(
        money: IncomingMoney,
        receiptId: UUID,
        number: String,
        booking: Booking,
    ): ReceiptEntry {
        val held = money.account == null
        return ReceiptEntry(
            organisationId = money.actor.organisationId,
            actorId = money.actor.actorId,
            branchId = money.branchId,
            event = booking.event,
            mappingSetId = booking.mappingSetId,
            sourceId = receiptId,
            key = "receipt:$receiptId",
            amount = money.amount,
            currencyCode = money.currencyCode,
            facts =
                listOf(
                    if (held) {
                        ReceiptFact(
                            ReceiptAllocating.HELD,
                            money.branchId,
                            money.memberId.toString(),
                        )
                    } else {
                        ReceiptFact(RECEIVED, money.branchId, number)
                    },
                ),
            narrative = if (held) "Receipt $number, from money held" else "Receipt $number",
        )
    }

    private fun valueDateOf(
        command: RecordReceipt,
        today: LocalDate,
    ): LocalDate {
        val stated = command.valueDate ?: today
        if (stated > today || stated < EARLIEST) {
            invalid(
                PaymentErrors.RECEIPT_VALUE_DATE,
                "The day the money moved is not after the business date.",
            )
        }
        return stated
    }

    private fun splitOf(money: IncomingMoney): ReceiptSplit? =
        when {
            money.memberId == null -> null
            money.split == null -> ReceiptSplit.PRIORITY
            else -> ReceiptSplit.EXPLICIT
        }

    private fun requireStaying(standing: MemberStandingStatus?) {
        if (standing == MemberStandingStatus.EXITED) {
            conflict(PaymentErrors.RECEIPT_MEMBER_LEFT, "The member has left the society.")
        }
    }

    private fun requirePayerReference(text: String?) {
        if (text != null && (text.isBlank() || text.length > MAX_PAYER_REFERENCE)) {
            invalid(
                PaymentErrors.RECEIPT_PAYER_INVALID,
                "What the payer gave is 1 to $MAX_PAYER_REFERENCE characters.",
            )
        }
    }

    private fun notApplied(): Nothing =
        conflict(
            PaymentErrors.HELD_MONEY_NOT_APPLIED,
            "The member owes less than this, or a product cannot take it; ask for less.",
        )

    private companion object {
        const val RECEIVED = "RECEIVED"
        const val MAX_PAYER_REFERENCE = 200
        val EARLIEST: LocalDate = LocalDate.of(1900, 1, 1)
    }
}

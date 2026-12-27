package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import com.finaxis.platform.payments.domain.PaymentReferences
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.RequestedSplit
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.receiptChannel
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
    /** The employer that paid it for its staff (M15); then no member and no split. */
    val employerId: UUID?,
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

/** What a receipt must satisfy before anything is posted. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptChecks(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val standings: MemberStandings,
    private val accounts: SettlementAccountStore,
    private val payroll: CheckOffPayroll,
) {
    /** Requires an employer of the tenant; one no longer in use may still pay what it owes. */
    fun requireEmployer(
        organisationId: UUID,
        employerId: UUID,
    ) {
        payroll.employer(organisationId, employerId) ?: throw ResourceNotFoundException()
    }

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

    /** Refuses the money of a member who left the society. */
    fun requireStaying(standing: MemberStandingStatus?) {
        if (standing == MemberStandingStatus.EXITED) {
            conflict(PaymentErrors.RECEIPT_MEMBER_LEFT, "The member has left the society.")
        }
    }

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
class ReceiptService(
    private val guard: PaymentPermissionGuard,
    private val checks: ReceiptChecks,
    private val booking: ReceiptBooking,
    private val posting: ReceiptPosting,
    private val receipts: ReceiptStore,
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
                place = ReceiptPlace(settlementAccountId = account.id),
                amount = checks.amount(command.amount, currency),
                currencyCode = currency,
                reference = checks.reference(command.reference),
                split = command.split,
                employerId = command.employerId,
            )
        booking.requirePayerReference(command.payerReference)
        requirePayer(command, actor.organisationId)
        val standing = command.memberId?.let { checks.holdMember(actor, it) }
        booking.replayOf(money)?.let { return it }
        checks.requireStaying(standing)
        val channel = checks.requireReceiving(account)
        val today = checks.openDay(actor.organisationId)
        val valueDate = valueDateOf(command, today)
        posting.requireClearing(actor.organisationId, account.mappingSetId)
        return booking.book(
            money,
            command.memberId?.let { booking.planFor(money, today, it) },
            Booking(
                channel = channel,
                businessDate = today,
                valueDate = valueDate,
                payerReference = command.payerReference?.trim(),
                event = PaymentPostingEvent.RECEIPT_RECORDED,
                mappingSetId = account.mappingSetId,
                facts = listOf(ReceiptFact(ReceiptBooking.RECEIVED, account.branchId)),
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
                place = ReceiptPlace(),
                amount = checks.amount(command.amount, currency),
                currencyCode = currency,
                reference = checks.reference(command.reference),
                split = command.split,
            )
        val standing = checks.holdMember(actor, command.memberId)
        booking.replayOf(money)?.let { return it }
        checks.requireStaying(standing)
        val today = checks.openDay(organisation)
        receipts.requireHeld(organisation, command.memberId, command.branchId, money.amount)
        val plan = booking.planFor(money, today, command.memberId)
        if (plan.held.signum() > 0) notApplied()
        val stored =
            booking.book(
                money,
                plan,
                Booking(
                    channel = ReceiptChannel.INTERNAL,
                    businessDate = today,
                    valueDate = today,
                    payerReference = null,
                    event = PaymentPostingEvent.HELD_MONEY_APPLIED,
                    mappingSetId = posting.tenantSet(organisation),
                    facts =
                        listOf(
                            ReceiptFact(
                                ReceiptAllocating.HELD,
                                command.branchId,
                                command.memberId.toString(),
                            ),
                        ),
                    note = ", from money held",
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

    private fun requirePayer(
        command: RecordReceipt,
        organisationId: UUID,
    ) {
        if (command.memberId == null && command.split != null) {
            invalid(PaymentErrors.SPLIT_WITHOUT_MEMBER, "Only a member's money is split.")
        }
        command.employerId?.let {
            if (command.memberId != null) {
                invalid(
                    PaymentErrors.RECEIPT_PAYER_INVALID,
                    "A payment is a member's or an employer's, not both.",
                )
            }
            checks.requireEmployer(organisationId, it)
        }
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

    private fun notApplied(): Nothing =
        conflict(
            PaymentErrors.HELD_MONEY_NOT_APPLIED,
            "The member owes less than this, or a product cannot take it; ask for less.",
        )

    private companion object {
        val EARLIEST: LocalDate = LocalDate.of(1900, 1, 1)
    }
}

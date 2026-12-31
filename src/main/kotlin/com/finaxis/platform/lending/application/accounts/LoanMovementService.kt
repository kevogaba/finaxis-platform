package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductStores
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.RepaymentSource
import com.finaxis.platform.member.MemberRegisterLookup
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A loan to open for a member whom the caller has judged and holds. */
data class OpenLoanCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val memberId: UUID,
    /** The branch its application was made in. */
    val branchId: UUID,
    /** The accepted application, which has one loan; null for an opening balance. */
    val applicationId: UUID?,
    val productVersionId: UUID,
    val terms: AgreedLoan,
    val schedule: List<LoanInstalment>,
) {
    override fun toString(): String = "OpenLoanCommand(applicationId=$applicationId)"
}

/** What happens to a loan. [reference] names it for good: a repeat changes nothing. */
data class MoveLoanCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val loanId: UUID,
    /** What is posted, which also says what kind of movement it is. */
    val event: LoanPostingEvent,
    /** What it adds to each part of the debt, or takes off when negative. */
    val parts: LoanParts,
    val reference: String,
    /** Where a repayment comes from; set for nothing else. */
    val paidFrom: RepaymentSource? = null,
    /** What it does to the accrued interest that the ledger is not told, such as rounding. */
    val interestAdjustment: BigDecimal? = null,
    /** The schedule that an early repayment gives the loan. */
    val schedule: List<LoanInstalment>? = null,
    /** The journal of the module that posted it already, such as deposits for an offset. */
    val posted: PostedLoanMovement? = null,
) {
    override fun toString(): String = "MoveLoanCommand(event=$event)"
}

/** Where a movement of a loan is in the ledger. */
data class PostedLoanMovement(
    val journalEntryId: UUID,
    val on: LocalDate,
)

/** Another schedule for a loan, over the instalments it has left. */
data class RescheduleLoanCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val loanId: UUID,
    val schedule: List<LoanInstalment>,
) {
    override fun toString(): String = "RescheduleLoanCommand(loanId=$loanId)"
}

/**
 * The one writer of loan accounts, movements and balances (ADR 0069 N9): every movement is a posted
 * journal, a movement row and the loan's balance, together or not at all. Each method joins the
 * posting transaction of its caller and checks no permission. The caller holds the member, and the
 * method then locks the loan's balance (N16) through [LoanUpkeep], so that what happens to a loan
 * always finds the interest of yesterday and the charges of today on it.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What a movement writes, and what it goes by.
class LoanMovementService(
    private val members: MemberRegisterLookup,
    private val products: LoanProductStores,
    private val positions: LoanPositionStore,
    private val upkeep: LoanUpkeep,
    private val ledger: LoanLedgerPosting,
    private val progress: LoanProgress,
    private val auditService: AuditService,
) {
    /**
     * Opens a loan, with its schedule and nothing owed on it yet, or answers the one the
     * application already has.
     */
    fun open(command: OpenLoanCommand): LoanAccount {
        val organisationId = command.organisationId
        command.applicationId
            ?.let { positions.lockOfApplication(organisationId, it) }
            ?.let { return it }
        val version =
            checkNotNull(products.versions.find(organisationId, command.productVersionId))
        val loan =
            positions.open(
                NewLoanAccount(
                    organisationId = organisationId,
                    loanNumber = nextNumber(command, version.productId),
                    memberId = command.memberId,
                    branchId = command.branchId,
                    applicationId = command.applicationId,
                    productVersionId = version.id,
                    currencyCode = version.currencyCode,
                    terms = command.terms,
                    schedule = command.schedule,
                    openedBy = command.actorId,
                ),
            )
        auditService.record(
            LendingAuditCommands.created(LendingAuditActions.LOAN_OPEN, command.actorId, loan),
        )
        return loan
    }

    /**
     * Posts what happens to a loan and applies it to its balance, once for each reference. It
     * never takes off more than is owed, and a repayment or a waiver that leaves nothing owed
     * closes the loan.
     */
    fun move(command: MoveLoanCommand): LoanMovement {
        requireReference(command.reference)
        val loan = lock(command.organisationId, command.loanId, command.actorId)
        positions.movementBySource(loan, command.reference)?.let {
            return repeated(loan, it, command)
        }
        if (loan.status != LoanStatus.ACTIVE) {
            conflict(LoanAccountErrors.NOT_ACTIVE, "The loan is closed or cancelled.")
        }
        val left = requireOwed(loan, command.parts, command.interestAdjustment)
        val type = checkNotNull(command.event.movement) { "The event is no movement." }
        val posted = command.posted ?: firstPosted(loan, command)
        val clears = type in LoanProgress.SETTLING && left.total.signum() == 0
        val next =
            command.schedule
                ?.takeUnless { clears }
                ?.let { progress.nextScheduleVersion(loan) }
        val movement =
            record(
                LendingAuditActions.LOAN_MOVE,
                loan,
                NewLoanMovement(
                    type = type,
                    parts = command.parts,
                    valueDate = posted.on,
                    sourceReference = command.reference,
                    journalEntryId = posted.journalEntryId,
                    actorId = command.actorId,
                    paidFrom = command.paidFrom,
                    interestAdjustment = command.interestAdjustment,
                    settles = LoanProgress.settledBy(type, command.parts),
                    clearsLoan = clears,
                    madeScheduleVersion = next,
                ),
            )
        if (next != null) {
            positions.reschedule(loan, next, checkNotNull(command.schedule), command.actorId)
        }
        progress.refresh(loan, posted.on, command.actorId)
        when {
            clears -> {
                progress.close(loan, posted.on, command.actorId)
            }

            type == LoanMovementType.REPAYMENT -> {
                val again = command.paidFrom == RepaymentSource.DEPOSITS
                progress.secure(loan, again, command.actorId)
            }
        }
        return movement
    }

    /** The loan [loanId], held for an act that first works out what it does, or null. */
    fun hold(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ): LoanAccount? = upkeep.lock(organisationId, loanId, actorId)

    private fun lock(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ): LoanAccount = checkNotNull(upkeep.lock(organisationId, loanId, actorId))

    /** The loan of an application whose payout still stands, locked, or null. */
    fun ofApplication(
        organisationId: UUID,
        applicationId: UUID,
        actorId: UUID,
    ): LoanAccount? = upkeep.lockOfApplication(organisationId, applicationId, actorId)

    /** Gives a loan another schedule; it posts nothing. */
    fun reschedule(command: RescheduleLoanCommand): LoanAccount {
        val loan = lock(command.organisationId, command.loanId, command.actorId)
        check(loan.status == LoanStatus.ACTIVE) { "Only a running loan has a schedule." }
        val version = progress.nextScheduleVersion(loan)
        val after = positions.reschedule(loan, version, command.schedule, command.actorId)
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_RESCHEDULE,
                command.actorId,
                after,
                mapOf("scheduleVersion" to after.scheduleVersion),
            ),
        )
        return after
    }

    /** Cancels a loan of which nothing is owed, because nothing of it reached the member. */
    fun cancel(
        organisationId: UUID,
        actorId: UUID,
        loanId: UUID,
        today: LocalDate,
    ) {
        val loan = lock(organisationId, loanId, actorId)
        check(
            loan.position.owed.total
                .signum() == 0,
        ) { "Something is owed on the loan." }
        positions.cancel(loan, today, actorId)
        auditService.record(
            LendingAuditCommands.created(LendingAuditActions.LOAN_CANCEL, actorId, loan),
        )
    }

    /**
     * Undoes the movement of a loan that [reference] names, with its journal. A closed loan runs
     * again, and one that a repayment gave another schedule returns to the earlier one. Money that
     * is taken back earned nothing, so its interest goes with it.
     */
    fun reverse(
        organisationId: UUID,
        actorId: UUID,
        loanId: UUID,
        reference: String,
    ): LoanMovement {
        val held = lock(organisationId, loanId, actorId)
        val movement = checkNotNull(positions.movementBySource(held, reference))
        check(movement.reversesMovementId == null) { "An undoing is not undone." }
        // Its journal may be of many loans; a charge that is not owed after all is waived.
        check(!LoanReferences.isOfInstalment(reference)) { "A charge that fell due is waived." }
        if (isReversed(held, movement)) {
            conflict(LoanAccountErrors.ALREADY_REVERSED, "The movement is already undone.")
        }
        val loan = progress.backTo(held, movement, actorId)
        val parts = -movement.parts
        val adjustment = progress.earnedBy(loan, movement) ?: movement.interestAdjustment
        val given = adjustment?.negate()
        requireOwed(loan, parts, given)
        val receipt = ledger.reversal(loan, movement, actorId)
        val undoing =
            record(
                LendingAuditActions.LOAN_MOVE_REVERSE,
                loan,
                NewLoanMovement(
                    type = LoanMovementType.REVERSAL,
                    parts = parts,
                    valueDate = receipt.businessDate,
                    sourceReference = LoanReferences.reversalOf(movement.id),
                    journalEntryId = receipt.journalEntryId,
                    actorId = actorId,
                    interestAdjustment = given,
                    reversesMovementId = movement.id,
                    settles = LoanProgress.settledBy(movement.type, parts),
                ),
            )
        progress.refresh(loan, receipt.businessDate, actorId)
        if (movement.type == LoanMovementType.REPAYMENT) {
            progress.secure(loan, again = true, actorId)
        }
        return undoing
    }

    private fun firstPosted(
        loan: LoanAccount,
        command: MoveLoanCommand,
    ): PostedLoanMovement {
        val receipt = post(loan, command)
        check(!receipt.replayed) { "The ledger holds a loan posting that has no movement." }
        return PostedLoanMovement(receipt.journalEntryId, receipt.businessDate)
    }

    private fun post(
        loan: LoanAccount,
        command: MoveLoanCommand,
    ): PostingReceipt {
        val version =
            checkNotNull(products.versions.find(loan.organisationId, loan.productVersionId))
        return ledger.post(
            LoanPosting(
                loan = loan,
                event = command.event,
                parts = command.parts,
                reference = command.reference,
                mappingSetId = version.terms.mappingSetId,
                actorId = command.actorId,
            ),
        )
    }

    /**
     * A repeat answers as the first did, unless that was undone or was something else. The ledger
     * is asked too: only the same event finds the journal of the first.
     */
    private fun repeated(
        loan: LoanAccount,
        earlier: LoanMovement,
        command: MoveLoanCommand,
    ): LoanMovement {
        check(earlier.type == command.event.movement && earlier.parts.isSameAs(command.parts)) {
            "The reference already names another movement of the loan."
        }
        if (isReversed(loan, earlier)) {
            conflict(
                LoanAccountErrors.MOVEMENT_REVERSED,
                "The movement with this reference was undone; use a new reference.",
            )
        }
        val journalId = command.posted?.journalEntryId ?: post(loan, command).journalEntryId
        check(journalId == earlier.journalEntryId) {
            "The reference already names a movement of another event."
        }
        return earlier
    }

    private fun isReversed(
        loan: LoanAccount,
        movement: LoanMovement,
    ): Boolean = positions.movementBySource(loan, LoanReferences.reversalOf(movement.id)) != null

    private fun requireOwed(
        loan: LoanAccount,
        parts: LoanParts,
        interestAdjustment: BigDecimal?,
    ): LoanParts {
        val left =
            loan.position.owed + parts +
                LoanParts(interest = interestAdjustment ?: BigDecimal.ZERO)
        if (!left.isOwed) {
            conflict(
                LoanAccountErrors.EXCEEDS_BALANCE,
                "This takes more off the loan than is owed on it.",
            )
        }
        return left
    }

    /** `L-`, the member's number, the product's code and a counter of the two (N9). */
    private fun nextNumber(
        command: OpenLoanCommand,
        productId: UUID,
    ): String {
        val member =
            checkNotNull(members.find(command.organisationId, command.memberId)) {
                "A loan is for an admitted member."
            }
        val product = checkNotNull(products.products.find(command.organisationId, productId))
        val stem = "L-${member.memberNumber}-${product.code}-"
        val taken = positions.countNumbered(command.organisationId, command.memberId, stem)
        return "$stem${taken + 1}"
    }

    private fun requireReference(reference: String) {
        require(
            reference.isNotBlank() &&
                reference.length <= MAX_REFERENCE &&
                !LoanReferences.isReserved(reference),
        ) { "The source reference is reserved, blank or too long." }
    }

    private fun record(
        action: String,
        loan: LoanAccount,
        movement: NewLoanMovement,
    ): LoanMovement {
        val applied = positions.apply(loan, movement)
        auditService.record(
            LendingAuditCommands.created(
                action,
                movement.actorId,
                loan,
                mapOf(
                    "movementId" to applied.id.toString(),
                    "movementType" to applied.type.name,
                    "valueDate" to applied.valueDate.toString(),
                    "journalEntryId" to applied.journalEntryId.toString(),
                ),
            ),
        )
        return applied
    }

    private companion object {
        /** Leaves room for the event and the loan in the ledger's own 200-character key. */
        const val MAX_REFERENCE = 140
    }
}

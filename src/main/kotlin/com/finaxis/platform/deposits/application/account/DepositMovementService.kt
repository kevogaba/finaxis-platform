package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Where money received for a member goes. */
sealed interface CreditTarget {
    /** An account the member has. */
    data class Account(
        val accountId: UUID,
    ) : CreditTarget

    /**
     * The member's one account of a product of [policy]'s family, opened by the first payment. It
     * is for a family whose members have one account of each product.
     */
    data class Product(
        val policy: FamilyPolicy,
        val productId: UUID,
    ) : CreditTarget
}

/** Money received for a member. [sourceReference] names it for good: a repeat adds nothing. */
data class CreditDepositCommand(
    val organisationId: UUID,
    /** Who recorded the payment, who was authorised to. */
    val actorId: UUID,
    val memberId: UUID,
    val target: CreditTarget,
    val amount: BigDecimal,
    val sourceReference: String,
) {
    override fun toString(): String = "CreditDepositCommand(target=$target)"
}

/** Money to move between two accounts, whose members the caller has judged and holds. */
data class TransferDepositCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val transferId: UUID,
    val fromAccountId: UUID,
    val toAccountId: UUID,
    val event: DepositPostingEvent,
    val amount: BigDecimal,
    /** The business date the caller holds. */
    val today: LocalDate,
    /** Which signatories signed for the member, where some had to. */
    val signedBy: Set<UUID>,
) {
    override fun toString(): String = "TransferDepositCommand(transferId=$transferId)"
}

/** Money to pay out of an account, whose member the caller has judged and holds. */
data class WithdrawDepositCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val withdrawalId: UUID,
    val accountId: UUID,
    val amount: BigDecimal,
    /** The business date the caller holds. */
    val today: LocalDate,
    /** Which signatories signed for the member, where some had to. */
    val signedBy: Set<UUID>,
) {
    override fun toString(): String = "WithdrawDepositCommand(withdrawalId=$withdrawalId)"
}

/** Money to pay what a member owes, whom the caller has judged and holds. */
data class PayOwedCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val transferId: UUID,
    val accountId: UUID,
    val amount: BigDecimal,
    /** The business date the caller holds. */
    val today: LocalDate,
) {
    override fun toString(): String = "PayOwedCommand(transferId=$transferId)"
}

/** What the product charges an account for one act, named for good by [reference]. */
data class ChargeDepositCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val charge: BigDecimal,
    val reference: String,
    val mappingSetId: UUID,
) {
    override fun toString(): String = "ChargeDepositCommand(reference=$reference)"
}

/** Money of the member's own that arrives from elsewhere in the module, named for good. */
data class ReceiveDepositCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val amount: BigDecimal,
    val sourceReference: String,
) {
    override fun toString(): String = "ReceiveDepositCommand(accountId=$accountId)"
}

/** What was added, and the posting that moved it there. */
data class ReceivedDeposit(
    val movement: DepositMovement,
    val receipt: PostingReceipt,
)

/** What a transfer made of each account. */
data class DepositTransfer(
    val transferId: UUID,
    val out: DepositMovement,
    val into: DepositMovement,
)

/**
 * The one writer of a deposit balance, for both families (ADR 0068 N3): every movement is a posted
 * journal, a movement row and the account's balance, together or not at all. Each method joins the
 * posting transaction of its caller, checks no permission, and takes its locks in one order: the
 * member, then the account (N15).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList", "TooManyFunctions") // What a movement needs, one method a kind.
class DepositMovementService(
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val checks: DepositAccountChecks,
    private val opening: DepositAccountOpening,
    private val positions: DepositPositionStore,
    private val ledger: DepositLedgerPosting,
    private val auditService: AuditService,
) {
    /**
     * Adds money received to a member's account, once for each reference, and answers the journal;
     * or why it cannot be taken, having written nothing. The refusals are caught here, before they
     * could mark the transaction of the receipt.
     */
    fun credit(command: CreditDepositCommand): ObligationOutcome {
        requireReference(command.sourceReference)
        val member =
            checkNotNull(members.lockAdmitted(command.organisationId, command.memberId)) {
                "Money is received for an admitted member."
            }
        val existing = lockTarget(command)
        val earlier =
            existing?.let { positions.movementBySource(it, command.sourceReference) }
        val ready =
            try {
                if (earlier != null) {
                    check(earlier.amount.compareTo(command.amount) == 0) {
                        "The reference already names a credit of another amount."
                    }
                    requireStanding(existing, earlier)
                    return ObligationOutcome.Applied(earlier.journalEntryId)
                }
                requireReady(command, member, existing)
            } catch (refusal: ApplicationException) {
                return ObligationOutcome.Declined(refusal.code)
            }
        val account = existing ?: ready.open(member, command)
        return ObligationOutcome.Applied(add(command, account, ready.mappingSetId).journalEntryId)
    }

    /**
     * Undoes what [journalEntryId] posted, money received or paid out, and answers the movement
     * that did. Money received is not taken back from an account that no longer holds it, which
     * refuses the caller's whole act.
     */
    fun undo(
        organisationId: UUID,
        actorId: UUID,
        journalEntryId: UUID,
    ): DepositMovement {
        val movement =
            checkNotNull(positions.undoableBy(organisationId, journalEntryId)) {
                "The journal moved no deposit account."
            }
        val memberId = positions.memberOf(organisationId, movement.depositAccountId)
        members.lockAdmitted(organisationId, memberId)
        val account =
            checkNotNull(positions.lockAccount(organisationId, movement.depositAccountId))
        checks.requireNotClosed(account)
        if (movement.amount.signum() > 0) checks.requireNoTerm(account)
        if (positions.movementBySource(account, reversalReference(movement)) != null) {
            conflict(DepositAccountErrors.ALREADY_REVERSED, "The movement is already reversed.")
        }
        // A legal order does not keep money that was never the member's; a pledge was relied on.
        if (movement.amount.signum() > 0 &&
            account.ledgerBalance - account.held.pledged < movement.amount
        ) {
            conflict(
                DepositAccountErrors.REVERSAL_EXCEEDS_BALANCE,
                "The account no longer has the money this movement added, or it is pledged.",
            )
        }
        return takeBack(account, movement, actorId)
    }

    /**
     * Takes money out of an account for its member (N8), who is owed it in payouts clearing until
     * the payout the caller asks for in the same transaction reaches them. A repeat of the
     * withdrawal's id answers as the first did.
     */
    fun withdraw(command: WithdrawDepositCommand): DepositMovement {
        val account =
            checkNotNull(positions.lockAccount(command.organisationId, command.accountId))
        val event =
            FamilyPolicy.of(account.family).withdrawalEvent
                ?: conflict(
                    DepositAccountErrors.WITHDRAWAL_NOT_ALLOWED,
                    "These deposits are not paid out before the member leaves.",
                )
        return takeOut(
            account,
            Outgoing(
                action = DepositAuditActions.MOVEMENT_WITHDRAW,
                type = DepositMovementType.WITHDRAWAL,
                event = event,
                amount = command.amount,
                reference = DepositReferences.withdrawal(command.withdrawalId),
                actorId = command.actorId,
                today = command.today,
                signedBy = command.signedBy,
            ),
        )
    }

    /**
     * Takes money out of an account into receipts clearing, where what the member owes takes it
     * from in the same transaction (N8).
     */
    fun payOwed(command: PayOwedCommand): DepositMovement {
        val account =
            checkNotNull(positions.lockAccount(command.organisationId, command.accountId))
        val event =
            FamilyPolicy.of(account.family).obligationEvent
                ?: conflict(
                    DepositAccountErrors.TRANSFER_NOT_ALLOWED,
                    "Money does not leave these deposits before the member does.",
                )
        return takeOut(
            account,
            Outgoing(
                action = DepositAuditActions.MOVEMENT_TRANSFER,
                type = DepositMovementType.TRANSFER_OUT,
                event = event,
                amount = command.amount,
                reference = DepositReferences.transfer(command.transferId),
                actorId = command.actorId,
                today = command.today,
            ),
        )
    }

    /**
     * Charges an account, once for each reference, as much of the charge as it has available, or
     * answers null when it has nothing: what is missing is not owed (N8).
     */
    fun charge(command: ChargeDepositCommand): DepositMovement? {
        val account =
            checkNotNull(positions.lockAccount(command.organisationId, command.accountId))
        positions.movementBySource(account, command.reference)?.let { return it }
        val amount = command.charge.min(account.available)
        if (amount.signum() <= 0) return null
        val receipt =
            ledger.post(
                DepositPosting(
                    account = account,
                    event = DepositPostingEvent.SAVINGS_CHARGE,
                    amount = amount,
                    reference = command.reference,
                    mappingSetId = command.mappingSetId,
                    actorId = command.actorId,
                ),
            )
        check(!receipt.replayed) { "The ledger holds a charge that has no movement." }
        return record(
            DepositAuditActions.MOVEMENT_CHARGE,
            account,
            NewDepositMovement(
                type = DepositMovementType.CHARGE,
                amount = amount.negate(),
                valueDate = receipt.businessDate,
                sourceReference = command.reference,
                journalEntryId = receipt.journalEntryId,
                actorId = command.actorId,
            ),
        )
    }

    /** Gives back what [charge] named, if anything was taken and is not given back yet. */
    fun returnCharge(
        organisationId: UUID,
        actorId: UUID,
        accountId: UUID,
        reference: String,
    ) {
        val account = checkNotNull(positions.lockAccount(organisationId, accountId))
        val charge = positions.movementBySource(account, reference) ?: return
        if (positions.movementBySource(account, reversalReference(charge)) == null) {
            takeBack(account, charge, actorId)
        }
    }

    /**
     * Moves money from one account to another (N8): one posting, whose two facts are each in their
     * account's branch, and a movement of each account that names the journal of its branch. The
     * caller holds both members, in ascending order, and has authorised and judged the act but for
     * what the accounts hold.
     */
    fun transfer(command: TransferDepositCommand): DepositTransfer {
        val (from, to) = lockBoth(command)
        val terms = checks.requirePaysOut(from, command.amount, command.today)
        checks.requireTakesIn(to)
        val scope = FamilyScope(to.organisationId, to.family)
        checks.termsOn(scope, to.depositProductId, command.today)
        val reference = DepositReferences.transfer(command.transferId)
        val receipt =
            ledger.transfer(
                TransferPosting(
                    transferId = command.transferId,
                    from = from,
                    to = to,
                    event = command.event,
                    amount = command.amount,
                    mappingSetId = terms.mappingSetId,
                    actorId = command.actorId,
                ),
            )
        check(!receipt.replayed) { "The ledger holds a transfer that has no movement." }

        fun moved(
            account: DepositAccount,
            type: DepositMovementType,
            amount: BigDecimal,
        ) = record(
            DepositAuditActions.MOVEMENT_TRANSFER,
            account,
            NewDepositMovement(
                type = type,
                amount = amount,
                valueDate = receipt.businessDate,
                sourceReference = reference,
                journalEntryId = receipt.journalIn(account),
                actorId = command.actorId,
            ),
            command.signedBy,
        )
        return DepositTransfer(
            command.transferId,
            moved(from, DepositMovementType.TRANSFER_OUT, command.amount.negate()),
            moved(to, DepositMovementType.TRANSFER_IN, command.amount),
        )
    }

    /**
     * Adds money that [post] moves to the account, such as declared interest or a dividend. The
     * caller holds the member and has authorised and judged the act; [post] answers one journal
     * for each branch, the account's own among them.
     */
    fun receive(
        command: ReceiveDepositCommand,
        post: (DepositAccount) -> PostingReceipt,
    ): ReceivedDeposit {
        val account =
            checkNotNull(positions.lockAccount(command.organisationId, command.accountId))
        checks.requireTakesIn(account)
        checks.requireAmount(command.amount, account.currencyCode)
        val receipt = post(account)
        check(!receipt.replayed) { "The ledger holds a transfer that has no movement." }
        val movement =
            record(
                DepositAuditActions.MOVEMENT_TRANSFER,
                account,
                NewDepositMovement(
                    type = DepositMovementType.TRANSFER_IN,
                    amount = command.amount,
                    valueDate = receipt.businessDate,
                    sourceReference = command.sourceReference,
                    journalEntryId = receipt.journalIn(account),
                    actorId = command.actorId,
                ),
            )
        return ReceivedDeposit(movement, receipt)
    }

    private fun takeOut(
        account: DepositAccount,
        out: Outgoing,
    ): DepositMovement {
        positions.movementBySource(account, out.reference)?.let { return it }
        val terms = checks.requirePaysOut(account, out.amount, out.today)
        val receipt =
            ledger.post(
                DepositPosting(
                    account = account,
                    event = out.event,
                    amount = out.amount,
                    reference = out.reference,
                    mappingSetId = terms.mappingSetId,
                    actorId = out.actorId,
                ),
            )
        check(!receipt.replayed) { "The ledger holds a withdrawal that has no movement." }
        return record(
            out.action,
            account,
            NewDepositMovement(
                type = out.type,
                amount = out.amount.negate(),
                valueDate = receipt.businessDate,
                sourceReference = out.reference,
                journalEntryId = receipt.journalEntryId,
                actorId = out.actorId,
            ),
            out.signedBy,
        )
    }

    private fun takeBack(
        account: DepositAccount,
        movement: DepositMovement,
        actorId: UUID,
    ): DepositMovement {
        val receipt = ledger.reversal(account, movement, actorId)
        return record(
            DepositAuditActions.MOVEMENT_REVERSE,
            account,
            NewDepositMovement(
                type = DepositMovementType.REVERSAL,
                amount = movement.amount.negate(),
                valueDate = receipt.businessDate,
                sourceReference = reversalReference(movement),
                journalEntryId = receipt.journalEntryId,
                actorId = actorId,
                reversesMovementId = movement.id,
            ),
        )
    }

    private fun lockBoth(command: TransferDepositCommand): Pair<DepositAccount, DepositAccount> {
        val locked =
            listOf(command.fromAccountId, command.toAccountId).sorted().associateWith {
                checkNotNull(positions.lockAccount(command.organisationId, it))
            }
        return locked.getValue(command.fromAccountId) to locked.getValue(command.toAccountId)
    }

    /** Every refusal of a credit is raised here, before the first write. */
    private fun requireReady(
        command: CreditDepositCommand,
        member: LockedDepositor,
        existing: DepositAccount?,
    ): ReadyCredit {
        if (!member.mayPayIn) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member is leaving or has left.",
            )
        }
        val today = member.businessDate
        if (existing != null) {
            checks.requireTakesIn(existing)
            checks.requireAmount(command.amount, existing.currencyCode)
            val scope = FamilyScope(command.organisationId, existing.family)
            val terms = checks.termsOn(scope, existing.depositProductId, today)
            return ReadyCredit(null, terms.mappingSetId)
        }
        val target = command.target as CreditTarget.Product
        val scope = FamilyScope(command.organisationId, target.policy.family)
        val product = checkNotNull(products.find(scope, target.productId))
        checks.requireAmount(command.amount, product.currencyCode)
        return ReadyCredit(product, checks.termsOn(scope, product.id, today).mappingSetId)
    }

    private fun ReadyCredit.open(
        member: LockedDepositor,
        command: CreditDepositCommand,
    ): DepositAccount {
        val product = checkNotNull(toOpen)
        return opening.open(
            FamilyPolicy.of(product.family),
            member,
            product,
            AccountOpening(),
            command.actorId,
        )
    }

    private fun add(
        command: CreditDepositCommand,
        account: DepositAccount,
        mappingSetId: UUID,
    ): DepositMovement {
        val receipt =
            ledger.post(
                DepositPosting(
                    account = account,
                    event = FamilyPolicy.of(account.family).creditEvent,
                    amount = command.amount,
                    reference = command.sourceReference,
                    mappingSetId = mappingSetId,
                    actorId = command.actorId,
                ),
            )
        check(!receipt.replayed) { "The ledger holds a credit that has no movement." }
        return record(
            DepositAuditActions.MOVEMENT_CREDIT,
            account,
            NewDepositMovement(
                type = DepositMovementType.CREDIT,
                amount = command.amount,
                valueDate = receipt.businessDate,
                sourceReference = command.sourceReference,
                journalEntryId = receipt.journalEntryId,
                actorId = command.actorId,
            ),
        )
    }

    private fun lockTarget(command: CreditDepositCommand): DepositAccount? =
        when (val target = command.target) {
            is CreditTarget.Account -> {
                checkNotNull(positions.lockAccount(command.organisationId, target.accountId))
                    .also { check(it.memberId == command.memberId) { "It is another member's." } }
            }

            is CreditTarget.Product -> {
                check(target.policy.oneAccountEach) { "Which of the member's accounts?" }
                positions.lockAccountOf(command.organisationId, command.memberId, target.productId)
            }
        }

    /** A reversed credit is no credit, so a repeat of its reference must not answer as one. */
    private fun requireStanding(
        account: DepositAccount,
        earlier: DepositMovement,
    ) {
        if (positions.movementBySource(account, reversalReference(earlier)) != null) {
            conflict(
                DepositAccountErrors.CREDIT_REVERSED,
                "The payment with this reference was reversed; use a new reference.",
            )
        }
    }

    private fun requireReference(reference: String) {
        require(
            reference.isNotBlank() &&
                reference.length <= MAX_SOURCE_REFERENCE &&
                !DepositReferences.isReserved(reference),
        ) { "The source reference is reserved, blank or too long." }
    }

    private fun record(
        action: String,
        account: DepositAccount,
        movement: NewDepositMovement,
        signedBy: Set<UUID> = emptySet(),
    ): DepositMovement {
        val applied = positions.apply(account, movement)
        auditService.record(
            DepositAuditCommands.moved(action, movement.actorId, account, applied, signedBy),
        )
        return applied
    }

    private fun PostingReceipt.journalIn(account: DepositAccount): UUID =
        journals.single { it.branchId == account.branchId }.journalEntryId

    private fun reversalReference(movement: DepositMovement) =
        DepositReferences.reversalOf(movement.id)

    /** A credit nothing refuses: the product to open an account of, or null for an open one. */
    private data class ReadyCredit(
        val toOpen: DepositProduct?,
        val mappingSetId: UUID,
    )

    /** Money that leaves an account, and what it is called. */
    private data class Outgoing(
        val action: String,
        val type: DepositMovementType,
        val event: DepositPostingEvent,
        val amount: BigDecimal,
        val reference: String,
        val actorId: UUID,
        val today: LocalDate,
        val signedBy: Set<UUID> = emptySet(),
    )

    private companion object {
        /** Leaves room for the event and the account in the ledger's own 200-character key. */
        const val MAX_SOURCE_REFERENCE = 120
    }
}

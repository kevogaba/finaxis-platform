package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositTerms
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
@Suppress("LongParameterList") // What one movement reads and writes.
class DepositMovementService(
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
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
        requireNotClosed(account)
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

    /**
     * Moves money from one account to another (N8): one posting, whose two facts are each in their
     * account's branch, and a movement of each account that names the journal of its branch. The
     * caller holds both members, in ascending order, and has authorised and judged the act but for
     * what the accounts hold.
     */
    fun transfer(command: TransferDepositCommand): DepositTransfer {
        val (from, to) = lockBoth(command)
        val terms = requirePaysOut(command, from)
        requireNotClosed(to)
        termsOn(FamilyScope(to.organisationId, to.family), to.depositProductId, command.today)
        val reference = "$TRANSFER_REFERENCE${command.transferId}"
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
                journalEntryId =
                    receipt.journals.single { it.branchId == account.branchId }.journalEntryId,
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

    private fun lockBoth(command: TransferDepositCommand): Pair<DepositAccount, DepositAccount> {
        val locked =
            listOf(command.fromAccountId, command.toAccountId).sorted().associateWith {
                checkNotNull(positions.lockAccount(command.organisationId, it))
            }
        return locked.getValue(command.fromAccountId) to locked.getValue(command.toAccountId)
    }

    /** Requires that [account] can pay the amount of [command] now, and answers its terms. */
    private fun requirePaysOut(
        command: TransferDepositCommand,
        account: DepositAccount,
    ): DepositTerms {
        requireAmount(command.amount, account.currencyCode)
        if (account.status != DepositAccountStatus.OPEN) {
            conflict(DepositAccountErrors.ACCOUNT_NOT_OPEN, "Nothing leaves the account now.")
        }
        val scope = FamilyScope(account.organisationId, account.family)
        val terms = termsOn(scope, account.depositProductId, command.today)
        val policy = FamilyPolicy.of(account.family)
        if (!policy.paysOut(account.productType, terms, command.today)) {
            conflict(
                DepositAccountErrors.NOT_WITHDRAWABLE_NOW,
                "The product does not let money leave the account on this date.",
            )
        }
        if (account.available - terms.minimumBalance < command.amount) {
            conflict(
                DepositAccountErrors.BALANCE_INSUFFICIENT,
                "The account does not have that much available above its minimum balance.",
            )
        }
        return terms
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
            requireNotClosed(existing)
            requireAmount(command.amount, existing.currencyCode)
            val scope = FamilyScope(command.organisationId, existing.family)
            return ReadyCredit(null, termsOn(scope, existing.depositProductId, today).mappingSetId)
        }
        val target = command.target as CreditTarget.Product
        val scope = FamilyScope(command.organisationId, target.policy.family)
        val product = checkNotNull(products.find(scope, target.productId))
        requireAmount(command.amount, product.currencyCode)
        return ReadyCredit(product, termsOn(scope, product.id, today).mappingSetId)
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

    private fun requireNotClosed(account: DepositAccount) {
        if (account.status == DepositAccountStatus.CLOSED) {
            conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
        }
    }

    private fun requireAmount(
        amount: BigDecimal,
        currencyCode: String,
    ) {
        if (amount.signum() <= 0 || !DepositAmounts.fits(amount, currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
    }

    private fun requireReference(reference: String) {
        require(
            reference.isNotBlank() &&
                reference.length <= MAX_SOURCE_REFERENCE &&
                !reference.startsWith(REVERSAL_REFERENCE) &&
                !reference.startsWith(TRANSFER_REFERENCE),
        ) { "The source reference is reserved, blank or too long." }
    }

    private fun termsOn(
        scope: FamilyScope,
        productId: UUID,
        today: LocalDate,
    ): DepositTerms =
        versions.inForce(scope, productId, today)?.terms
            ?: conflict(
                DepositAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )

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

    private fun reversalReference(movement: DepositMovement) = "$REVERSAL_REFERENCE${movement.id}"

    /** A credit nothing refuses: the product to open an account of, or null for an open one. */
    private data class ReadyCredit(
        val toOpen: DepositProduct?,
        val mappingSetId: UUID,
    )

    private companion object {
        const val REVERSAL_REFERENCE = "reversal:"
        const val TRANSFER_REFERENCE = "transfer:"

        /** Leaves room for the event and the account in the ledger's own 200-character key. */
        const val MAX_SOURCE_REFERENCE = 120
    }
}

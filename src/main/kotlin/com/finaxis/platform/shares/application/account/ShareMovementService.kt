package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ReceiptsOnly
import com.finaxis.platform.shares.ShareOffsetDivision
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.actingFor
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.unseen
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareAmounts
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.ShareMovementType
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A payment for shares. [sourceReference] names it for good: a repeat applies nothing. */
data class ContributeSharesCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val memberId: UUID,
    val shareProductId: UUID,
    val amount: BigDecimal,
    val sourceReference: String,
)

/** A payment an officer records, under the number of the receipt or bank slip that proves it. */
data class RecordShareContributionCommand(
    val actor: ShareActor,
    val memberId: UUID,
    val shareProductId: UUID,
    val amount: BigDecimal,
    val receiptNumber: String,
)

/** The movement a payment made and the ledger's receipt for it, which says if it was replayed. */
data class RecordedContribution(
    val movement: ShareMovement,
    val currencyCode: String,
    val receipt: PostingReceipt,
)

/** A transfer to make or to check: what the request says, and the people it holds locked. */
data class TransferSharesCommand(
    val actorId: UUID,
    val from: ShareAccount,
    val transfereeId: UUID,
    val amount: BigDecimal,
    val parties: TransferParties,
)

/** A transfer that every rule but the transferee's admission lets happen, its accounts locked. */
data class ReadyTransfer(
    val from: ShareAccount,
    /** The transferee's account of the product, or null until the transfer opens it. */
    val to: ShareAccount?,
    val terms: ShareTerms,
)

/** An offset to make or to check, and the member it holds locked. */
data class OffsetSharesCommand(
    val actorId: UUID,
    val account: ShareAccount,
    val amount: BigDecimal,
    val member: LockedMember,
)

/**
 * A dividend, or a part of one, to turn into the member's shares of a product; [sourceReference]
 * names it for good.
 */
data class ReinvestDividendCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val memberId: UUID,
    val shareProductId: UUID,
    val amount: BigDecimal,
    val sourceReference: String,
)

/** An account that holds the shares to set off, locked, and the terms it is under. */
data class ReadyOffset(
    val account: ShareAccount,
    val terms: ShareTerms,
)

/**
 * The one writer of a share balance (ADR 0064 S12, S17): every movement is a posted journal, a
 * movement row, the account's balance and the tenant's total, together or not at all. Each method
 * joins the posting transaction of its caller and takes its locks in one order: the member, the
 * tenant's total, then the account.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
// What one movement writes and checks, and one function for each way a balance moves.
@Suppress("LongParameterList", "TooManyFunctions")
class ShareMovementService(
    private val guard: SharePermissionGuard,
    private val members: ShareMembers,
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val positions: SharePositionStore,
    private val ledger: ShareLedgerPosting,
    private val cap: ShareOwnershipCap,
    private val transferRules: ShareTransferRules,
    private val receiptsOnly: ReceiptsOnly,
    private val auditService: AuditService,
) {
    /**
     * Records an officer's payment. Its source has a prefix of its own, which no module may use, so
     * a receipt number is never taken for a repeat of a payment another module passed on.
     */
    fun contribute(command: RecordShareContributionCommand): RecordedContribution =
        contribute(
            ContributeSharesCommand(
                organisationId = command.actor.organisationId,
                actorId = command.actor.actorId,
                memberId = command.memberId,
                shareProductId = command.shareProductId,
                amount = command.amount,
                sourceReference = "$OFFICER_SOURCE:${command.receiptNumber}",
            ),
        )

    /**
     * Records a member's payment for shares, opening their account in their home branch on the
     * first one. It needs `share_movement.post` at the account's branch. A repeat of the same
     * reference returns the first payment, marked replayed, unless that payment was reversed: its
     * reference then never pays again. A reference used before for another amount is refused by the
     * ledger.
     */
    fun contribute(command: ContributeSharesCommand): RecordedContribution {
        val organisation = command.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                command.actorId,
                organisation,
                SharePermissions.MOVEMENT_POST,
            )
        val member = members.lock(organisation, command.memberId, visibility)
        val product =
            products.find(organisation, command.shareProductId) ?: throw unseen(visibility)
        requireValid(command, product)
        val total = positions.lockTotal(organisation, product.currencyCode, command.actorId)
        val existingAccount =
            positions
                .lockAccountsOf(organisation, product.id, setOf(command.memberId))
                .singleOrNull()
        val branch = existingAccount?.branchId ?: member.registered.homeBranchId
        if (!visibility.covers(branch)) throw unseen(visibility)
        val earlier =
            existingAccount?.let { positions.movementBySource(it, command.sourceReference) }
        earlier?.let { requireStanding(existingAccount, it) }
        val terms = termsOn(product, member.businessDate, earlier)
        if (earlier == null) {
            requireDirectPayments(organisation)
            requireMayGrow(member, existingAccount)
            val held = positions.heldBy(organisation, command.memberId, product.currencyCode)
            cap.require(organisation, held, command.amount, total, member.businessDate)
        }
        val account =
            existingAccount
                ?: positions.open(newAccount(command.actorId, command.memberId, product, member))
        val receipt =
            ledger.contribution(
                account,
                command.amount,
                command.sourceReference,
                terms.terms.mappingSetId,
                command.actorId,
            )
        return RecordedContribution(
            earlier ?: moved(command, account, receipt),
            account.currencyCode,
            receipt,
        )
    }

    /** Two ways in would let one payment be credited twice (ADR 0067 M16). */
    private fun requireDirectPayments(organisationId: UUID) {
        if (receiptsOnly.isOn(organisationId)) {
            conflict(
                ShareAccountErrors.PAY_THROUGH_RECEIPT,
                "The society takes payments for shares through receipts only.",
            )
        }
    }

    /**
     * Credits the part of a receipt that pays for shares (#583), once for each reference, and
     * answers the journal; or why this member cannot take it, having written nothing. It checks no
     * permission: whoever recorded the receipt was authorised, and only [ShareObligations] calls
     * it. The refusals are caught here, before they could mark the receipt's transaction.
     */
    fun credit(command: ContributeSharesCommand): ObligationOutcome {
        val organisation = command.organisationId
        val member =
            members
                .lockAdmitted(organisation, setOf(command.memberId))
                .getValue(command.memberId)
        val product = checkNotNull(products.find(organisation, command.shareProductId))
        requireAmount(command.amount, product)
        val total = positions.lockTotal(organisation, product.currencyCode, command.actorId)
        val existing =
            positions
                .lockAccountsOf(organisation, product.id, setOf(command.memberId))
                .singleOrNull()
        existing
            ?.let { positions.movementBySource(it, command.sourceReference) }
            ?.let { return ObligationOutcome.Applied(it.journalEntryId) }
        val terms =
            try {
                requireMayGrow(member, existing)
                val held = positions.heldBy(organisation, command.memberId, product.currencyCode)
                cap.require(organisation, held, command.amount, total, member.businessDate)
                termsOn(product, member.businessDate).terms
            } catch (refusal: ApplicationException) {
                return ObligationOutcome.Declined(refusal.code)
            }
        val account =
            existing
                ?: positions.open(newAccount(command.actorId, command.memberId, product, member))
        val receipt =
            ledger.contribution(
                account,
                command.amount,
                command.sourceReference,
                terms.mappingSetId,
                command.actorId,
            )
        return ObligationOutcome.Applied(moved(command, account, receipt).journalEntryId)
    }

    private fun moved(
        command: ContributeSharesCommand,
        account: ShareAccount,
        receipt: PostingReceipt,
    ): ShareMovement {
        check(!receipt.replayed) { "The ledger holds a contribution that has no movement." }
        return record(
            ShareAuditActions.CONTRIBUTE,
            account,
            NewShareMovement(
                type = ShareMovementType.CONTRIBUTION,
                amount = command.amount,
                valueDate = receipt.businessDate,
                sourceReference = command.sourceReference,
                journalEntryId = receipt.journalEntryId,
                actorId = command.actorId,
            ),
        )
    }

    /** A reversed payment is no payment, so a repeat of its reference must not answer as one. */
    private fun requireStanding(
        account: ShareAccount,
        earlier: ShareMovement,
    ) {
        if (positions.movementBySource(account, reversalReference(earlier)) != null) {
            conflict(
                ShareAccountErrors.CONTRIBUTION_REVERSED,
                "The payment with this reference was reversed; use a new reference.",
            )
        }
    }

    /**
     * Locks the account of [movement] and requires that the movement can still be reversed. The
     * caller has locked the member and authorised the act.
     */
    fun lockForReversal(
        account: ShareAccount,
        movement: ShareMovement,
        actorId: UUID,
    ): ShareAccount {
        if (movement.type != ShareMovementType.CONTRIBUTION) {
            invalid(ShareAccountErrors.NOT_REVERSIBLE, "Only a contribution can be reversed.")
        }
        positions.lockTotal(account.organisationId, account.currencyCode, actorId)
        val locked = checkNotNull(positions.lockAccount(account.organisationId, account.id))
        requireOpen(locked)
        if (positions.movementBySource(locked, reversalReference(movement)) != null) {
            conflict(ShareAccountErrors.ALREADY_REVERSED, "The movement is already reversed.")
        }
        if (locked.paidAmount < movement.amount) {
            conflict(
                ShareAccountErrors.REVERSAL_EXCEEDS_BALANCE,
                "The account no longer holds the shares this movement added.",
            )
        }
        return locked
    }

    /** Reverses [movement] of the account [lockForReversal] returned. */
    fun reverse(
        locked: ShareAccount,
        movement: ShareMovement,
        reason: String,
        actorId: UUID,
    ): ShareMovement {
        val receipt = ledger.reversal(locked, movement, actorId)
        return record(
            ShareAuditActions.MOVEMENT_REVERSE,
            locked,
            NewShareMovement(
                type = ShareMovementType.REVERSAL,
                amount = movement.amount.negate(),
                valueDate = receipt.businessDate,
                sourceReference = reversalReference(movement),
                journalEntryId = receipt.journalEntryId,
                actorId = actorId,
                reversesMovementId = movement.id,
                reason = reason,
            ),
        )
    }

    /**
     * Locks the accounts of a transfer and requires that it may happen today (ADR 0064 D8, S20).
     * The caller has locked both people and authorised the act on the giver's account.
     */
    fun lockForTransfer(command: TransferSharesCommand): ReadyTransfer {
        val organisation = command.from.organisationId
        val product = checkNotNull(products.find(organisation, command.from.shareProductId))
        requireAmount(command.amount, product)
        val total = positions.lockTotal(organisation, product.currencyCode, command.actorId)
        val accounts =
            positions.lockAccountsOf(
                organisation,
                product.id,
                setOf(command.from.memberId, command.transfereeId),
            )
        val from = accounts.single { it.id == command.from.id }
        val to = accounts.find { it.memberId == command.transfereeId }
        accounts.forEach(::requireOpen)
        val today = command.parties.businessDate
        val terms = termsOn(product, today).terms
        val months = transferRules.requireAllowed(from, terms, today)
        if (from.paidAmount < command.amount) {
            conflict(
                ShareAccountErrors.TRANSFER_EXCEEDS_BALANCE,
                "The account does not hold that much.",
            )
        }
        if (positions.heldThroughout(from, today.minusMonths(months)) < command.amount) {
            conflict(
                ShareAccountErrors.TRANSFER_HELD_TOO_SHORT,
                "The member has not held that much for as long as the regulatory pack asks.",
            )
        }
        val status = command.parties.transferor
        transferRules.requireMinimumKept(from, status, terms, command.amount, today)
        val held = positions.heldBy(organisation, command.transfereeId, product.currencyCode)
        // The capital as a whole does not change, so the cap is judged on today's total.
        cap.require(organisation, held, command.amount, total - command.amount, today)
        return ReadyTransfer(from, to, terms)
    }

    /**
     * Makes the transfer [transferId] that [lockForTransfer] found [ready], opening the
     * transferee's account in their home branch if they have none, and returns that account. Both
     * movements belong to one posting, each naming the journal of its own branch (S17).
     */
    fun transfer(
        transferId: UUID,
        command: TransferSharesCommand,
        ready: ReadyTransfer,
    ): ShareAccount {
        val from = ready.from
        val today = command.parties.businessDate
        val to =
            ready.to ?: positions.open(
                NewShareAccount(
                    organisationId = from.organisationId,
                    memberId = command.transfereeId,
                    shareProductId = from.shareProductId,
                    registered = checkNotNull(command.parties.receiver),
                    productCode = from.productCode,
                    openedOn = today,
                    openedBy = command.actorId,
                ),
            )
        val receipt =
            ledger.transfer(
                transferId,
                from,
                to,
                command.amount,
                ready.terms.mappingSetId,
                command.actorId,
            )
        check(!receipt.replayed) { "The ledger holds a transfer that has no movement." }
        listOf(
            Triple(from, ShareMovementType.TRANSFER_OUT, command.amount.negate()),
            Triple(to, ShareMovementType.TRANSFER_IN, command.amount),
        ).forEach { (account, type, amount) ->
            record(
                ShareAuditActions.MOVEMENT_TRANSFER,
                account,
                NewShareMovement(
                    type = type,
                    amount = amount,
                    valueDate = receipt.businessDate,
                    sourceReference = "$TRANSFER_REFERENCE$transferId",
                    journalEntryId =
                        receipt.journals.single { it.branchId == account.branchId }.journalEntryId,
                    actorId = command.actorId,
                ),
            )
        }
        return to
    }

    /**
     * Locks the account of an offset and requires that it holds the shares (ADR 0064 D9). The
     * caller has locked the member and authorised the act.
     */
    fun lockForOffset(command: OffsetSharesCommand): ReadyOffset {
        val organisation = command.account.organisationId
        val product = checkNotNull(products.find(organisation, command.account.shareProductId))
        requireAmount(command.amount, product)
        positions.lockTotal(organisation, product.currencyCode, command.actorId)
        val account = checkNotNull(positions.lockAccount(organisation, command.account.id))
        requireOpen(account)
        if (account.paidAmount < command.amount) {
            conflict(
                ShareAccountErrors.OFFSET_EXCEEDS_BALANCE,
                "The account does not hold that much.",
            )
        }
        return ReadyOffset(account, termsOn(product, command.member.businessDate).terms)
    }

    /**
     * Takes the shares of [offset] from the account [lockForOffset] found [ready]: one posting and
     * one movement for each part of the loan that [division] pays, whose receipts it returns.
     */
    fun offset(
        offset: ShareOffset,
        division: ShareOffsetDivision,
        ready: ReadyOffset,
        actorId: UUID,
    ): List<PostingReceipt> {
        val parts = ShareLoanPart.entries.associateWith { it.of(division) }
        if (parts.values.any {
                it.signum() < 0 || !ShareAmounts.fits(it, offset.currencyCode)
            } ||
            parts.values.sumOf { it }.compareTo(offset.amount) != 0
        ) {
            invalid(
                ShareAccountErrors.OFFSET_DIVISION_INVALID,
                "The parts of the loan do not make up the amount of the offset.",
            )
        }
        return parts.filterValues { it.signum() > 0 }.map { (part, amount) ->
            val posting = OffsetPosting(offset, part, amount, division.loanBranchId)
            val receipt = ledger.offset(posting, ready, actorId)
            check(!receipt.replayed) { "The ledger holds an offset that has no movement." }
            // Each part moves the balance the part before it left.
            val account =
                checkNotNull(positions.lockAccount(offset.organisationId, ready.account.id))
            record(
                ShareAuditActions.MOVEMENT_OFFSET,
                account,
                NewShareMovement(
                    type = offset.grounds.kind.movement,
                    amount = amount.negate(),
                    valueDate = receipt.businessDate,
                    sourceReference = posting.reference,
                    journalEntryId =
                        receipt.journals.single { it.branchId == account.branchId }.journalEntryId,
                    actorId = actorId,
                ),
            )
            receipt
        }
    }

    /**
     * Turns what a dividend left payable into the member's shares of a product (#564), opening
     * their account in their home branch when they have none. It checks no permission: the payout
     * was authorised, and only its job calls this. A repeat returns null and writes nothing. The
     * account may be of another branch than the one that earned the dividend, so it posts in its
     * own.
     */
    fun reinvest(command: ReinvestDividendCommand): PostingReceipt? {
        val organisation = command.organisationId
        val member =
            members
                .lockAdmitted(organisation, setOf(command.memberId))
                .getValue(command.memberId)
        val product = checkNotNull(products.find(organisation, command.shareProductId))
        val total = positions.lockTotal(organisation, product.currencyCode, command.actorId)
        val existing =
            positions
                .lockAccountsOf(organisation, product.id, setOf(command.memberId))
                .singleOrNull()
        val earlier = existing?.let { positions.movementBySource(it, command.sourceReference) }
        if (earlier != null) return null
        requireMayGrow(member, existing)
        val held = positions.heldBy(organisation, command.memberId, product.currencyCode)
        cap.require(organisation, held, command.amount, total, member.businessDate)
        val terms = termsOn(product, member.businessDate).terms
        val account =
            existing
                ?: positions.open(newAccount(command.actorId, command.memberId, product, member))
        val receipt =
            actingFor(organisation, command.actorId, account.branchId) {
                ledger.reinvestment(
                    account,
                    command.amount,
                    command.sourceReference,
                    terms.mappingSetId,
                    command.actorId,
                )
            }
        check(!receipt.replayed) { "The ledger holds a reinvestment that has no movement." }
        record(
            ShareAuditActions.MOVEMENT_REINVEST,
            account,
            NewShareMovement(
                type = ShareMovementType.REINVESTMENT,
                amount = command.amount,
                valueDate = receipt.businessDate,
                sourceReference = command.sourceReference,
                journalEntryId = receipt.journalEntryId,
                actorId = command.actorId,
            ),
        )
        return receipt
    }

    private fun record(
        action: String,
        account: ShareAccount,
        movement: NewShareMovement,
    ): ShareMovement {
        val applied = positions.apply(account, movement)
        auditService.record(ShareAuditCommands.moved(action, movement.actorId, account, applied))
        return applied
    }

    private fun newAccount(
        actorId: UUID,
        memberId: UUID,
        product: ShareProduct,
        member: LockedMember,
    ) = NewShareAccount(
        organisationId = product.organisationId,
        memberId = memberId,
        shareProductId = product.id,
        registered = member.registered,
        productCode = product.code,
        openedOn = member.businessDate,
        openedBy = actorId,
    )

    private fun requireValid(
        command: ContributeSharesCommand,
        product: ShareProduct,
    ) {
        requireAmount(command.amount, product)
        val reference = command.sourceReference
        if (reference.isBlank() || reference.length > MAX_SOURCE_REFERENCE ||
            RESERVED_REFERENCES.any(reference::startsWith)
        ) {
            invalid(
                ShareAccountErrors.SOURCE_REFERENCE_INVALID,
                "The source reference is 1 to $MAX_SOURCE_REFERENCE characters and does not " +
                    "start with ${RESERVED_REFERENCES.joinToString(" or ")}.",
            )
        }
    }

    private fun requireAmount(
        amount: BigDecimal,
        product: ShareProduct,
    ) {
        if (amount.signum() <= 0 || !ShareAmounts.fits(amount, product.currencyCode)) {
            invalid(
                ShareAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
    }

    /**
     * The terms of a payment taken on [today], or those [earlier], the same payment, was taken
     * under: a version approved since must not turn a retry into a conflict.
     */
    private fun termsOn(
        product: ShareProduct,
        today: LocalDate,
        earlier: ShareMovement? = null,
    ): ShareProductVersion =
        if (earlier == null) {
            versions.inForce(product.organisationId, setOf(product.id), today)[product.id]
        } else {
            versions.inForceWhen(product, earlier.valueDate, earlier.createdAt)
        }
            ?: conflict(
                ShareAccountErrors.PRODUCT_NOT_IN_FORCE,
                "No approved terms of the product are in force.",
            )

    private fun requireMayGrow(
        member: LockedMember,
        account: ShareAccount?,
    ) {
        if (!member.mayHoldMore) {
            conflict(
                ShareAccountErrors.MEMBER_NOT_ELIGIBLE,
                "Only an admitted member who is not leaving may add shares.",
            )
        }
        account?.let(::requireOpen)
    }

    private fun requireOpen(account: ShareAccount) {
        if (account.status != ShareAccountStatus.OPEN) {
            conflict(ShareAccountErrors.ACCOUNT_CLOSED, "The share account is closed.")
        }
    }

    private fun reversalReference(movement: ShareMovement) = "$REVERSAL_REFERENCE${movement.id}"

    /** What names an officer's payment, and the limit of a reference. */
    companion object {
        /** The source prefix of an officer's payment. */
        const val OFFICER_SOURCE = "officer"

        private const val REVERSAL_REFERENCE = "reversal:"
        private const val TRANSFER_REFERENCE = "transfer:"

        /** What names the movement of an opening batch. */
        const val OPENING_REFERENCE = "opening:"

        /** What names the movement of an offset. */
        const val OFFSET_REFERENCE = "offset:"

        /** What names the movement of a dividend turned into shares. */
        const val DIVIDEND_REFERENCE = "dividend:"

        /** What names the movement of the part of a dividend that pays for unpaid shares. */
        const val DIVIDEND_ARREARS_REFERENCE = "dividend-arrears:"

        /** What names the movement of a part of a receipt, which only the receipt undoes. */
        const val RECEIPT_REFERENCE = "payments:"

        /** The references of the module's own movements, which no payment may take. */
        val RESERVED_REFERENCES =
            setOf(
                REVERSAL_REFERENCE,
                TRANSFER_REFERENCE,
                OPENING_REFERENCE,
                OFFSET_REFERENCE,
                DIVIDEND_REFERENCE,
                DIVIDEND_ARREARS_REFERENCE,
                RECEIPT_REFERENCE,
            )

        /** Leaves room for the account id in the ledger's own 200-character key. */
        private const val MAX_SOURCE_REFERENCE = 150
    }
}

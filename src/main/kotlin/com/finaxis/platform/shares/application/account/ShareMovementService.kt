package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductStore
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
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

/**
 * The one writer of a share balance (ADR 0064 S12, S17): every movement is a posted journal, a
 * movement row, the account's balance and the tenant's total, together or not at all. Each method
 * joins the posting transaction of its caller and takes its locks in one order: the member, the
 * tenant's total, then the account.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What one movement writes and checks; each is used directly.
class ShareMovementService(
    private val guard: SharePermissionGuard,
    private val members: ShareMembers,
    private val products: ShareProductStore,
    private val versions: ShareProductVersionStore,
    private val positions: SharePositionStore,
    private val ledger: ShareLedgerPosting,
    private val cap: ShareOwnershipCap,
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
        val existingAccount = positions.lockAccountOf(organisation, command.memberId, product.id)
        val branch = existingAccount?.branchId ?: member.registered.homeBranchId
        if (!visibility.covers(branch)) throw unseen(visibility)
        val earlier =
            existingAccount?.let { positions.movementBySource(it, command.sourceReference) }
        earlier?.let { requireStanding(existingAccount, it) }
        val terms = termsOn(product, member.businessDate, earlier)
        if (earlier == null) {
            requireMayGrow(member, existingAccount)
            val held = positions.heldBy(organisation, command.memberId, product.currencyCode)
            cap.require(organisation, held, command.amount, total, member.businessDate)
        }
        val account = existingAccount ?: positions.open(newAccount(command, product, member))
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
        command: ContributeSharesCommand,
        product: ShareProduct,
        member: LockedMember,
    ) = NewShareAccount(
        organisationId = command.organisationId,
        memberId = command.memberId,
        shareProductId = product.id,
        branchId = member.registered.homeBranchId,
        accountNumber = "${member.registered.memberNumber}-${product.code}",
        openedOn = member.businessDate,
        openedBy = command.actorId,
    )

    private fun requireValid(
        command: ContributeSharesCommand,
        product: ShareProduct,
    ) {
        val fits = ShareAmounts.fits(command.amount, product.currencyCode)
        if (command.amount.signum() <= 0 || !fits) {
            invalid(
                ShareAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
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

    /**
     * The terms of a payment taken on [today], or those [earlier], the same payment, was taken
     * under: a version approved since must not turn a retry into a conflict.
     */
    private fun termsOn(
        product: ShareProduct,
        today: LocalDate,
        earlier: ShareMovement?,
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
        if (member.status !in MAY_HOLD_MORE) {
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

    /** What names an officer's payment, and the limits of a payment. */
    companion object {
        /** The source prefix of an officer's payment. */
        const val OFFICER_SOURCE = "officer"

        private const val REVERSAL_REFERENCE = "reversal:"

        /** The references of the module's own movements, which no payment may take. */
        val RESERVED_REFERENCES = setOf(REVERSAL_REFERENCE)

        /** Leaves room for the account id in the ledger's own 200-character key. */
        private const val MAX_SOURCE_REFERENCE = 150

        private val MAY_HOLD_MORE =
            setOf(
                MemberStandingStatus.ACTIVE,
                MemberStandingStatus.DORMANT,
                MemberStandingStatus.SUSPENDED,
            )
    }
}

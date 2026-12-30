package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Money to move to the account [toAccountId] of the family of [to]. */
data class RequestTransferCommand(
    val to: FamilyPolicy,
    val toAccountId: UUID,
    val amount: BigDecimal,
    /** Who signed for a joint, group or company member who gives money to another member. */
    val signedBy: Set<UUID> = emptySet(),
) {
    override fun toString(): String = "RequestTransferCommand(to=$to)"
}

/**
 * Moves money between members' accounts inside the society (#589, ADR 0068 N8). The family says
 * what may leave it: nothing leaves non-withdrawable deposits this way, whoever asks. Another
 * member's savings are reached only where the market's pack allows it, and their non-withdrawable
 * deposits never are.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DepositTransferService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val members: DepositMembers,
    private val movements: DepositMovementService,
    private val regulations: RegulatoryPolicy,
) {
    /** Moves the money of [command] out of [accountId], an account of [policy]'s family. */
    fun transfer(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        command: RequestTransferCommand,
    ): DepositTransfer {
        val organisation = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                organisation,
                DepositPermissions.SAVINGS_TRANSFER,
            )
        val from =
            reader.account(
                FamilyScope(organisation, policy.family),
                accountId,
                visibility.restriction,
            ) ?: throw unseen(visibility)
        val event =
            policy.transferTo(command.to)
                ?: conflict(
                    DepositAccountErrors.TRANSFER_NOT_ALLOWED,
                    "Money does not leave these deposits before the member does.",
                )
        val to = destination(from, command)
        val held = lockMembers(from, to)
        val payer = held.getValue(from.memberId)
        requirePayer(payer)
        if (!held.getValue(to.memberId).mayPayIn) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member who would receive the money is leaving or has left.",
            )
        }
        val today = payer.businessDate
        val gift = to.memberId != from.memberId
        if (gift) requireGift(organisation, payer, command, today)
        return movements.transfer(
            TransferDepositCommand(
                organisationId = organisation,
                actorId = actor.actorId,
                // Named before the write: both movements and the ledger's key carry it.
                transferId = uuidV7(),
                fromAccountId = from.id,
                toAccountId = to.id,
                event = event,
                amount = command.amount,
                today = today,
                // Only a gift asks for signatures, so only then are the names checked and kept.
                signedBy = if (gift) command.signedBy else emptySet(),
            ),
        )
    }

    /** The account to pay into. The officer names one of another branch too, as with a receipt. */
    private fun destination(
        from: DepositAccount,
        command: RequestTransferCommand,
    ): DepositAccount {
        val scope = FamilyScope(from.organisationId, command.to.family)
        val to = reader.account(scope, command.toAccountId, null)
        if (to == null || !pays(from, to)) {
            invalid(
                DepositAccountErrors.DESTINATION_INVALID,
                "The money cannot go to an account like the one named.",
            )
        }
        return to
    }

    /** Another member is paid only into the family the money comes from. */
    private fun pays(
        from: DepositAccount,
        to: DepositAccount,
    ): Boolean = to.id != from.id && (to.memberId == from.memberId || to.family == from.family)

    private fun lockMembers(
        from: DepositAccount,
        to: DepositAccount,
    ): Map<UUID, LockedDepositor> =
        sortedSetOf(from.memberId, to.memberId).associateWith {
            checkNotNull(members.lockAdmitted(from.organisationId, it)) {
                "An account belongs to an admitted member."
            }
        }

    private fun requirePayer(payer: LockedDepositor) {
        if (!payer.mayTakeOut) {
            conflict(
                DepositAccountErrors.MEMBER_RESTRICTED,
                "The member may not take money out as they stand.",
            )
        }
    }

    /** Requires that the market allows a transfer to another member, and who signed for it. */
    private fun requireGift(
        organisationId: UUID,
        payer: LockedDepositor,
        command: RequestTransferCommand,
        today: LocalDate,
    ) {
        val allowed =
            regulations
                .forTenant(organisationId, today)
                .deposits
                .memberToMemberTransferAllowed()
        if (!allowed) {
            conflict(
                DepositAccountErrors.MEMBER_TRANSFER_NOT_ALLOWED,
                "The regulatory pack does not allow a transfer to another member.",
            )
        }
        val mandate = payer.mandate
        val signed =
            if (mandate == null) {
                command.signedBy.isEmpty()
            } else {
                mandate.signatoryMemberIds.containsAll(command.signedBy) &&
                    command.signedBy.size >= mandate.requiredSignatories
            }
        if (!signed) {
            invalid(
                DepositAccountErrors.SIGNATORIES_INSUFFICIENT,
                "The signatories named do not satisfy the member's mandate.",
            )
        }
    }
}

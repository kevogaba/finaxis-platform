package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * The pledges of members' deposits (#590, ADR 0068 N9), for the module that lends. A legal order is
 * no pledge: a second person approves it as an account request ([DepositRequestActs]).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class DepositHoldService(
    private val members: DepositMembers,
    private val holds: DepositHoldStore,
    private val auditService: AuditService,
) : DepositHolds {
    override fun place(
        organisationId: UUID,
        actorId: UUID,
        pledges: List<DepositPledge>,
    ): List<UUID> {
        pledges.forEach { requireReference(it.obligationReference) }
        val owners =
            pledges.map { it.depositAccountId }.distinct().associateWith {
                holds.ownerOf(organisationId, it)
                    ?: conflict(DepositAccountErrors.HOLD_ACCOUNT_UNKNOWN, "No such account.")
            }
        owners.values.toSortedSet().forEach { requireStaying(organisationId, it) }
        lockAccounts(organisationId, owners.keys)
        return pledges.map { place(organisationId, actorId, it) }
    }

    override fun lockAccounts(
        organisationId: UUID,
        depositAccountIds: Set<UUID>,
    ) = depositAccountIds.sorted().forEach { holds.lockAccount(organisationId, it) }

    override fun lower(
        organisationId: UUID,
        actorId: UUID,
        kind: PledgeKind,
        obligationReference: String,
        remaining: BigDecimal,
    ) {
        val named = pledge(organisationId, kind, obligationReference)
        val account = checkNotNull(holds.lockAccount(organisationId, named.depositAccountId))
        // Read again under the lock: another release may have come first.
        val hold = pledge(organisationId, kind, obligationReference)
        if (remaining.signum() < 0 ||
            remaining > hold.amount ||
            !DepositAmounts.fits(remaining, account.currencyCode)
        ) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "A pledge is lowered to an amount of the currency, zero to end it.",
            )
        }
        if (remaining.signum() == 0) {
            holds.end(account, hold, DepositHoldStatus.RELEASED, actorId)
        } else {
            holds.lower(account, hold, remaining, actorId)
        }
        auditService.record(
            DepositAuditCommands.hold(
                if (remaining.signum() == 0) {
                    DepositAuditActions.HOLD_RELEASE
                } else {
                    DepositAuditActions.HOLD_LOWER
                },
                actorId,
                account,
                hold,
            ),
        )
    }

    /** Places one pledge on an account this transaction holds, after those placed before it. */
    private fun place(
        organisationId: UUID,
        actorId: UUID,
        pledge: DepositPledge,
    ): UUID {
        val account = checkNotNull(holds.lockAccount(organisationId, pledge.depositAccountId))
        requirePledgeable(account, pledge.amount)
        val hold =
            holds.place(
                account,
                DepositHoldKind.valueOf(pledge.kind.name),
                pledge.obligationReference,
                pledge.amount,
                actorId,
            ) ?: conflict(
                DepositAccountErrors.HOLD_REFERENCE_IN_USE,
                "Deposits are already pledged for this obligation.",
            )
        auditService.record(
            DepositAuditCommands.hold(DepositAuditActions.HOLD_PLACE, actorId, account, hold),
        )
        return hold.id
    }

    private fun requireStaying(
        organisationId: UUID,
        memberId: UUID,
    ) {
        if (members.lockAdmitted(organisationId, memberId)?.mayPayIn != true) {
            conflict(
                DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                "The member is leaving or has left.",
            )
        }
    }

    private fun requirePledgeable(
        account: DepositAccount,
        amount: BigDecimal,
    ) {
        if (account.status != DepositAccountStatus.OPEN) {
            conflict(DepositAccountErrors.ACCOUNT_NOT_OPEN, "The account is not open.")
        }
        if (amount.signum() <= 0 || !DepositAmounts.fits(amount, account.currencyCode)) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
        if (amount > account.available) {
            conflict(
                DepositAccountErrors.BALANCE_INSUFFICIENT,
                "The account does not have that much available.",
            )
        }
    }

    private fun pledge(
        organisationId: UUID,
        kind: PledgeKind,
        obligationReference: String,
    ): DepositHold =
        holds.activePledge(organisationId, DepositHoldKind.valueOf(kind.name), obligationReference)
            ?: conflict(
                DepositAccountErrors.HOLD_NOT_ACTIVE,
                "Nothing is pledged for this obligation.",
            )

    private fun requireReference(reference: String) =
        require(reference.isNotBlank() && reference.length <= MAX_REFERENCE) {
            "The obligation reference is blank or too long."
        }

    private companion object {
        const val MAX_REFERENCE = 200
    }
}

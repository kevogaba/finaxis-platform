package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositRequestKind
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** A legal order to hold money of an account. The string form holds nothing of it. */
data class LegalOrder(
    val amount: BigDecimal,
    /** The order's own reference: typed text, so personal data. */
    val reference: String,
) {
    override fun toString(): String = "LegalOrder(redacted)"
}

/** What a person asks to be done to an account, and what the kind of it needs stated. */
data class DepositAccountAct(
    val kind: DepositRequestKind,
    /** Exactly for [DepositRequestKind.PLACE_HOLD]. */
    val order: LegalOrder? = null,
    /** Exactly for [DepositRequestKind.RELEASE_HOLD]: the hold to end. */
    val holdId: UUID? = null,
) {
    override fun toString(): String = "DepositAccountAct(kind=$kind)"
}

/** Ends the term of a fixed or call deposit before its day (#596). */
fun interface EarlyTermEnding {
    /** Ends the term of [account], which the caller holds, for [actorId]. */
    fun end(
        account: DepositAccount,
        actorId: UUID,
    )
}

/**
 * What each kind of account request needs and does (ADR 0068 N9, N13). An act is judged when it is
 * asked for and again when it is approved, both on the locked account.
 */
@Component
class DepositRequestActs(
    private val accounts: DepositAccountStore,
    private val holds: DepositHoldStore,
    private val terms: EarlyTermEnding,
    private val dormant: DormantAccounts,
) {
    /** Holds what an act of [kind] needs held before the account [accountId] is. */
    fun hold(
        scope: FamilyScope,
        accountId: UUID,
        kind: DepositRequestKind,
    ) {
        if (kind == DepositRequestKind.REACTIVATE) dormant.holdMember(scope, accountId)
    }

    /** Refuses [act] when the locked [account] does not allow it now. */
    fun requirePossible(
        account: DepositAccount,
        act: DepositAccountAct,
    ) {
        requireStated(account, act)
        when (act.kind) {
            DepositRequestKind.PLACE_HOLD -> {
                if (account.status == DepositAccountStatus.CLOSED) {
                    conflict(DepositAccountErrors.ACCOUNT_CLOSED, "The account is closed.")
                }
            }

            DepositRequestKind.RELEASE_HOLD -> {
                legalHold(account, act)
            }

            DepositRequestKind.END_TERM -> {
                if (!account.termRunning) {
                    conflict(
                        DepositAccountErrors.REQUEST_NOT_POSSIBLE,
                        "The account has no term that runs.",
                    )
                }
            }

            DepositRequestKind.REACTIVATE -> {
                dormant.requireCanReturn(account)
            }

            else -> {
                target(account, act.kind)
            }
        }
    }

    /** Does [act] to the locked [account] for [actorId], and answers the hold it concerns. */
    fun perform(
        account: DepositAccount,
        act: DepositAccountAct,
        actorId: UUID,
    ): UUID? {
        requirePossible(account, act)
        return when (act.kind) {
            DepositRequestKind.PLACE_HOLD -> {
                val order = checkNotNull(act.order)
                holds
                    .place(
                        account,
                        DepositHoldKind.LEGAL,
                        order.reference,
                        order.amount,
                        actorId,
                    )?.id
                    ?: conflict(
                        DepositAccountErrors.HOLD_REFERENCE_IN_USE,
                        "The account is already held under this order.",
                    )
            }

            DepositRequestKind.RELEASE_HOLD -> {
                val hold = legalHold(account, act)
                holds.end(account, hold, DepositHoldStatus.RELEASED, actorId)
                hold.id
            }

            DepositRequestKind.END_TERM -> {
                terms.end(account, actorId)
                null
            }

            DepositRequestKind.REACTIVATE -> {
                dormant.reactivate(account, actorId)
                null
            }

            else -> {
                accounts.changeStatus(account, target(account, act.kind), actorId)
                null
            }
        }
    }

    private fun target(
        account: DepositAccount,
        kind: DepositRequestKind,
    ): DepositAccountStatus =
        kind.moves(account.status) ?: conflict(
            DepositAccountErrors.REQUEST_NOT_POSSIBLE,
            "This cannot be done to the account as it is now.",
        )

    /** A pledge is the lender's to release, so it is answered as no hold of the account. */
    private fun legalHold(
        account: DepositAccount,
        act: DepositAccountAct,
    ): DepositHold =
        holds
            .find(account, checkNotNull(act.holdId))
            ?.takeIf {
                it.kind == DepositHoldKind.LEGAL && it.status == DepositHoldStatus.ACTIVE
            }
            ?: conflict(
                DepositAccountErrors.HOLD_NOT_ACTIVE,
                "The account has no such legal hold in force.",
            )

    private fun requireStated(
        account: DepositAccount,
        act: DepositAccountAct,
    ) {
        val order = act.order
        val suits =
            (order != null) == (act.kind == DepositRequestKind.PLACE_HOLD) &&
                (act.holdId != null) == (act.kind == DepositRequestKind.RELEASE_HOLD) &&
                (order == null || order.reference.fits())
        if (!suits) {
            invalid(
                DepositAccountErrors.REQUEST_DETAILS_INVALID,
                "State the order to place a legal hold, the hold to release one, else neither.",
            )
        }
        if (order != null &&
            (
                order.amount.signum() <= 0 ||
                    !DepositAmounts.fits(order.amount, account.currencyCode)
            )
        ) {
            invalid(
                DepositAccountErrors.AMOUNT_INVALID,
                "The amount must be positive and fit the currency.",
            )
        }
    }

    private fun String.fits() = isNotBlank() && codePointCount(0, length) <= MAX_REFERENCE

    private companion object {
        const val MAX_REFERENCE = 200
    }
}

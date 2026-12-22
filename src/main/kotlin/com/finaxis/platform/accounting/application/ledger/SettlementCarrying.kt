package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/**
 * The signed balance of one account and one branch scope, in its own currency and in the
 * functional currency (ADR 0053), debit positive: `F` and `Φ` of ADR 0058.
 */
data class CarryingPosition(
    val ownCurrency: BigDecimal,
    val functional: BigDecimal,
)

/**
 * Reads the position a flagged settlement line reduces (ADR 0058 decision 3): the balances of one
 * **series**, an account and a branch scope as of the posting date, before the journal's own
 * lines. A null [branchId] is **head office**, never every branch.
 */
fun interface SettlementCarryingReader {
    /** The position of [accountId] in [branchId]'s scope on [asOf], in the tenant's currencies. */
    @Suppress("LongParameterList") // One series and one date: each is a distinct read key.
    fun positionAsOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        accountCurrency: String,
        functionalCurrency: String,
        asOf: LocalDate,
    ): CarryingPosition
}

/**
 * Restates the legs a caller flagged as settlements at their position's carrying value and derives
 * the realised gain or loss (ADR 0058 decisions 2, 3 and 5). A **pure object**: the engine hands
 * it the locked accounts and a reader, and it has nowhere to put a write.
 *
 * A flagged leg arrives converted at the market rate the caller declared, so the journal balances
 * at market (`M`). For each one this replaces the leg's functional amount with the carried value
 * `C` (the share of the position's functional value the settled units represent, the whole of it
 * when the position closes), keeps `M` in [PostingLeg.marketFunctionalAmount], and appends one
 * functional-currency line for `|M - C|` on the net realised account, on the side that restores
 * the balance. A leg that is not flagged is left exactly as it was.
 */
object SettlementCarrying {
    /** Whether any of [legs] is flagged, so the engine need not resolve the realised account. */
    fun anyFlagged(legs: List<PostingLeg>): Boolean = legs.any { it.settlesAtCarrying }

    /**
     * Restates [settled]'s flagged legs, reading each position through [carrying] on [postingDate]
     * for the leg's branch, and appends the derived realised lines on [realised]. A leg with no
     * branch of its own is in [branchId], the origin (#519, ADR 0061 B2 step 6). Returns [settled]
     * unchanged when nothing is flagged.
     */
    @Suppress("LongParameterList")
    fun restate(
        settled: SettledLegs,
        functionalCurrency: String,
        organisationId: UUID,
        branchId: UUID?,
        postingDate: LocalDate,
        accountOf: (UUID) -> GlAccount?,
        realised: GlAccount?,
        carrying: SettlementCarryingReader,
    ): SettledLegs {
        val flagged = settled.legs.filter { it.settlesAtCarrying }
        if (flagged.isEmpty()) {
            return settled
        }
        val realisedAccount =
            realised
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING,
                    safeDetail =
                        "A settlement line needs the organisation's FX-realised account to book " +
                            "its gain or loss to.",
                )
        // One settlement line per account and branch: the same account may settle in two branches.
        if (flagged.map { it.accountId to it.branchId }.distinct().size != flagged.size) {
            throw InvalidOperationException(
                code = PostingErrorCodes.SETTLEMENT_LINES_NOT_COMBINED,
                safeDetail =
                    "A journal carries one settlement line per account and branch; sum them.",
            )
        }
        val derived = mutableListOf<PostingLeg>()
        val restated =
            settled.legs.map { leg ->
                if (!leg.settlesAtCarrying) {
                    leg
                } else {
                    val account =
                        requireForeignMonetary(accountOf(leg.accountId), functionalCurrency)
                    val position =
                        carrying.positionAsOf(
                            organisationId,
                            leg.accountId,
                            leg.branchId ?: branchId,
                            account.currencyCode,
                            functionalCurrency,
                            postingDate,
                        )
                    val carried = carriedValue(leg, position, functionalCurrency)
                    realisedLine(leg, carried, realisedAccount, functionalCurrency)
                        ?.let(derived::add)
                    leg.copy(
                        marketFunctionalAmount = leg.functionalAmount,
                        functionalAmount = carried,
                    )
                }
            }
        return requireBalanced(restated + derived, functionalCurrency)
    }

    /** The flagged line's account is foreign and monetary, or it is not a settlement. */
    private fun requireForeignMonetary(
        account: GlAccount?,
        functionalCurrency: String,
    ): GlAccount {
        if (account == null || !account.isMonetary || account.currencyCode == functionalCurrency) {
            throw notReducing(
                "A settlement line names a foreign monetary account.",
            )
        }
        return account
    }

    private fun minorScale(currency: String) =
        MoneyPolicy.requireCurrency(currency).defaultFractionDigits

    /**
     * The carried value `C` of [leg], unsigned (ADR 0058 decision 3): `|Φ|` when the position
     * closes, `round(a × |Φ| / |F|)` otherwise. A line that does not move the own-currency
     * balance toward zero, or exceeds it, is not a settlement; a position with no usable carrying
     * value (a zero functional value, the wrong sign, or a result that rounds to zero) is refused
     * by its own code.
     */
    private fun carriedValue(
        leg: PostingLeg,
        position: CarryingPosition,
        functionalCurrency: String,
    ): BigDecimal {
        val own = position.ownCurrency
        val units = leg.amount.amount
        val reduces =
            when (leg.side) {
                PostingSide.CREDIT -> own.signum() > 0
                PostingSide.DEBIT -> own.signum() < 0
            }
        if (!reduces || units > own.abs()) {
            throw notReducing("A settlement line reduces the balance it names, and no more.")
        }
        val functional = position.functional
        val carried =
            if (units.compareTo(own.abs()) == 0) {
                functional.abs()
            } else {
                units
                    .multiply(functional.abs())
                    .divide(own.abs(), minorScale(functionalCurrency), RoundingMode.HALF_EVEN)
            }
        // A functional value of the wrong sign, or none, and a result that rounds to zero, have no
        // usable carrying value and share one refusal.
        if (functional.signum() != own.signum() || carried.signum() <= 0) {
            throw zeroCarrying()
        }
        return carried.setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING)
    }

    /**
     * The derived line for `M - C`, on the side of the flagged line when the market value is
     * higher and on the opposite side when it is lower, or null when the two agree (no line at
     * all, as a zero rounding leg writes none).
     */
    private fun realisedLine(
        leg: PostingLeg,
        carried: BigDecimal,
        realised: GlAccount,
        functionalCurrency: String,
    ): PostingLeg? {
        val market = requireNotNull(leg.functionalAmount) { "a settled leg is converted" }
        val difference =
            market
                .subtract(carried)
                .setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING)
        if (difference.signum() == 0) {
            return null
        }
        val side =
            if (difference.signum() > 0) {
                leg.side
            } else if (leg.side == PostingSide.DEBIT) {
                PostingSide.CREDIT
            } else {
                PostingSide.DEBIT
            }
        return PostingLeg(
            accountId = realised.id,
            side = side,
            amount = MonetaryAmount(difference.abs(), functionalCurrency),
            functionalPerUnitRate = BigDecimal.ONE.setScale(LegConversionPolicy.RATE_SCALE),
            functionalAmount = difference.abs(),
            // The realised line belongs to the branch whose position it settles (ADR 0061 B2).
            branchId = leg.branchId,
        )
    }

    private fun notReducing(detail: String) =
        InvalidOperationException(
            code = PostingErrorCodes.SETTLEMENT_NOT_REDUCING,
            safeDetail = detail,
        )

    private fun zeroCarrying() =
        InvalidOperationException(
            code = PostingErrorCodes.SETTLEMENT_CARRYING_VALUE_ZERO,
            safeDetail =
                "The position's carrying value for this settlement is zero; post the line " +
                    "without the settlement flag.",
        )
}

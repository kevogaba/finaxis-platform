package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.ledger.LegConversionPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.util.UUID

/**
 * One line of an opening batch as a caller supplied it, before it is judged (#520, ADR 0061 D4).
 *
 * [accountId] is null, or names no account the tenant holds live, when the account is unknown.
 * [branchId] null is head office; [branchUnresolved] is set when a branch *code* named no branch
 * of the tenant, which a null id cannot say. [exchangeRate] is null when the caller gave none. A
 * client never supplies the functional amount: [OpeningLinePolicy.derive] computes it.
 * [lineNumber] is the number the problem is reported under: a line's ordinal, or a CSV row.
 */
data class OpeningLineInput(
    val lineNumber: Int,
    val accountId: UUID?,
    val branchId: UUID?,
    val branchUnresolved: Boolean,
    val side: PostingSide,
    val amount: BigDecimal,
    val currencyCode: String,
    val exchangeRate: BigDecimal?,
    val subledgerItemCount: Int?,
)

/** A line the rules refuse, and the first rule it breaks ([OpeningLineCodes]). */
data class OpeningLineProblem(
    val lineNumber: Int,
    val code: String,
)

/**
 * The rules one opening line must pass, as pure functions (#520, ADR 0061 D4, R6, R7).
 *
 * A line is judged when it is written and again at submission and approval, by the same
 * [validate]: a rule the chart changed since (an account deactivated, a branch closed) refuses the
 * approval rather than posting into it. Each line gets its first failing rule, in the order of
 * [OpeningLineCodes], and no amount or account name is ever in a problem.
 */
object OpeningLinePolicy {
    /** A batch carries at most this many lines (the ERD and the JSON route's bound). */
    const val MAX_LINES = 2000

    /**
     * Refuses a batch with no line, or more than [MAX_LINES] (`accounting.opening_batch_empty`,
     * `accounting.opening_batch_too_large`).
     */
    fun requireSize(count: Int) {
        if (count < 1) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_BATCH_EMPTY,
                safeDetail = "An opening batch needs at least one line.",
            )
        }
        if (count > MAX_LINES) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_BATCH_TOO_LARGE,
                safeDetail = "An opening batch holds at most $MAX_LINES lines.",
            )
        }
    }

    /**
     * The problems of [lines], one per refused line, in the order given. [accounts] is keyed by
     * id, [knownBranches] holds the branch ids the tenant has, and [functionalCurrency] is the
     * batch's own.
     */
    fun validate(
        lines: List<OpeningLineInput>,
        accounts: Map<UUID, GlAccount>,
        knownBranches: Set<UUID>,
        functionalCurrency: String,
    ): List<OpeningLineProblem> {
        val seen = HashSet<Pair<UUID?, UUID?>>()
        return lines.mapNotNull { line ->
            firstFailure(line, accounts, knownBranches, functionalCurrency, seen)
                ?.let { OpeningLineProblem(line.lineNumber, it) }
        }
    }

    /**
     * The stored line for [input], numbered [lineNumber] (the batch's own order, from one), with
     * its declared rate and the functional amount computed from it. Call only on a line
     * [validate] passed.
     */
    fun derive(
        input: OpeningLineInput,
        account: GlAccount,
        lineNumber: Int,
        functionalCurrency: String,
    ): OpeningLine {
        val rate = rateOf(input, functionalCurrency)
        return OpeningLine(
            lineNumber = lineNumber,
            branchId = input.branchId,
            accountId = account.id,
            side = input.side,
            amount = input.amount,
            currencyCode = account.currencyCode,
            functionalPerUnitRate = rate,
            functionalAmount = functionalAmountOf(input.amount, rate, functionalCurrency),
            subledgerItemCount = input.subledgerItemCount,
        )
    }

    /**
     * The functional amount of an amount at [rate]: `amount x rate`, rounded `HALF_EVEN` once at
     * the functional currency's minor unit (ADR 0019).
     */
    fun functionalAmountOf(
        amount: BigDecimal,
        rate: BigDecimal,
        functionalCurrency: String,
    ): BigDecimal = MoneyPolicy.roundToMinorUnit(amount.multiply(rate), functionalCurrency)

    /**
     * The first rule [line] breaks, in [OpeningLineCodes]' order. The duplicate check comes last
     * and records the line, so a line that failed earlier is never counted as the first of two.
     */
    private fun firstFailure(
        line: OpeningLineInput,
        accounts: Map<UUID, GlAccount>,
        knownBranches: Set<UUID>,
        functionalCurrency: String,
        seen: MutableSet<Pair<UUID?, UUID?>>,
    ): String? {
        val account = line.accountId?.let(accounts::get)
        return accountFailure(account)
            ?: (
                if (line.branchUnresolved ||
                    (line.branchId != null && line.branchId !in knownBranches)
                ) {
                    OpeningLineCodes.BRANCH_UNKNOWN
                } else {
                    null
                }
            )
            ?: account?.let { valueFailure(line, it, functionalCurrency) }
            ?: (
                if (seen.add(
                        line.accountId to line.branchId,
                    )
                ) {
                    null
                } else {
                    OpeningLineCodes.DUPLICATE_ACCOUNT
                }
            )
    }

    /** The account rules: it exists, is postable, and admits the `OPENING` entry type. */
    private fun accountFailure(account: GlAccount?): String? =
        when {
            account == null -> OpeningLineCodes.ACCOUNT_UNKNOWN
            !account.isPostable -> OpeningLineCodes.ACCOUNT_NOT_POSTABLE
            refusesOpening(account) -> OpeningLineCodes.ACCOUNT_RESTRICTED
            else -> null
        }

    /** The value rules: currency, amount, rate, and a functional amount that is not zero. */
    private fun valueFailure(
        line: OpeningLineInput,
        account: GlAccount,
        functionalCurrency: String,
    ): String? =
        when {
            line.currencyCode != account.currencyCode -> OpeningLineCodes.CURRENCY_MISMATCH
            !amountIsValid(line.amount, account.currencyCode) -> OpeningLineCodes.AMOUNT_INVALID
            !rateIsValid(line, functionalCurrency) -> OpeningLineCodes.RATE_INVALID
            else -> functionalFailure(line, functionalCurrency)
        }

    /**
     * The functional amount the line derives must fit the ledger too: a large amount at a large
     * rate can exceed `NUMERIC(23, 6)` after conversion, though each input is valid alone (I1). It
     * is refused here, by row, before any write, rather than failing the line insert.
     */
    private fun functionalFailure(
        line: OpeningLineInput,
        functionalCurrency: String,
    ): String? {
        val functional =
            functionalAmountOf(line.amount, rateOf(line, functionalCurrency), functionalCurrency)
        return when {
            integerDigitsOf(functional) > MAX_INTEGER_DIGITS -> OpeningLineCodes.AMOUNT_INVALID
            functional.signum() == 0 -> OpeningLineCodes.ROUNDS_TO_ZERO
            else -> null
        }
    }
}

/** The integer digits of [value]: the digits left of the decimal point, zero below one. */
private fun integerDigitsOf(value: BigDecimal): Int = maxOf(value.precision() - value.scale(), 0)

/** The rate a line carries: one when it is functional, what it declared when it is foreign. */
private fun rateOf(
    input: OpeningLineInput,
    functionalCurrency: String,
): BigDecimal =
    if (input.currencyCode == functionalCurrency) {
        BigDecimal.ONE
    } else {
        requireNotNull(input.exchangeRate) { "a foreign line was validated with a rate" }
    }

/** Whether the account admits the `OPENING` entry type (R5: `INTER_BRANCH` does not). */
private fun refusesOpening(account: GlAccount): Boolean =
    try {
        GlAccountPostingPolicy.requireAdmitsEntryType(account, JournalEntryType.OPENING)
        false
    } catch (refusal: ApplicationException) {
        // The policy's own refusal is the answer: any entry-type refusal bars the line.
        check(refusal.code.isNotEmpty()) { "every refusal carries a code" }
        true
    }

/** Positive, at the currency's minor unit, and inside `NUMERIC(23, 6)`. */
private fun amountIsValid(
    amount: BigDecimal,
    currencyCode: String,
): Boolean {
    if (amount.signum() <= 0) {
        return false
    }
    val minorUnit = MoneyPolicy.requireCurrency(currencyCode).defaultFractionDigits
    val stripped = amount.stripTrailingZeros()
    return stripped.scale() <= minorUnit &&
        stripped.precision() - stripped.scale() <= MAX_INTEGER_DIGITS
}

/**
 * Functional: no rate, or one. Foreign: a rate that is positive, with at most ten decimals and
 * [LegConversionPolicy.RATE_MAX_INTEGER_DIGITS] integer digits, the bound the engine applies to a
 * declared rate (`NUMERIC(20, 10)`; I1).
 */
private fun rateIsValid(
    line: OpeningLineInput,
    functionalCurrency: String,
): Boolean {
    val rate = line.exchangeRate
    if (line.currencyCode == functionalCurrency) {
        return rate == null || rate.compareTo(BigDecimal.ONE) == 0
    }
    if (rate == null || rate.signum() <= 0) {
        return false
    }
    val stripped = rate.stripTrailingZeros()
    return stripped.scale() <= MAX_RATE_SCALE &&
        integerDigitsOf(stripped) <= LegConversionPolicy.RATE_MAX_INTEGER_DIGITS
}

/** `NUMERIC(23, 6)` integer digits, as the ledger stores a line. */
private const val MAX_INTEGER_DIGITS = 17

/** `NUMERIC(20, 10)`: the scale a declared rate is stored at. */
private const val MAX_RATE_SCALE = 10

/**
 * The codes a line problem carries, the first rule a line breaks (#520). They appear in a
 * refusal's detail as `Row n: code`, never beside a cell, amount or account name.
 */
object OpeningLineCodes {
    /** No live account of the tenant has the line's code or id. */
    const val ACCOUNT_UNKNOWN = "account_unknown"

    /** The account is not `ACTIVE` and postable (a header, or one not yet approved). */
    const val ACCOUNT_NOT_POSTABLE = "account_not_postable"

    /** The account does not admit the `OPENING` entry type (`INTER_BRANCH`, R5). */
    const val ACCOUNT_RESTRICTED = "account_restricted"

    /** The branch is not one of the tenant's. */
    const val BRANCH_UNKNOWN = "branch_unknown"

    /** The line's currency is not its account's. */
    const val CURRENCY_MISMATCH = "currency_mismatch"

    /** The amount is not positive, or carries more digits than the currency or the ledger holds. */
    const val AMOUNT_INVALID = "amount_invalid"

    /** The rate is missing or not positive for a foreign line, or not one for a functional line. */
    const val RATE_INVALID = "rate_invalid"

    /** The functional amount rounds to zero: the line would carry nothing into the ledger. */
    const val ROUNDS_TO_ZERO = "rounds_to_zero"

    /** The same account in the same branch is already a line of this batch. */
    const val DUPLICATE_ACCOUNT = "duplicate_account"
}

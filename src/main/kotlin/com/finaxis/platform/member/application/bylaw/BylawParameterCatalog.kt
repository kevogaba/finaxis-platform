package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.MemberType
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Currency

/** The closed set of by-law keys (ADR 0062 "Catalogue"); a version states each [required] one. */
enum class BylawParameterKey(
    /** The stored and wire name. */
    val key: String,
    /**
     * Whether a version has to state it. A key added while tenants are in use is not required, so
     * their pending and next versions stay valid; what needs its value refuses until it is stated.
     */
    val required: Boolean = true,
) {
    /** The admission fee: `{"amount": "<decimal>", "currency": "<functional>"}`. */
    ENTRANCE_FEE("entrance_fee"),

    /** The days a voluntary exit waits: 0 to 365. */
    EXIT_NOTICE_DAYS("exit_notice_days"),

    /** The months without activity before dormancy: 1 to 120. */
    DORMANCY_MONTHS("dormancy_months"),

    /** The member kinds the society admits: a non-empty, distinct list. */
    ALLOWED_MEMBER_TYPES("allowed_member_types"),

    /** The share capital every member holds at least (ADR 0064 S4): money, zero for none. */
    MINIMUM_SHARE_CAPITAL("minimum_share_capital", required = false),

    /** What a dividend is worked out on (ADR 0064 S6): one of the pack's bases. */
    DIVIDEND_BASIS("dividend_basis", required = false),

    /** Who earns a dividend (ADR 0064 S21). */
    DIVIDEND_ELIGIBILITY("dividend_eligibility", required = false),

    /**
     * The months from the first payment to pay the minimum share capital in full (ADR 0064 S8):
     * 0 to 120. The pack may state the most.
     */
    SHARE_BUILDUP_MONTHS("share_buildup_months", required = false),

    /**
     * Whether a dividend first pays the shares a member is behind with (ADR 0064 S21): true or
     * false. Not stated is false.
     */
    DIVIDEND_DEDUCTS_SHARE_ARREARS("dividend_deducts_share_arrears", required = false),

    /** Where a dividend goes unless the member chose (ADR 0064 S9). Not stated is `PAYABLE`. */
    DIVIDEND_DEFAULT_PAYOUT_ROUTE("dividend_default_payout_route", required = false),

    /** What a member's money pays first (ADR 0067 M5): each obligation type once, in order. */
    PAYMENT_ALLOCATION_PRIORITY("payment_allocation_priority", required = false),

    /** Where money goes that nothing was due for (ADR 0067 M5). Not stated is `PAYABLE`. */
    EXCESS_MONEY_ROUTE("excess_money_route", required = false),

    /** What a member owes when their cheque bounces (ADR 0067 M12): money. Not stated is none. */
    CHEQUE_BOUNCE_FEE("cheque_bounce_fee", required = false),

    /**
     * The least a member pays into their non-withdrawable deposits each month (ADR 0068 N4):
     * money. Not stated is none.
     */
    MINIMUM_MONTHLY_DEPOSIT("minimum_monthly_deposit", required = false),

    /**
     * Whether the yearly interest on member deposits is a cost of its year or a share of what the
     * year left over (ADR 0068 N6). Not stated is `EXPENSE`. Societies that chose differently have
     * income statements that cannot be compared.
     */
    DEPOSIT_INTEREST_SOURCE("deposit_interest_source", required = false),

    /** The balance that yearly interest is worked out on (ADR 0068 N6). */
    DEPOSIT_INTEREST_BASIS("deposit_interest_basis", required = false),

    /** Where that interest goes unless the member chose (ADR 0068 N6). Not stated: `DEPOSITS`. */
    DEPOSIT_INTEREST_DEFAULT_ROUTE("deposit_interest_default_route", required = false),

    /**
     * The savings a member may withdraw at once without having given notice (ADR 0068 N8): money.
     * Stated together with the days of notice; not stated is no notice, however much.
     */
    WITHDRAWAL_NOTICE_ABOVE("withdrawal_notice_above", required = false),

    /** How many days before it a larger withdrawal is announced (ADR 0068 N8). */
    WITHDRAWAL_NOTICE_DAYS("withdrawal_notice_days", required = false),

    /**
     * The most a member may owe on loans, as a multiple of their non-withdrawable deposits
     * (ADR 0069 N5): a decimal string above 0 and up to 100. Not stated is no limit of its own.
     */
    LOAN_DEPOSIT_MULTIPLE("loan_deposit_multiple", required = false),

    /**
     * The percent of a member's income that has to be left after every deduction and every
     * loan instalment (ADR 0069 N5): a decimal string above 0 and up to 100.
     */
    LOAN_MINIMUM_NET_PAY_PERCENT("loan_minimum_net_pay_percent", required = false),

    /** The months of membership before a first loan (ADR 0069 N5): 1 to 120. */
    LOAN_MINIMUM_MEMBERSHIP_MONTHS("loan_minimum_membership_months", required = false),

    /** The share capital a member needs before a loan (ADR 0069 N5): money. */
    LOAN_MINIMUM_SHARE_CAPITAL("loan_minimum_share_capital", required = false),
}

/** One stated key and its raw value, as a request or a stored row carries it. */
data class BylawParameterInput(
    val key: String,
    val value: Any?,
)

/**
 * The typed rules of the by-law keys (ADR 0062 D5, D6). [check] validates a whole set against the
 * tenant's functional currency and returns each value in its canonical JSON form (a money object, a
 * number or a list in [MemberType] order), in key order. It runs at proposal and again at approval.
 */
object BylawParameterCatalog {
    private const val MAX_AMOUNT_LENGTH = 40
    private const val MAX_INTEGER_DIGITS = 17
    private const val MAX_RATIO_SCALE = 6
    private const val AMOUNT = "amount"
    private const val CURRENCY = "currency"

    /** The whole numbers a key takes. */
    private val RANGES =
        mapOf(
            BylawParameterKey.EXIT_NOTICE_DAYS to 0L..365L,
            BylawParameterKey.DORMANCY_MONTHS to 1L..120L,
            BylawParameterKey.SHARE_BUILDUP_MONTHS to 0L..120L,
            BylawParameterKey.WITHDRAWAL_NOTICE_DAYS to 1L..90L,
            BylawParameterKey.LOAN_MINIMUM_MEMBERSHIP_MONTHS to 1L..120L,
        )

    /** The names a key takes. */
    private val CHOICES =
        mapOf(
            BylawParameterKey.DIVIDEND_BASIS to listOf("YEAR_END_BALANCE", "WEIGHTED_AVERAGE"),
            BylawParameterKey.DIVIDEND_ELIGIBILITY to
                listOf("HOLDER_AT_YEAR_END", "HELD_DURING_YEAR"),
            BylawParameterKey.DIVIDEND_DEFAULT_PAYOUT_ROUTE to
                listOf("SAVINGS", "CASH", "REINVEST", "PAYABLE"),
            BylawParameterKey.EXCESS_MONEY_ROUTE to listOf("SAVINGS", "PAYABLE"),
            BylawParameterKey.DEPOSIT_INTEREST_SOURCE to listOf("EXPENSE", "SURPLUS"),
            BylawParameterKey.DEPOSIT_INTEREST_BASIS to
                listOf("YEAR_END_BALANCE", "WEIGHTED_AVERAGE"),
            BylawParameterKey.DEPOSIT_INTEREST_DEFAULT_ROUTE to
                listOf("DEPOSITS", "SAVINGS", "CASH", "PAYABLE"),
        )

    /** Keys that mean nothing without each other. */
    private val TOGETHER =
        listOf(
            setOf(
                BylawParameterKey.WITHDRAWAL_NOTICE_ABOVE,
                BylawParameterKey.WITHDRAWAL_NOTICE_DAYS,
            ),
        )
    private val HUNDRED = BigDecimal(100)
    private val AMOUNT_TEXT = Regex("""\d+(\.\d+)?""")

    /** Validates [inputs] as a complete version, returning the canonical values by key. */
    fun check(
        inputs: List<BylawParameterInput>,
        currencyCode: String,
    ): Map<BylawParameterKey, Any> {
        val stated = LinkedHashMap<BylawParameterKey, Any?>()
        inputs.forEach { input ->
            val key =
                BylawParameterKey.entries.firstOrNull { it.key == input.key }
                    ?: refuse(
                        BylawErrors.PARAMETER_UNKNOWN,
                        "A parameter is not a by-law parameter.",
                    )
            if (key in stated) {
                refuse(BylawErrors.PARAMETER_DUPLICATE, "${key.key} is stated twice.")
            }
            stated[key] = input.value
        }
        BylawParameterKey.entries.firstOrNull { it.required && it !in stated }?.let {
            refuse(BylawErrors.PARAMETER_REQUIRED, "${it.key} is required.")
        }
        TOGETHER.firstOrNull { pair -> pair.count(stated::containsKey) == 1 }?.let { pair ->
            refuse(
                BylawErrors.PARAMETER_REQUIRED,
                "${pair.joinToString(" and ") { it.key }} are stated together.",
            )
        }
        return BylawParameterKey.entries
            .filter { it in stated }
            .associateWith { canonical(it, stated[it], currencyCode) }
    }

    private fun canonical(
        key: BylawParameterKey,
        value: Any?,
        currencyCode: String,
    ): Any =
        when (key) {
            BylawParameterKey.EXIT_NOTICE_DAYS,
            BylawParameterKey.DORMANCY_MONTHS,
            BylawParameterKey.SHARE_BUILDUP_MONTHS,
            BylawParameterKey.WITHDRAWAL_NOTICE_DAYS,
            BylawParameterKey.LOAN_MINIMUM_MEMBERSHIP_MONTHS,
            -> whole(key, value, RANGES.getValue(key))

            BylawParameterKey.ALLOWED_MEMBER_TYPES -> memberTypes(value)

            BylawParameterKey.ENTRANCE_FEE,
            BylawParameterKey.MINIMUM_SHARE_CAPITAL,
            BylawParameterKey.CHEQUE_BOUNCE_FEE,
            BylawParameterKey.MINIMUM_MONTHLY_DEPOSIT,
            BylawParameterKey.WITHDRAWAL_NOTICE_ABOVE,
            BylawParameterKey.LOAN_MINIMUM_SHARE_CAPITAL,
            -> money(key, value, currencyCode)

            BylawParameterKey.LOAN_DEPOSIT_MULTIPLE,
            BylawParameterKey.LOAN_MINIMUM_NET_PAY_PERCENT,
            -> upToHundred(key, value)

            BylawParameterKey.DIVIDEND_BASIS,
            BylawParameterKey.DIVIDEND_ELIGIBILITY,
            BylawParameterKey.DIVIDEND_DEFAULT_PAYOUT_ROUTE,
            BylawParameterKey.EXCESS_MONEY_ROUTE,
            BylawParameterKey.DEPOSIT_INTEREST_SOURCE,
            BylawParameterKey.DEPOSIT_INTEREST_BASIS,
            BylawParameterKey.DEPOSIT_INTEREST_DEFAULT_ROUTE,
            -> oneOf(key, value, CHOICES.getValue(key))

            BylawParameterKey.DIVIDEND_DEDUCTS_SHARE_ARREARS -> flag(key, value)

            BylawParameterKey.PAYMENT_ALLOCATION_PRIORITY -> priority(key, value)
        }

    private fun money(
        key: BylawParameterKey,
        value: Any?,
        currencyCode: String,
    ): Map<String, String> {
        val fields = value as? Map<*, *>
        val amountText = fields?.get(AMOUNT) as? String
        val stated = fields?.get(CURRENCY) as? String
        if (fields?.size != 2 || amountText == null || stated == null) {
            refuse(
                BylawErrors.VALUE_INVALID,
                "${key.key} is an object of an amount string and a currency.",
            )
        }
        if (stated != currencyCode) {
            refuse(
                BylawErrors.CURRENCY_NOT_FUNCTIONAL,
                "${key.key} is stated in the functional currency only.",
            )
        }
        val amount =
            amountText
                .takeIf { it.length <= MAX_AMOUNT_LENGTH && AMOUNT_TEXT.matches(it) }
                ?.let { BigDecimal(it).stripTrailingZeros() }
                ?.takeIf { it.precision() - it.scale() <= MAX_INTEGER_DIGITS }
                ?.takeIf { it.scale() <= Currency.getInstance(currencyCode).defaultFractionDigits }
                ?: refuse(
                    BylawErrors.VALUE_INVALID,
                    "${key.key}.amount is not a non-negative amount of the currency.",
                )
        return linkedMapOf(AMOUNT to amount.toPlainString(), CURRENCY to currencyCode)
    }

    /** A string, as an amount is, so that no reader rounds it. */
    private fun upToHundred(
        key: BylawParameterKey,
        value: Any?,
    ): String =
        (value as? String)
            ?.takeIf { it.length <= MAX_AMOUNT_LENGTH && AMOUNT_TEXT.matches(it) }
            ?.let { BigDecimal(it).stripTrailingZeros() }
            ?.takeIf { it.signum() > 0 && it <= HUNDRED && it.scale() <= MAX_RATIO_SCALE }
            ?.toPlainString()
            ?: refuse(
                BylawErrors.VALUE_INVALID,
                "${key.key} is a decimal string above 0 and up to 100, with 6 decimals at most.",
            )

    private fun whole(
        key: BylawParameterKey,
        value: Any?,
        range: LongRange,
    ): Int {
        val number =
            when (value) {
                is Int -> value.toLong()
                is Long -> value
                is BigInteger -> value.takeIf { it.bitLength() < Long.SIZE_BITS }?.toLong()
                else -> null
            }
        if (number == null || number !in range) {
            refuse(
                BylawErrors.VALUE_INVALID,
                "${key.key} is a whole number from ${range.first} to ${range.last}.",
            )
        }
        return number.toInt()
    }

    private fun oneOf(
        key: BylawParameterKey,
        value: Any?,
        allowed: List<String>,
    ): String =
        allowed.firstOrNull { it == value }
            ?: refuse(BylawErrors.VALUE_INVALID, "${key.key} is one of ${allowed.joinToString()}.")

    /** A complete order: a type left out would never be paid, and nobody would notice. */
    private fun priority(
        key: BylawParameterKey,
        value: Any?,
    ): List<String> {
        val types = ObligationType.entries.map { it.name }
        val stated = (value as? List<*>).orEmpty()
        if (stated.size != types.size || stated.toSet() != types.toSet()) {
            refuse(
                BylawErrors.VALUE_INVALID,
                "${key.key} is a list of each of ${types.joinToString()} once.",
            )
        }
        return stated.map { it as String }
    }

    private fun memberTypes(value: Any?): List<String> {
        val names = (value as? List<*>).orEmpty()
        val types =
            names.mapNotNull { name -> MemberType.entries.firstOrNull { it.name == name } }
        if (names.isEmpty() || types.size != names.size || types.toSet().size != types.size) {
            refuse(
                BylawErrors.VALUE_INVALID,
                "allowed_member_types is a non-empty list of distinct member types.",
            )
        }
        return types.sorted().map { it.name }
    }
}

private fun flag(
    key: BylawParameterKey,
    value: Any?,
): Boolean = value as? Boolean ?: refuse(BylawErrors.VALUE_INVALID, "${key.key} is true or false.")

private fun refuse(
    code: String,
    detail: String,
): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

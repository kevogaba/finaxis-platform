package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.InvalidOperationException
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
    private const val MAX_NOTICE_DAYS = 365L
    private const val MAX_DORMANCY_MONTHS = 120L
    private const val MAX_BUILDUP_MONTHS = 120L
    private const val MAX_AMOUNT_LENGTH = 40
    private const val MAX_INTEGER_DIGITS = 17
    private const val AMOUNT = "amount"
    private const val CURRENCY = "currency"
    private val DIVIDEND_BASES = listOf("YEAR_END_BALANCE", "WEIGHTED_AVERAGE")
    private val DIVIDEND_ELIGIBILITIES = listOf("HOLDER_AT_YEAR_END", "HELD_DURING_YEAR")
    private val PAYOUT_ROUTES = listOf("SAVINGS", "CASH", "REINVEST", "PAYABLE")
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
            BylawParameterKey.EXIT_NOTICE_DAYS -> whole(key, value, 0, MAX_NOTICE_DAYS)

            BylawParameterKey.DORMANCY_MONTHS -> whole(key, value, 1, MAX_DORMANCY_MONTHS)

            BylawParameterKey.ALLOWED_MEMBER_TYPES -> memberTypes(value)

            BylawParameterKey.ENTRANCE_FEE,
            BylawParameterKey.MINIMUM_SHARE_CAPITAL,
            -> money(key, value, currencyCode)

            BylawParameterKey.DIVIDEND_BASIS -> oneOf(key, value, DIVIDEND_BASES)

            BylawParameterKey.DIVIDEND_ELIGIBILITY -> oneOf(key, value, DIVIDEND_ELIGIBILITIES)

            BylawParameterKey.SHARE_BUILDUP_MONTHS -> whole(key, value, 0, MAX_BUILDUP_MONTHS)

            BylawParameterKey.DIVIDEND_DEDUCTS_SHARE_ARREARS -> flag(key, value)

            BylawParameterKey.DIVIDEND_DEFAULT_PAYOUT_ROUTE -> oneOf(key, value, PAYOUT_ROUTES)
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

    private fun whole(
        key: BylawParameterKey,
        value: Any?,
        minimum: Long,
        maximum: Long,
    ): Int {
        val number =
            when (value) {
                is Int -> value.toLong()
                is Long -> value
                is BigInteger -> value.takeIf { it.bitLength() < Long.SIZE_BITS }?.toLong()
                else -> null
            }
        if (number == null || number !in minimum..maximum) {
            refuse(
                BylawErrors.VALUE_INVALID,
                "${key.key} is a whole number from $minimum to $maximum.",
            )
        }
        return number.toInt()
    }

    private fun flag(
        key: BylawParameterKey,
        value: Any?,
    ): Boolean =
        value as? Boolean ?: refuse(BylawErrors.VALUE_INVALID, "${key.key} is true or false.")

    private fun oneOf(
        key: BylawParameterKey,
        value: Any?,
        allowed: List<String>,
    ): String =
        allowed.firstOrNull { it == value }
            ?: refuse(BylawErrors.VALUE_INVALID, "${key.key} is one of ${allowed.joinToString()}.")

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

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)
}

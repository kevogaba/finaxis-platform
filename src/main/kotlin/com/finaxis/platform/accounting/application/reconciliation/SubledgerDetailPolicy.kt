package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate
import java.util.UUID

/**
 * The contract for the drill-down detail a sub-ledger provider returns, enforced before a run is
 * written (#366, SEC-21).
 *
 * [com.finaxis.platform.accounting.SubledgerAggregate.detail] is stored on the evidence row and
 * returned to every `reconciliation.view` holder, and no product module exists yet to say what it
 * will want to put there. A future savings or loans provider could put a member's name or an
 * account number in it, and an evidence row cannot be edited afterwards. So the contract is stated
 * and checked rather than hoped for: the detail is **references, counts, flags and dates**, never
 * personal data or free text.
 *
 * - at most [MAX_ENTRIES] entries;
 * - every key an identifier: `[A-Za-z][A-Za-z0-9_]{0,63}`;
 * - every value `null`, a boolean, an integer or decimal number, a UUID, a date, or a token of at
 *   most [MAX_TOKEN_LENGTH] characters from `[A-Za-z0-9_.:/+-]` - so `SAV-000042` and `2026-01-01`
 *   pass, and a sentence with a space does not. Nested objects, lists and binary floating-point
 *   numbers (ADR 0019) are refused.
 *
 * A violation is **refused, not trimmed**, in the way an over-precise balance is refused rather
 * than rounded: the provider learns its contract is wrong, and no row is written. The refusal never
 * echoes a key that is not an identifier, or any value, because that is the very text this rule
 * keeps out of the evidence row.
 *
 * This is a shape-and-size check, not a personal-data detector: a provider that puts an account
 * number in a token field passes it. The guarantee is the contract, the bound and the provider's
 * own review. See `docs/database/accounting-erd.md` ("`subledger_detail_jsonb`").
 */
internal object SubledgerDetailPolicy {
    /** The most entries a provider may return. Accounting adds up to five of its own after them. */
    const val MAX_ENTRIES = 16

    /** The longest a string value may be. */
    const val MAX_TOKEN_LENGTH = 64

    private val KEY = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val TOKEN = Regex("[A-Za-z0-9_.:/+-]{1,$MAX_TOKEN_LENGTH}")

    /** Returns [detail] unchanged when it keeps the contract, or refuses the proof. */
    fun requireWithinContract(detail: Map<String, Any?>): Map<String, Any?> {
        if (detail.size > MAX_ENTRIES) {
            refuse("it has more than $MAX_ENTRIES entries")
        }
        detail.forEach { (key, value) ->
            if (!KEY.matches(key)) {
                refuse("a key is not an identifier")
            }
            if (!isReference(value)) {
                refuse("the value of '$key' is not a number, flag, date, identifier or short token")
            }
        }
        return detail
    }

    private fun isReference(value: Any?): Boolean =
        when (value) {
            null,
            is Boolean,
            is Byte,
            is Short,
            is Int,
            is Long,
            is BigInteger,
            is BigDecimal,
            is UUID,
            is LocalDate,
            -> true

            is String -> TOKEN.matches(value)

            else -> false
        }

    private fun refuse(why: String): Nothing =
        throw InvalidOperationException(
            code = PostingErrorCodes.SUBLEDGER_DETAIL_INVALID,
            safeDetail =
                "The sub-ledger's drill-down detail must be identifiers, counts, flags and " +
                    "dates; $why.",
        )
}

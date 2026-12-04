package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidRequestException

/**
 * The text bounds `V7` puts on a posting request and its lines, checked in the application so a
 * breach is a named refusal (PST-18, #398).
 *
 * Every rule here is the column's own `CHECK`, transcribed exactly, so nothing the database admits
 * is refused and nothing it refuses gets through:
 *
 * - `chk_posting_request_source_module`: `^[a-z][a-z0-9_]{0,63}$`;
 * - `chk_posting_request_source_entity_type` and `chk_posting_request_event_code`:
 *   `^[A-Z][A-Z0-9_]{0,63}$`;
 * - `chk_posting_request_source_reference`: 1 to 200 characters and not `btrim`-empty, where
 *   PostgreSQL's `char_length` counts code points and its one-argument `btrim` strips spaces only,
 *   so a reference of a tab is admitted as it always was;
 * - `chk_posting_request_narrative`, `chk_journal_entry_narrative` and
 *   `chk_journal_line_narrative`: at most 500 characters (code points).
 *
 * [requireRequest] runs in [PostingEngine.post] before the claim: the request's fields are known
 * there, a value that breaches them can never have posted, so the check can never turn a faithful
 * replay into a refusal. [requireLegNarrative] runs where the legs exist, in [PostingLegsPolicy],
 * and that is after the claim for **every** posting, explicit legs included: the legs are produced
 * inside the claim, and a replay must not be re-validated against the rules in force now (ADR
 * 0023). It still runs before any journal row; the claim is itself a write, rolled back with the
 * caller's transaction like every post-claim refusal. Before this, each breach reached PostgreSQL
 * after the claim and came back as a `DataIntegrityViolationException`, a 500; now it is a 400
 * (`InvalidRequestException`).
 *
 * The idempotency key gets no shape rule beyond the column's: the posting contract has always
 * admitted any 1-200 character non-blank key, and narrowing it is a contract change no product
 * has asked for. The detail of a refusal names the field and its rule, never the value.
 */
object PostingRequestBounds {
    /** `chk_posting_request_source_reference`: at most this many characters. */
    const val MAX_SOURCE_REFERENCE_LENGTH = 200

    /** The narrative columns of `posting_request`, `journal_entry` and `journal_line`. */
    const val MAX_NARRATIVE_LENGTH = 500

    private val SOURCE_MODULE = Regex("[a-z][a-z0-9_]{0,63}")
    private val UPPER_CODE = Regex("[A-Z][A-Z0-9_]{0,63}")

    /** Refuses a request whose source, event code or narrative its columns could not store. */
    fun requireRequest(request: LedgerPostingRequest) {
        val source = request.source
        requireThat(
            SOURCE_MODULE.matches(source.sourceModule),
            "source module",
            "a lower-case identifier of at most 64 characters",
        )
        requireThat(
            UPPER_CODE.matches(source.sourceType),
            "source type",
            "an upper-case code of at most 64 characters",
        )
        requireThat(
            source.idempotencyKey.codePointLength() in 1..MAX_SOURCE_REFERENCE_LENGTH &&
                source.idempotencyKey.any { it != ' ' },
            "source reference",
            "1 to $MAX_SOURCE_REFERENCE_LENGTH characters, not only spaces",
        )
        requireThat(
            UPPER_CODE.matches(request.eventCode),
            "event code",
            "an upper-case code of at most 64 characters",
        )
        requireNarrative(request.narrative, "narrative")
    }

    /** Refuses a leg narrative `chk_journal_line_narrative` could not store. */
    fun requireLegNarrative(narrative: String?) = requireNarrative(narrative, "leg narrative")

    private fun requireNarrative(
        narrative: String?,
        field: String,
    ) = requireThat(
        narrative == null || narrative.codePointLength() <= MAX_NARRATIVE_LENGTH,
        field,
        "at most $MAX_NARRATIVE_LENGTH characters",
    )

    private fun String.codePointLength(): Int = codePointCount(0, length)

    private fun requireThat(
        admitted: Boolean,
        field: String,
        rule: String,
    ) {
        if (!admitted) {
            throw InvalidRequestException(
                code = PostingErrorCodes.POSTING_REQUEST_FIELD_INVALID,
                safeDetail = "The posting's $field must be $rule.",
            )
        }
    }
}

package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/**
 * A stable digest of what a posting asked for, so a retry can be told from a conflicting reuse of
 * the same source reference without storing the request.
 *
 * Computed from the caller's inputs - the source triple, the event, the entry type, the branch,
 * correction and reversal lineage, the dates **as the caller asserted them** (each null when
 * omitted), the functional currency,
 * [LedgerPostingRequest.productClass] and [LedgerPostingRequest.financialFacts] - never from the
 * resolved legs. That is deliberate, not an oversight: claiming the source reference has to happen
 * before a rule-resolved posting's legs can safely be asked for (see [PostingEngine]), so nothing
 * the digest covers may depend on resolving them. [LedgerPostingRequest.productClass] and
 * [LedgerPostingRequest.financialFacts] are what still give a rule-resolved posting selector- and
 * amount-level discrimination without that resolution: both are the caller's own asserted inputs,
 * known before any rule ever runs, for [com.finaxis.platform.accounting.application.posting.PostingService]
 * callers. Reversal and manual journals leave both empty/null and need neither: both derive their
 * source reference from an already-immutable record (the journal being reversed, the approved
 * manual journal's own id), so the same reference can never legitimately name two different
 * amounts or route through two different rules. Narratives are excluded: a retry that rewords its
 * description is not a different financial fact. Each fact's amount is fed through
 * [com.finaxis.platform.accounting.domain.MoneyPolicy.requireSettledOrZero] before hashing, so two
 * requests that name the same amount at a different scale - `500.0` against `500.00` - collapse to
 * the same fingerprint instead of a spurious conflict. Each fact's
 * [com.finaxis.platform.accounting.application.posting.FinancialFact.positionReference] is hashed
 * with it: it is an identifier of the subsidiary position the amount moved, not a description of
 * it, so the same source reference re-presented against a different position is a materially
 * different posting and must conflict rather than quietly return the first request's receipt.
 *
 * The dates are the caller's, never the resolved ones (#357). An omitted date defaults to the
 * tenant business date, so a resolved date is a fact about the *day the request arrived*, not about
 * the request: a faithful retry that names no dates and arrives after the business date advanced
 * would resolve differently, hash differently and be refused as a conflicting reuse of its own
 * source reference. Hashing what was asserted makes that retry match. The resolved dates are still
 * recorded - on the claim and on the journal - and the replay answers from the journal, so nothing
 * about what was booked is lost by not hashing them. A request that names a date and one that omits
 * it are different requests even when the date named is today's: the caller asserted different
 * things.
 *
 * A fact's [com.finaxis.platform.accounting.application.posting.FinancialFact.functionalPerUnitRate]
 * is hashed **only when the fact declares one** (ADR 0050 decision 11), after the fact's other
 * fields, behind its own marker byte ([RATE]), validated by [LegConversionPolicy.requireRate]
 * and scaled to [LegConversionPolicy.RATE_SCALE] places so `129.5` and `129.50` hash alike. A fact
 * with no rate adds nothing, so every request fingerprinted before rates existed keeps its digest
 * and a replay across that upgrade is still a replay; a retry that declares a different rate is a
 * different posting and conflicts. The marker keeps the encoding injective: every other field
 * starts with [ABSENT] or [PRESENT], so a rate can never be read as the start of the next fact's
 * code. ADR 0023 deliberately has no version marker, and this is the smallest change that keeps
 * that true.
 *
 * Every field is fed through [MessageDigest.updateField], which precedes each value with a marker
 * byte and, when present, a fixed-width byte-length before the value's own bytes. That makes the
 * encoding unambiguous for a fixed field schema without a human-readable separator the data could
 * itself contain - the injectivity property a delimiter-joined string cannot offer, since
 * [com.finaxis.platform.accounting.domain.PostingLeg.subledgerReference] and other free-text fields
 * are bounded in length only, never in content.
 */
object PostingFingerprint {
    private const val ALGORITHM = "SHA-256"
    private const val ABSENT: Byte = 0
    private const val PRESENT: Byte = 1
    private const val RATE: Byte = 2

    /**
     * The marker of a named account mapping set (#518, ADR 0061 D2). Written only when a posting
     * names one, so every digest of a request without one is the digest it always was. [BRANCH]
     * is 3, the next marker (#519).
     */
    private const val MAPPING_SET: Byte = 4

    /**
     * The marker of a fact's branch (#519, ADR 0061 D3). Written only for a fact that names one,
     * so a single-branch request keeps the digest it always had; the origin's own branch is hashed
     * as null (R1), so an explicit origin and an omitted one are one request.
     */
    private const val BRANCH: Byte = 3

    /** Computes the lower-case hex SHA-256 that `chk_posting_request_fingerprint` expects. */
    fun of(
        request: LedgerPostingRequest,
        branchId: UUID?,
        currencyCode: String,
    ): String {
        val digest = MessageDigest.getInstance(ALGORITHM)
        val source = request.source
        digest.updateField(source.sourceModule)
        digest.updateField(source.sourceType)
        digest.updateField(source.sourceId.toString())
        digest.updateField(source.idempotencyKey)
        digest.updateField(request.eventCode)
        digest.updateField(request.entryType.name)
        digest.updateField(branchId?.toString())
        digest.updateField(request.correctsPostingRequestId?.toString())
        digest.updateField(request.reversesJournalEntryId?.toString())
        val dates = request.dates
        digest.updateField(dates.transactionDate?.toString())
        digest.updateField(dates.valueDate?.toString())
        digest.updateField(dates.postingDate?.toString())
        digest.updateField(currencyCode)
        digest.updateField(request.productClass)
        digest.updateFacts(request.financialFacts)
        request.mappingSetId?.let { digest.updateMarked(MAPPING_SET, it.toString()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Feeds the financial facts, settled, sorted and each with its optional parts, into the digest.
     * Sorted so the order a caller assembles them in does not change the digest.
     */
    private fun MessageDigest.updateFacts(facts: List<FinancialFact>) {
        // Settled to storage scale first, so a caller-supplied `500.0` and `500.00` hash
        // identically instead of conflicting on a difference that carries no financial meaning.
        // Sorted, like the legs an earlier revision hashed: a retry that happens to assemble its
        // facts in a different order is still the same request. Not deduplicated - a caller that
        // asserts the same code twice is a defect the resolver refuses later, and refusing it
        // consistently on every attempt requires the fingerprint to see both occurrences, not
        // collapse them first.
        facts
            .map { fact ->
                HashedFact(
                    code = fact.code,
                    // A fact may be zero (#609); the resolver then writes no line for it.
                    settled = MoneyPolicy.requireSettledOrZero(fact.amount),
                    positionReference = fact.positionReference,
                    rate = fact.functionalPerUnitRate?.let(LegConversionPolicy::requireRate),
                    branchId = fact.branchId,
                )
            }.sortedWith(
                compareBy(
                    { it.code },
                    { it.settled.amount.toPlainString() },
                    // The currency belongs in the key for the same reason the amount does: two
                    // facts of one code settle to the same plain string in different currencies
                    // (500.000000 KES and 500.000000 USD), and without this they tie, keep input
                    // order, and hash in that order.
                    { it.settled.currency },
                    // The reference's key is prefixed rather than coalesced to "". Coalescing
                    // would give an absent reference and an empty one the same key, and
                    // `sortedWith` is stable, so the two would keep *input* order - while
                    // `updateField` tells them apart by its marker byte. The same facts in two
                    // orders would then hash differently, which is what sorting is here to
                    // prevent. The prefix is injective: null is "0" and nothing else can be.
                    { fact -> fact.positionReference?.let { "1$it" } ?: "0" },
                    // Prefixed for the same reason: facts without a rate all tie here and keep the
                    // order they sorted to before rates existed.
                    { fact -> fact.rate?.let { "1${it.toPlainString()}" } ?: "0" },
                    // Last, and prefixed for the same reason: facts without a branch all tie here
                    // and keep the order they sorted to before branches existed (#519).
                    { fact -> fact.branchId?.let { "1$it" } ?: "0" },
                ),
            ).forEach { fact ->
                updateField(fact.code)
                updateField(fact.settled.amount.toPlainString())
                updateField(fact.settled.currency)
                updateField(fact.positionReference)
                fact.rate?.let { updateMarked(RATE, it.toPlainString()) }
                fact.branchId?.let { updateMarked(BRANCH, it.toString()) }
            }
    }

    /**
     * Feeds an optional part of a fact (a declared rate, a named mapping set, a branch) into the
     * digest behind its [marker] byte, length-prefixed as any other field. Called only when the
     * part is present, so a request without it keeps the encoding it always had, and the marker
     * keeps the encoding injective: no other field starts with a byte above [PRESENT].
     */
    private fun MessageDigest.updateMarked(
        marker: Byte,
        value: String,
    ) {
        update(marker)
        val bytes = value.toByteArray(Charsets.UTF_8)
        update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        update(bytes)
    }

    /** One fact as it is hashed: settled, its rate validated and scaled, its branch as given. */
    private data class HashedFact(
        val code: String,
        val settled: MonetaryAmount,
        val positionReference: String?,
        val rate: BigDecimal?,
        val branchId: UUID?,
    )

    /**
     * Feeds one field into the digest, unambiguously.
     *
     * A leading marker byte tells a null field from an empty string, which are otherwise
     * indistinguishable once hashed. A present field is then preceded by its length as a fixed
     * 4-byte big-endian integer rather than a decimal string, so nothing about the encoding depends
     * on the value never containing a delimiter character - there is no delimiter to contain.
     */
    private fun MessageDigest.updateField(value: String?) {
        if (value == null) {
            update(ABSENT)
            return
        }
        update(PRESENT)
        val bytes = value.toByteArray(Charsets.UTF_8)
        update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        update(bytes)
    }
}

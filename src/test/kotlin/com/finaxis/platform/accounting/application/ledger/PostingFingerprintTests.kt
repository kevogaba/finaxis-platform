package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Fingerprint composition after issue #89 (ADR 0023): computed from the caller's inputs - never
 * from the resolved legs, which the engine no longer has in hand at the point the fingerprint is
 * needed - with a length-prefixed encoding that cannot collide on delimiter content.
 * [LedgerPostingRequest.productClass] and [LedgerPostingRequest.financialFacts] are the exceptions
 * that still give a rule-resolved posting selector- and amount-level discrimination without
 * touching the legs.
 */
class PostingFingerprintTests {
    private val branchId: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
    private val correctsId: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000c1")
    private val reversesId: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
    private val context =
        AccountingContext(
            organisationId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
            branchId = branchId,
            actorId = UUID.fromString("00000000-0000-0000-0000-000000000002"),
        )
    private val source =
        AccountingSourceReference("savings", "SAVINGS_DEPOSIT", UUID.randomUUID(), "dep-1")

    /** A source whose id is fixed, so a digest of it is the same on every run. */
    private val fixedSource =
        AccountingSourceReference(
            "savings",
            "SAVINGS_DEPOSIT",
            UUID.fromString("00000000-0000-0000-0000-0000000000e1"),
            "dep-1",
        )
    private val day: LocalDate = LocalDate.of(2026, 8, 15)
    private val dates =
        PostingDateRequest(transactionDate = day, valueDate = day, postingDate = day)

    @Test
    fun `the digest is sixty-four lower-case hex characters`() {
        assertTrue(Regex("^[0-9a-f]{64}$").matches(fingerprint()), fingerprint())
    }

    @Test
    fun `the same request twice is the same fingerprint`() {
        assertEquals(fingerprint(), fingerprint())
    }

    @Test
    fun `a different branch is a different fingerprint`() {
        assertNotEquals(fingerprint(), fingerprint(branchId = null))
        assertNotEquals(fingerprint(branchId = branchId), fingerprint(branchId = reversesId))
    }

    @Test
    fun `a different correction or reversal target is a different fingerprint`() {
        val base = fingerprint()

        assertNotEquals(base, fingerprint(correctsPostingRequestId = correctsId))
        assertNotEquals(base, fingerprint(reversesJournalEntryId = reversesId))
        assertNotEquals(
            fingerprint(correctsPostingRequestId = correctsId),
            fingerprint(correctsPostingRequestId = reversesId),
        )
    }

    @Test
    fun `a different event code entry type date or currency is a different fingerprint`() {
        val base = fingerprint()

        assertNotEquals(base, fingerprint(eventCode = "SAVINGS_WITHDRAWAL"))
        assertNotEquals(base, fingerprint(entryType = JournalEntryType.MANUAL))
        assertNotEquals(
            base,
            fingerprint(dates = dates.copy(valueDate = day.plusDays(1))),
        )
        assertNotEquals(base, fingerprint(currencyCode = "UGX"))
    }

    @Test
    fun `a different source module type id or key is a different fingerprint`() {
        val base = fingerprint()

        assertNotEquals(base, fingerprint(source = source.copy(sourceModule = "loans")))
        assertNotEquals(base, fingerprint(source = source.copy(sourceType = "LOAN_REPAYMENT")))
        assertNotEquals(base, fingerprint(source = source.copy(sourceId = UUID.randomUUID())))
        assertNotEquals(base, fingerprint(source = source.copy(idempotencyKey = "dep-2")))
    }

    /**
     * The behaviour change ADR 0023 documents deliberately: since the claim happens before a
     * rule-resolved posting's legs can safely be asked for, the digest cannot depend on the
     * *resolved* legs. `financialFacts` is the caller's own asserted amounts, known before any
     * rule runs, and is what still gives amount-level discrimination without touching the legs.
     */
    @Test
    fun `resolved legs are not part of the fingerprint, but financial facts are`() {
        // No legs parameter exists to vary, on purpose: this pins the design so a future reviewer
        // who tries to add one back finds this assertion rather than rediscovering the reasoning.
        assertEquals(fingerprint(), fingerprint())

        val base = fingerprint(facts = listOf(fact("PRINCIPAL", "500.00")))
        assertNotEquals(base, fingerprint(facts = emptyList()))
        assertNotEquals(base, fingerprint(facts = listOf(fact("PRINCIPAL", "501.00"))))
        assertNotEquals(base, fingerprint(facts = listOf(fact("FEE", "500.00"))))
        assertNotEquals(base, fingerprint(facts = listOf(fact("PRINCIPAL", "500.00", "UGX"))))
    }

    /**
     * A position reference identifies the subsidiary position an amount moved; it is not a
     * description of it. Re-presenting the same source reference against a different position is a
     * materially different posting, so it must conflict rather than replay the first receipt.
     */
    @Test
    fun `a different position reference is a different fingerprint`() {
        val base =
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.00", positionReference = "SAV-1")))

        assertNotEquals(base, fingerprint(facts = listOf(fact("PRINCIPAL", "500.00"))))
        assertNotEquals(
            base,
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.00", positionReference = "SAV-2"))),
        )
        assertEquals(
            base,
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.00", positionReference = "SAV-1"))),
        )
    }

    @Test
    fun `financial facts in a different order are the same fingerprint`() {
        val facts = listOf(fact("PRINCIPAL", "500.00"), fact("FEE", "50.00"))

        assertEquals(fingerprint(facts = facts), fingerprint(facts = facts.reversed()))
    }

    /**
     * The order-independence above has to hold for the case the sort key can collapse.
     *
     * An absent position reference and an empty one are different bytes to the digest - the marker
     * byte tells them apart - so they must also be different to the comparator. Coalescing null to
     * `""` while sorting made them equal keys, and a stable sort then preserved input order, so the
     * same two facts presented in two orders produced two fingerprints: a faithful retry reported
     * as a conflict. Duplicate codes are deliberately not collapsed here (the resolver refuses them
     * later, and refusing consistently needs the digest to see both), which is what makes this
     * reachable at all.
     */
    @Test
    fun `an absent and an empty position reference sort deterministically`() {
        val facts =
            listOf(
                fact("PRINCIPAL", "500.00", positionReference = null),
                fact("PRINCIPAL", "500.00", positionReference = ""),
            )

        assertEquals(fingerprint(facts = facts), fingerprint(facts = facts.reversed()))
        assertNotEquals(
            fingerprint(facts = facts),
            fingerprint(facts = listOf(facts[0], facts[0])),
        )
    }

    /**
     * Regression for the fact sort key stopping at the amount.
     *
     * Two facts of one code in different currencies settle to the same plain string, so with only
     * `(code, amount)` in the comparator they tie, keep the caller's order, and hash in it - the
     * order-dependence the sort exists to remove. The digest itself has always distinguished them,
     * which is what makes the tie a defect rather than a harmless one: the same two facts supplied
     * in the other order would produce a different fingerprint and a faithful retry would be
     * refused as a `POSTING_REQUEST_CONFLICT`.
     */
    @Test
    fun `financial facts differing only in currency sort deterministically`() {
        val facts =
            listOf(
                fact("PRINCIPAL", "500.00", currency = "KES"),
                fact("PRINCIPAL", "500.00", currency = "USD"),
            )

        assertEquals(fingerprint(facts = facts), fingerprint(facts = facts.reversed()))
        assertNotEquals(
            fingerprint(facts = facts),
            fingerprint(facts = listOf(facts[0], facts[0])),
        )
    }

    /**
     * Regression for the amount scale being hashed raw: `500.0` and `500.00` are the same
     * settled amount at a different [java.math.BigDecimal] scale, and the fingerprint must not
     * tell them apart, or a faithful retry that happens to format its amount differently becomes a
     * spurious `POSTING_REQUEST_CONFLICT`.
     */
    @Test
    fun `a financial fact amount at a different scale is the same fingerprint`() {
        assertEquals(
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.00"))),
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.0"))),
        )
        assertEquals(
            fingerprint(facts = listOf(fact("PRINCIPAL", "500"))),
            fingerprint(facts = listOf(fact("PRINCIPAL", "500.000000"))),
        )
    }

    /** A fact of zero writes no line, but it is still what the caller said (#609). */
    @Test
    fun `a fact of zero is part of the fingerprint`() {
        val stated = fingerprint(facts = listOf(fact("PRINCIPAL", "500"), fact("FEES", "0")))

        assertEquals(
            stated,
            fingerprint(facts = listOf(fact("PRINCIPAL", "500"), fact("FEES", "0.00"))),
        )
        assertNotEquals(stated, fingerprint(facts = listOf(fact("PRINCIPAL", "500"))))
        assertNotEquals(
            stated,
            fingerprint(facts = listOf(fact("PRINCIPAL", "500"), fact("FEES", "1"))),
        )
    }

    /**
     * [com.finaxis.platform.accounting.domain.PostingRuleSelector] can route the same event code to
     * a different rule by product class, so the fingerprint must discriminate on it even when every
     * financial fact is identical - otherwise a retry with a different product class would silently
     * replay the original journal instead of conflicting.
     */
    @Test
    fun `a different product class is a different fingerprint`() {
        val base = fingerprint(productClass = "SAVINGS:REGULAR")

        assertNotEquals(base, fingerprint(productClass = null))
        assertNotEquals(base, fingerprint(productClass = "SAVINGS:PREMIUM"))
    }

    @Test
    fun `a named mapping set is part of the fingerprint`() {
        val withoutSet = fingerprint(source = fixedSource)
        val setA = UUID.fromString("0190d0a0-0000-7000-8000-00000000000a")
        val setB = UUID.fromString("0190d0a0-0000-7000-8000-00000000000b")

        assertNotEquals(withoutSet, fingerprint(source = fixedSource, mappingSetId = setA))
        assertNotEquals(
            fingerprint(source = fixedSource, mappingSetId = setA),
            fingerprint(source = fixedSource, mappingSetId = setB),
        )
        assertEquals(
            fingerprint(source = fixedSource, mappingSetId = setA),
            fingerprint(source = fixedSource, mappingSetId = setA),
        )
    }

    /**
     * A request that names no mapping set keeps the digest it had before mapping sets existed
     * (ADR 0061 D2). The value is pinned as a literal, never compared with the same call's output,
     * which is what made the earlier version of this check pass whatever the encoding did. It was
     * derived outside the code, from the layout of `PostingFingerprint` at commit 918f871 (the
     * ADR 0023 field encoding: a marker byte per field, a 4-byte length before each present value,
     * no marker 4 when no set is named), by a SHA-256 over those bytes for this request, with the
     * fixed source, the three dates and the branch below. The same derivation reproduces
     * [GOLDEN_MAPPING_SET_DIGEST] for the named-set request, so the model is checked against
     * code that was already pinned.
     */
    @Test
    fun `no mapping set is the digest a request always had`() {
        assertEquals(
            GOLDEN_NO_MAPPING_SET_DIGEST,
            fingerprint(source = fixedSource, mappingSetId = null),
        )
    }

    @Test
    fun `a request naming a mapping set keeps the digest pinned for it`() {
        assertEquals(
            GOLDEN_MAPPING_SET_DIGEST,
            fingerprint(
                source = fixedSource,
                mappingSetId = UUID.fromString("0190d0a0-0000-7000-8000-00000000000a"),
            ),
        )
    }

    @Test
    fun `the dates hashed are the ones the caller asserted, not the ones they resolve to`() {
        // #357: an omitted date resolves to the business date of the day the request arrived, so
        // hashing the resolved date would make a faithful retry on a later day a conflict. Hashing
        // the assertion makes an omitted date and a named one different requests - each of them
        // stable however far the business date has moved.
        val omitted = fingerprint(dates = PostingDateRequest())

        assertEquals(omitted, fingerprint(dates = PostingDateRequest()))
        assertNotEquals(omitted, fingerprint(dates = PostingDateRequest(postingDate = day)))
        assertNotEquals(omitted, fingerprint(dates = PostingDateRequest(transactionDate = day)))
        assertNotEquals(omitted, fingerprint(dates = PostingDateRequest(valueDate = day)))
        assertNotEquals(
            fingerprint(dates = PostingDateRequest(postingDate = day)),
            fingerprint(dates = PostingDateRequest(transactionDate = day)),
            "the same date under a different name is a different assertion",
        )
    }

    /**
     * ADR 0050 decision 11: a fact that declares no rate adds nothing to the digest, so a request
     * fingerprinted before rates existed keeps its digest and a replay across the upgrade is still
     * a replay. The value was computed by the code as it stood before the rate was added, from a
     * request with every field fixed; a change to the encoding of a rate-less request fails here.
     */
    @Test
    fun `a request without a rate keeps the digest it had before rates existed`() {
        assertEquals(
            GOLDEN_RATE_LESS_DIGEST,
            fingerprint(
                source = fixedSource,
                facts =
                    listOf(
                        fact("PRINCIPAL", "500.00", positionReference = "SAV-1"),
                        fact("FEE", "2.50"),
                    ),
                productClass = "SAVINGS:REGULAR",
            ),
        )
    }

    @Test
    fun `a different declared rate is a different fingerprint, a rescaled one is not`() {
        val base = fingerprint(facts = listOf(usd("100.00", rate = "129.5")))

        assertNotEquals(base, fingerprint(facts = listOf(usd("100.00", rate = "129.6"))))
        assertNotEquals(base, fingerprint(facts = listOf(usd("100.00"))), "a rate is hashed")
        assertEquals(
            base,
            fingerprint(facts = listOf(usd("100.00", rate = "129.5000000000"))),
            "the rate is hashed at ten places, so trailing zeros carry no meaning",
        )
    }

    /**
     * ADR 0057 decision 6: an exchange's request is two facts in two currencies, each with its own
     * rate. The rounding leg a rule derives is a resolved leg and is never hashed, so the digest
     * is a function of the facts alone: order does not matter and either rate does.
     */
    @Test
    fun `an exchange request hashes its two rates and not the rounding leg it derives`() {
        fun given(rate: String) =
            FinancialFact(
                "GIVEN",
                MonetaryAmount(BigDecimal("100.01"), "USD"),
                functionalPerUnitRate = BigDecimal(rate),
            )

        fun received(rate: String) =
            FinancialFact(
                "RECEIVED",
                MonetaryAmount(BigDecimal("100.00"), "EUR"),
                functionalPerUnitRate = BigDecimal(rate),
            )

        val base =
            fingerprint(
                eventCode = "FX_EXCHANGE",
                facts = listOf(given("129.53"), received("129.542948")),
            )

        assertEquals(
            base,
            fingerprint(
                eventCode = "FX_EXCHANGE",
                facts = listOf(received("129.542948"), given("129.53")),
            ),
        )
        assertNotEquals(
            base,
            fingerprint(
                eventCode = "FX_EXCHANGE",
                facts = listOf(given("129.53"), received("129.542949")),
            ),
        )
        assertNotEquals(
            base,
            fingerprint(
                eventCode = "FX_EXCHANGE",
                facts = listOf(given("129.54"), received("129.542948")),
            ),
        )
    }

    @Test
    fun `a rate the engine would refuse is refused before it is hashed`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                fingerprint(facts = listOf(usd("100.00", rate = "0.00000000001")))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_INVALID, failure.code)
    }

    @Test
    fun `facts differing only in their rate sort deterministically`() {
        val one = usd("100.00", rate = "129.5")
        val other = usd("100.00", rate = "130")
        val unrated = usd("100.00")

        assertEquals(
            fingerprint(facts = listOf(one, other, unrated)),
            fingerprint(facts = listOf(unrated, other, one)),
        )
    }

    /**
     * The rate's marker byte is 2, where every field that can follow a fact's position reference
     * starts with 1 (the next fact's code, always present) and nothing follows the last one. So a
     * rate can never be read as the start of another fact: the requests below, which put the rate's
     * text where the next fact's code would be, hash differently.
     */
    @Test
    fun `a rate is never confused with the next fact`() {
        val rated = fingerprint(facts = listOf(usd("100.00", rate = "1.5")))
        val followed =
            fingerprint(facts = listOf(usd("100.00"), fact("1.5000000000", "100.00", "USD")))

        assertNotEquals(rated, followed)
        assertNotEquals(rated, fingerprint(facts = listOf(usd("100.00"))))
    }

    /**
     * A fact of another branch is hashed with that branch (#519, ADR 0061 D3). An explicit origin
     * is the origin's own, so it is normalised to null first (R1) and hashes as the omitted branch.
     */
    @Test
    fun `a fact of another branch differs, and an explicit origin is the omitted branch`() {
        val other = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        val plain = requestWith(listOf(fact("PRINCIPAL", "500.00")))

        assertNotEquals(
            PostingFingerprint.of(plain, branchId, "KES"),
            PostingFingerprint.of(
                requestWith(listOf(fact("PRINCIPAL", "500.00", branch = other))),
                branchId,
                "KES",
            ),
        )
        assertEquals(
            PostingFingerprint.of(plain, branchId, "KES"),
            PostingFingerprint.of(
                InterBranchSplit.normalise(
                    requestWith(listOf(fact("PRINCIPAL", "500.00", branch = branchId))),
                ),
                branchId,
                "KES",
            ),
        )
    }

    /** Facts that differ only in their branch sort the same whichever way they are assembled. */
    @Test
    fun `facts differing only in branch sort deterministically`() {
        val other = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        val origin = fact("PRINCIPAL", "500.00")
        val elsewhere = fact("PRINCIPAL", "500.00", branch = other)

        assertEquals(
            PostingFingerprint.of(requestWith(listOf(origin, elsewhere)), branchId, "KES"),
            PostingFingerprint.of(requestWith(listOf(elsewhere, origin)), branchId, "KES"),
        )
    }

    /** The digest of a fact in another branch, pinned: the marker, its length and the branch. */
    @Test
    fun `a fact naming another branch keeps the digest pinned for it`() {
        val other = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        val request =
            LedgerPostingRequest(
                context = context,
                source = fixedSource,
                eventCode = "SAVINGS_DEPOSIT",
                entryType = JournalEntryType.STANDARD,
                dates = dates,
                financialFacts = listOf(fact("PRINCIPAL", "500.00", branch = other)),
            )

        assertEquals(
            GOLDEN_BRANCH_DIGEST,
            PostingFingerprint.of(request, branchId, "KES"),
        )
    }

    private fun requestWith(facts: List<FinancialFact>) =
        LedgerPostingRequest(
            context = context,
            source = source,
            eventCode = "SAVINGS_DEPOSIT",
            entryType = JournalEntryType.STANDARD,
            dates = dates,
            financialFacts = facts,
        )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun fingerprint(
        source: AccountingSourceReference = this.source,
        eventCode: String = "SAVINGS_DEPOSIT",
        entryType: JournalEntryType = JournalEntryType.STANDARD,
        branchId: UUID? = this.branchId,
        correctsPostingRequestId: UUID? = null,
        reversesJournalEntryId: UUID? = null,
        dates: PostingDateRequest = this.dates,
        currencyCode: String = "KES",
        facts: List<FinancialFact> = emptyList(),
        productClass: String? = null,
        mappingSetId: UUID? = null,
    ) = PostingFingerprint.of(
        LedgerPostingRequest(
            context = context,
            source = source,
            eventCode = eventCode,
            entryType = entryType,
            dates = dates,
            correctsPostingRequestId = correctsPostingRequestId,
            reversesJournalEntryId = reversesJournalEntryId,
            financialFacts = facts,
            productClass = productClass,
            mappingSetId = mappingSetId,
        ),
        branchId,
        currencyCode,
    )

    private fun fact(
        code: String,
        amount: String,
        currency: String = "KES",
        positionReference: String? = null,
        branch: UUID? = null,
    ) = FinancialFact(
        code,
        MonetaryAmount(BigDecimal(amount), currency),
        positionReference,
        branchId = branch,
    )

    private fun usd(
        amount: String,
        rate: String? = null,
    ) = FinancialFact(
        "PRINCIPAL",
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = rate?.let(::BigDecimal),
    )
}

/** The digest of the fixed-source request that names a mapping set (#518). */
private const val GOLDEN_MAPPING_SET_DIGEST =
    "01b73a85efd6bee52fba724fc042978ee6690e3f699e27bb9d4c3b44aa483f35"

/** The digest of the fixed-source request that names no mapping set (see the test above). */
private const val GOLDEN_NO_MAPPING_SET_DIGEST =
    "184497ac41874962002cc18d7e32eb404890489231e298bac81b8e5ca84549e0"

/** The digest of the fixed-source request whose fact names another branch (#519). */
private const val GOLDEN_BRANCH_DIGEST =
    "828072e226580b7b06c891ef5aba6f5abdd4b63f088de48650693023114cd17d"

/** The digest [PostingFingerprintTests] pins for a rate-less request (ADR 0050 decision 11). */
private const val GOLDEN_RATE_LESS_DIGEST =
    "0a37293da3d20cdd7d40ecc2e214dd5b16bc1c65c1b51c7d12039262b1812c33"

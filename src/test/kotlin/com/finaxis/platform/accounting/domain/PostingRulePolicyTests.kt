package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PostingRulePolicyTests {
    private val cash = uuidV7()
    private val liability = uuidV7()
    private val fee = uuidV7()

    @Test
    fun `a role leg allocates only once resolved, and then exactly as its fixed account would`() {
        val role =
            PostingRuleLeg(
                legNumber = 1,
                side = PostingSide.DEBIT,
                account = LegAccount.Role(AccountRole.CASH),
                amountSource = "PRINCIPAL",
                amountPercentage = BigDecimal(100),
                isResidual = false,
                narrative = null,
            )
        val rule = listOf(role, leg(2, PostingSide.CREDIT, liability))
        val facts = mapOf("PRINCIPAL" to kes("1000.00"))

        assertFailsWith<IllegalStateException> { allocate(rule, facts) }

        val resolved = AccountMappingPolicy.resolve(rule, mapOf(AccountRole.CASH to cash))
        assertEquals(
            allocate(
                listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability)),
                facts,
            ),
            allocate(resolved, facts),
        )
    }

    @Test
    fun `a whole fact on each side allocates the fact exactly`() {
        val legs =
            allocate(
                listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability)),
                mapOf("PRINCIPAL" to kes("1000.00")),
            )

        assertEquals(listOf(cash, liability), legs.map { it.accountId })
        assertEquals(listOf(PostingSide.DEBIT, PostingSide.CREDIT), legs.map { it.side })
        assertEquals(listOf("1000.00", "1000.00"), legs.map { it.amount.amount.toPlainString() })
    }

    @Test
    fun `a split rounds half-even at the minor unit and the residual absorbs the remainder`() {
        // 33.333% of 100.00 is 33.33; the residual takes 66.67, so the split reproduces 100.00
        // exactly rather than 99.99 or 100.01.
        val legs =
            allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, percentage = "33.333"),
                    leg(3, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf("PRINCIPAL" to kes("100.00")),
            )

        assertEquals("33.33", legs[1].amount.amount.toPlainString())
        assertEquals("66.67", legs[2].amount.amount.toPlainString())
        assertEquals(
            legs[0].amount.amount,
            legs[1].amount.amount + legs[2].amount.amount,
            "debit equals the sum of the credits, so the engine's balance check will pass",
        )
    }

    @Test
    fun `a fact the intent does not supply or a fact no leg consumes is a resolution failure`() {
        val legs = listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability))

        val missing =
            assertFailsWith<InvalidOperationException> {
                allocate(legs, mapOf("FEE" to kes("1.00")))
            }
        assertEquals(PostingRulePolicy.FACT_UNUSED, missing.code)

        val unused =
            assertFailsWith<InvalidOperationException> {
                allocate(
                    legs,
                    mapOf("PRINCIPAL" to kes("1.00"), "FEE" to kes("1.00")),
                )
            }
        assertEquals(PostingRulePolicy.FACT_UNUSED, unused.code)

        val none =
            assertFailsWith<InvalidOperationException> {
                allocate(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, liability, source = "FEE"),
                    ),
                    mapOf("PRINCIPAL" to kes("1.00")),
                )
            }
        assertEquals(PostingRulePolicy.FACT_MISSING, none.code)
    }

    @Test
    fun `a fact's position reference reaches every leg derived from that fact, and only those`() {
        val legs =
            allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, source = "FEE"),
                    leg(3, PostingSide.CREDIT, liability, percentage = "40"),
                    leg(4, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf(
                    "PRINCIPAL" to kes("100.00", positionReference = "SAV-0001"),
                    "FEE" to kes("100.00"),
                ),
            )

        // Both credit legs of PRINCIPAL carry it, the split and the residual alike, and the debit
        // leg of the same fact does too: the reference identifies the position, not the direction.
        assertEquals(
            listOf("SAV-0001", null, "SAV-0001", "SAV-0001"),
            legs.map { it.subledgerReference },
        )
    }

    @Test
    fun `a fact's branch reaches every leg derived from that fact, and only those`() {
        val other = uuidV7()
        val legs =
            allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, source = "FEE"),
                    leg(3, PostingSide.CREDIT, liability, percentage = "40"),
                    leg(4, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf(
                    "PRINCIPAL" to kes("100.00", branchId = other),
                    "FEE" to kes("100.00"),
                ),
            )

        // Every leg of PRINCIPAL, debit and credit alike, is in the fact's branch; FEE names none,
        // so its leg stays the origin's (null).
        assertEquals(listOf(other, null, other, other), legs.map { it.branchId })
    }

    @Test
    fun `a position reference the journal line could not store is refused before anything posts`() {
        val legs = listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability))

        val blank =
            assertFailsWith<InvalidOperationException> {
                allocate(
                    legs,
                    mapOf("PRINCIPAL" to kes("1.00", positionReference = "   ")),
                )
            }
        assertEquals(PostingRulePolicy.SUBLEDGER_REFERENCE_INVALID, blank.code)

        val tooLong =
            assertFailsWith<InvalidOperationException> {
                allocate(
                    legs,
                    mapOf(
                        "PRINCIPAL" to
                            kes(
                                "1.00",
                                positionReference =
                                    "S".repeat(
                                        PostingRulePolicy.SUBLEDGER_REFERENCE_MAX_LENGTH + 1,
                                    ),
                            ),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.SUBLEDGER_REFERENCE_INVALID, tooLong.code)

        // Exactly at the bound is storable, so the check is a bound and not an off-by-one.
        allocate(
            legs,
            mapOf(
                "PRINCIPAL" to
                    kes(
                        "1.00",
                        positionReference =
                            "S".repeat(PostingRulePolicy.SUBLEDGER_REFERENCE_MAX_LENGTH),
                    ),
            ),
        )
    }

    /**
     * The bound counts what the column counts.
     *
     * `chk_journal_line_subledger_reference` is `char_length(...) BETWEEN 1 AND 200`, and
     * PostgreSQL's `char_length` counts characters. A supplementary character - anything outside
     * the Basic Multilingual Plane, which every emoji is - is one character there and two UTF-16
     * units in a Kotlin `String`, so measuring `length` would refuse at 100 of them a reference the
     * column stores happily, and the contract the caller reads would not be the one enforced.
     */
    @Test
    fun `a position reference is bounded in characters rather than UTF-16 units`() {
        val legs = listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability))
        val maximal = "\uD83C\uDFE6".repeat(PostingRulePolicy.SUBLEDGER_REFERENCE_MAX_LENGTH)

        allocate(
            legs,
            mapOf("PRINCIPAL" to kes("1.00", positionReference = maximal)),
        )

        val overLong = maximal + "\uD83C\uDFE6"
        val tooLong =
            assertFailsWith<InvalidOperationException> {
                allocate(
                    legs,
                    mapOf("PRINCIPAL" to kes("1.00", positionReference = overLong)),
                )
            }
        assertEquals(PostingRulePolicy.SUBLEDGER_REFERENCE_INVALID, tooLong.code)
    }

    @Test
    fun `a second residual leg is a duplicate only for the same fact and side`() {
        val debitResidual = leg(1, PostingSide.DEBIT, cash, residual = true)
        val sameFactAndSide = leg(2, PostingSide.DEBIT, fee, residual = true)
        val otherSide = leg(2, PostingSide.CREDIT, fee, residual = true)
        val otherFact = leg(2, PostingSide.DEBIT, fee, "FEE", residual = true)
        val share = leg(2, PostingSide.DEBIT, fee, percentage = "10")

        assertTrue(listOf(debitResidual, sameFactAndSide).hasDuplicateResidual())
        assertFalse(listOf(debitResidual, otherSide).hasDuplicateResidual())
        assertFalse(listOf(debitResidual, otherFact).hasDuplicateResidual())
        assertFalse(listOf(debitResidual, share).hasDuplicateResidual())
    }

    @Test
    fun `a version needs both sides and a residual wherever a fact is split`() {
        val oneSided =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(listOf(leg(1, PostingSide.DEBIT, cash)))
            }
        assertEquals(PostingRulePolicy.LEGS_ONE_SIDED, oneSided.code)

        val splitWithoutResidual =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, fee, percentage = "10"),
                        leg(3, PostingSide.CREDIT, liability, percentage = "90"),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.SPLIT_WITHOUT_RESIDUAL, splitWithoutResidual.code)

        val overAllocated =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, fee, percentage = "60"),
                        leg(3, PostingSide.CREDIT, liability, percentage = "60"),
                        leg(4, PostingSide.CREDIT, cash, residual = true),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.SPLIT_WITHOUT_RESIDUAL, overAllocated.code)

        PostingRulePolicy.requireWellFormed(
            listOf(
                leg(1, PostingSide.DEBIT, cash),
                leg(2, PostingSide.CREDIT, fee, percentage = "10"),
                leg(3, PostingSide.CREDIT, liability, residual = true),
            ),
        )
    }

    /** RUL-13 (#365): a version whose every fact nets the same way balances for no input. */
    @Test
    fun `legs that can never balance are refused, and legs that balance for some input are not`() {
        // One fact debited at 100% and credited at 60%: the debit exceeds the credit for every
        // positive amount, and nothing else in the rule can offset it.
        val shortCredit =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, liability, percentage = "60"),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.LEGS_NEVER_BALANCE, shortCredit.code)

        // The same fact on both sides evenly, plus a credit of a second fact that nothing debits.
        val extraCredit =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, liability),
                        leg(3, PostingSide.CREDIT, fee, source = "FEE"),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.LEGS_NEVER_BALANCE, extraCredit.code)

        // The opposite sign is refused the same way.
        assertEquals(
            PostingRulePolicy.LEGS_NEVER_BALANCE,
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash, percentage = "40"),
                        leg(2, PostingSide.CREDIT, liability),
                    ),
                )
            }.code,
        )

        // Admitted: facts that net in both directions balance when the product supplies amounts
        // that offset (a repayment's total against its principal and interest).
        PostingRulePolicy.requireWellFormed(
            listOf(
                leg(1, PostingSide.DEBIT, cash, source = "TOTAL"),
                leg(2, PostingSide.CREDIT, liability, source = "PRINCIPAL"),
                leg(3, PostingSide.CREDIT, fee, source = "INTEREST"),
            ),
        )
        // Admitted: a residual makes a side's share the whole fact however the rest is split.
        PostingRulePolicy.requireWellFormed(
            listOf(
                leg(1, PostingSide.DEBIT, cash),
                leg(2, PostingSide.CREDIT, fee, percentage = "2.5"),
                leg(3, PostingSide.CREDIT, liability, residual = true),
            ),
        )
        // Admitted: equal partial shares on the two sides net to nothing.
        PostingRulePolicy.requireWellFormed(
            listOf(
                leg(1, PostingSide.DEBIT, cash, percentage = "60"),
                leg(2, PostingSide.CREDIT, liability, percentage = "60"),
                leg(3, PostingSide.DEBIT, fee, source = "FEE"),
                leg(4, PostingSide.CREDIT, fee, source = "FEE"),
            ),
        )
    }

    /** RUL-03 (#365): which rules tie at the same specificity on some intent. */
    @Test
    fun `only a product-pinned rule and a currency-pinned rule of one event can tie`() {
        val byProduct = rule("PROD", productClass = "SAVINGS:REGULAR")
        val otherProduct = rule("OTHER-PROD", productClass = "LOANS:TERM")
        val byCurrency = rule("CCY", currencyCode = "KES")
        val otherCurrency = rule("OTHER-CCY", currencyCode = "USD")
        val any = rule("ANY")
        val both = rule("BOTH", productClass = "SAVINGS:REGULAR", currencyCode = "KES")
        val everything = listOf(byProduct, otherProduct, byCurrency, otherCurrency, any, both)

        assertEquals(
            listOf(byCurrency, otherCurrency),
            PostingRulePolicy.sameSpecificityRivals(byProduct, everything),
            "a product pin ties with any currency pin: some intent is in both",
        )
        assertEquals(
            listOf(byProduct, otherProduct),
            PostingRulePolicy.sameSpecificityRivals(byCurrency, everything),
        )
        assertEquals(
            emptyList(),
            PostingRulePolicy.sameSpecificityRivals(byProduct, listOf(byProduct, otherProduct)),
            "two product classes exclude each other, and a rule is never its own rival",
        )
        assertEquals(
            emptyList(),
            PostingRulePolicy.sameSpecificityRivals(any, everything),
            "specificity 0 has one rule per event, and the others are more specific",
        )
        assertEquals(
            emptyList(),
            PostingRulePolicy.sameSpecificityRivals(both, everything),
            "specificity 2 ties only with itself, which uq_posting_rule_selector forbids",
        )
        assertEquals(
            emptyList(),
            PostingRulePolicy.sameSpecificityRivals(
                byProduct,
                listOf(rule("OTHER-EVENT", currencyCode = "KES", eventCode = "OTHER")),
            ),
            "rules of another event are never candidates for the same intent",
        )
    }

    @Test
    fun `the most specific matching rule wins and ties fail fast`() {
        val any = rule("ANY")
        val byProduct = rule("PROD", productClass = "SAVINGS:REGULAR")
        val byCurrency = rule("CCY", currencyCode = "KES")
        val both = rule("BOTH", productClass = "SAVINGS:REGULAR", currencyCode = "KES")

        assertEquals(
            both,
            selected(listOf(any, byProduct, byCurrency, both), "SAVINGS:REGULAR", "KES"),
        )
        assertEquals(
            byProduct,
            selected(listOf(any, byProduct), "SAVINGS:REGULAR", "USD"),
        )
        assertEquals(
            any,
            selected(listOf(any, byProduct), "LOANS:TERM", "KES"),
        )
        assertIs<RuleSelection.None>(PostingRulePolicy.select(listOf(byProduct), "E", null, "KES"))
        assertIs<RuleSelection.None>(PostingRulePolicy.select(listOf(any), "OTHER", null, "KES"))

        // Two rules pinning one dimension each is a configuration defect, not a coin toss.
        assertIs<RuleSelection.Ambiguous>(
            PostingRulePolicy.select(listOf(byProduct, byCurrency), "E", "SAVINGS:REGULAR", "KES"),
        )
    }

    @Test
    fun `the currency dimension admits anything when unpinned and only its own when pinned`() {
        assertTrue(
            PostingRuleSelector("E").governsCurrency("KES"),
            "an unpinned currency dimension means any currency",
        )
        assertTrue(
            PostingRuleSelector("E", currencyCode = "KES").governsCurrency("KES"),
            "a pinned dimension admits the currency it pins",
        )
        assertFalse(
            PostingRuleSelector("E", currencyCode = "USD").governsCurrency("KES"),
            "a rule pinned to USD is never selected by facts in KES",
        )

        // It judges one dimension, never reachability, and the caller that reports it -
        // PostingRuleVersionPreview.selectorMatchesFactsCurrency - is named for that
        // narrowness. Two rules pinning one dimension each are ambiguous and both still pass here.
        val byProduct = rule("PROD", productClass = "SAVINGS:REGULAR")
        val byCurrency = rule("CCY", currencyCode = "KES")
        assertIs<RuleSelection.Ambiguous>(
            PostingRulePolicy.select(listOf(byProduct, byCurrency), "E", "SAVINGS:REGULAR", "KES"),
            "the pair is a configuration defect selection refuses",
        )
        assertTrue(
            byCurrency.selector.governsCurrency("KES"),
            "and the currency dimension of one of them is still, correctly, satisfied",
        )
    }

    /** A repayment that pays no fee this time states it as zero, and gets no line for it (#609). */
    @Test
    fun `a fact of zero gives no leg, and a negative one is refused`() {
        val legs =
            listOf(
                leg(1, PostingSide.DEBIT, cash),
                leg(2, PostingSide.CREDIT, liability),
                leg(3, PostingSide.DEBIT, cash, source = "FEE"),
                leg(4, PostingSide.CREDIT, fee, source = "FEE"),
            )

        fun allocated(charged: String) =
            allocate(legs, mapOf("PRINCIPAL" to kes("10.00"), "FEE" to kes(charged)))

        assertEquals(listOf(cash, liability), allocated("0").map { it.accountId })
        assertEquals(legs.size, allocated("0.01").size)
        assertFailsWith<InvalidOperationException> { allocated("-0.01") }
        assertEquals(
            emptyList(),
            allocate(legs, mapOf("PRINCIPAL" to kes("0"), "FEE" to kes("0.00"))),
            "a posting of nothing has no legs, which the engine refuses",
        )
    }

    @Test
    fun `a residual with nothing left to absorb is refused, not approved and left unpostable`() {
        // 40 + 60 leaves the residual zero, and a zero leg is refused at posting time. A version
        // that can be approved and can never post is worse than one that is refused now.
        val starved =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash),
                        leg(2, PostingSide.CREDIT, fee, percentage = "40"),
                        leg(3, PostingSide.CREDIT, liability, percentage = "60"),
                        leg(4, PostingSide.CREDIT, cash, residual = true),
                    ),
                )
            }
        assertEquals(PostingRulePolicy.SPLIT_WITHOUT_RESIDUAL, starved.code)

        // A single full-share leg with no residual beside it is still fine.
        PostingRulePolicy.requireWellFormed(
            listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability)),
        )
    }

    /**
     * ADR 0050 decision 4: a fact that declares a rate converts every leg it funds. 100.00 USD at
     * 129.5 is 12950.00 KES. 33.333% of it is 33.33 USD, whose own conversion 4316.235 rounds to
     * 4316.24 KES; the residual leg takes the other 66.67 USD and 12950.00 - 4316.24 = 8633.76 KES,
     * though 66.67 x 129.5 alone would be 8633.765, rounded 8633.76 - and the debit side, taking
     * the whole fact, converts to the same 12950.00, so the journal balances by construction.
     */
    @Test
    fun `a rate converts each share and the residual takes the side's functional remainder`() {
        val legs =
            PostingRulePolicy.allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, percentage = "33.333"),
                    leg(3, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf("PRINCIPAL" to usd("100.00", rate = "129.5")),
                "KES",
            )

        assertEquals(
            listOf("100.00", "33.33", "66.67"),
            legs.map { it.amount.amount.toPlainString() },
        )
        assertEquals(listOf("USD", "USD", "USD"), legs.map { it.amount.currency })
        assertEquals(
            listOf("12950.00", "4316.24", "8633.76"),
            legs.map { it.functionalAmount!!.toPlainString() },
        )
        assertTrue(legs.all { it.functionalPerUnitRate!!.compareTo(BigDecimal("129.5")) == 0 })
    }

    @Test
    fun `the residual can differ from its own conversion, and still balances its side`() {
        // 0.15 USD at 1.5 = 0.225 -> 0.22 KES. A 66.667% share is 0.10 USD -> 0.15 KES, so the
        // residual 0.05 USD takes 0.07 KES, where 0.05 x 1.5 alone would round to 0.08.
        val legs =
            PostingRulePolicy.allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, percentage = "66.667"),
                    leg(3, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf("PRINCIPAL" to usd("0.15", rate = "1.5")),
                "KES",
            )

        assertEquals(
            listOf("0.22", "0.15", "0.07"),
            legs.map { it.functionalAmount!!.toPlainString() },
        )
        assertEquals(
            legs[0].functionalAmount,
            legs[1].functionalAmount!! + legs[2].functionalAmount!!,
            "both sides of the fact convert to the same functional total",
        )
    }

    @Test
    fun `a stronger currency converts below one and the residual absorbs the rounding`() {
        // 1000 JPY into a USD tenant at 0.0067 USD per JPY: 6.70 USD. 50% is 500 JPY -> 3.35 USD;
        // the residual 500 JPY takes 6.70 - 3.35 = 3.35 USD.
        val legs =
            PostingRulePolicy.allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, percentage = "50"),
                    leg(3, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf(
                    "PRINCIPAL" to
                        FactAmount(
                            MonetaryAmount(BigDecimal("1000"), "JPY"),
                            functionalPerUnitRate = BigDecimal("0.0067"),
                        ),
                ),
                "USD",
            )

        assertEquals(
            listOf("6.70", "3.35", "3.35"),
            legs.map { it.functionalAmount!!.toPlainString() },
        )
    }

    @Test
    fun `a fact without a rate leaves its legs without a conversion`() {
        val legs =
            allocate(
                listOf(leg(1, PostingSide.DEBIT, cash), leg(2, PostingSide.CREDIT, liability)),
                mapOf("PRINCIPAL" to kes("1000.00")),
            )

        assertTrue(legs.all { it.functionalAmount == null && it.functionalPerUnitRate == null })
    }

    @Test
    fun `a share is rounded once, at the minor unit, not twice`() {
        // 0.01 KES at 50.001% is exactly 0.0050001. Rounding to storage scale first gives
        // 0.005000, which then ties and rounds half-even to 0.00; rounding once gives 0.01.
        // The double-rounded value is a zero leg the engine refuses, or a cent silently moved.
        val legs =
            allocate(
                listOf(
                    leg(1, PostingSide.DEBIT, cash),
                    leg(2, PostingSide.CREDIT, fee, percentage = "50.001"),
                    leg(3, PostingSide.CREDIT, liability, residual = true),
                ),
                mapOf("PRINCIPAL" to kes("0.01")),
            )

        assertEquals("0.01", legs[1].amount.amount.toPlainString())
        assertEquals(
            legs[0].amount.amount,
            legs[1].amount.amount + legs[2].amount.amount,
            "the split still reproduces the fact exactly",
        )
    }

    private fun allocate(
        legs: List<PostingRuleLeg>,
        facts: Map<String, FactAmount>,
    ) = PostingRulePolicy.allocate(legs, facts, "KES")

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        source: String = "PRINCIPAL",
        percentage: String = "100",
        residual: Boolean = false,
    ) = PostingRuleLeg(
        legNumber = number,
        side = side,
        account = LegAccount.Fixed(account),
        amountSource = source,
        amountPercentage = BigDecimal(percentage),
        isResidual = residual,
        narrative = null,
    )

    private fun rule(
        code: String,
        productClass: String? = null,
        currencyCode: String? = null,
        eventCode: String = "E",
    ) = PostingRule(
        id = uuidV7(),
        organisationId = uuidV7(),
        code = code,
        name = code,
        description = null,
        selector = PostingRuleSelector(eventCode, productClass, currencyCode),
    )

    private fun kes(
        amount: String,
        positionReference: String? = null,
        branchId: UUID? = null,
    ) = FactAmount(
        MonetaryAmount(BigDecimal(amount), "KES"),
        positionReference,
        branchId = branchId,
    )

    private fun usd(
        amount: String,
        rate: String,
    ) = FactAmount(
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
    )

    private fun selected(
        candidates: List<PostingRule>,
        productClass: String?,
        currencyCode: String,
    ) = (
        PostingRulePolicy.select(
            candidates,
            "E",
            productClass,
            currencyCode,
        ) as RuleSelection.Selected
    ).rule
}

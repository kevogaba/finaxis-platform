package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Exchange rules (ADR 0057, #447): the derived rounding leg and the submission checks. */
class ExchangeRulePolicyTests {
    private val cash = uuidV7()
    private val liability = uuidV7()
    private val fee = uuidV7()

    @Test
    fun `a leg is either a whole fact-and-side leg or a rounding leg with neither`() {
        fun leg(
            side: PostingSide?,
            source: String?,
            rounding: Boolean,
        ) = PostingRuleLeg(
            legNumber = 1,
            side = side,
            accountResolution = AccountResolution.FIXED_ACCOUNT,
            accountId = cash,
            amountSource = source,
            amountPercentage = BigDecimal("100"),
            isResidual = false,
            narrative = null,
            isRounding = rounding,
        )

        leg(PostingSide.DEBIT, "GIVEN", rounding = false)
        leg(null, null, rounding = true)
        assertFailsWith<IllegalArgumentException> { leg(null, "GIVEN", rounding = false) }
        assertFailsWith<IllegalArgumentException> {
            leg(PostingSide.DEBIT, null, rounding = false)
        }
        assertFailsWith<IllegalArgumentException> { leg(null, null, rounding = false) }
        assertFailsWith<IllegalArgumentException> {
            leg(PostingSide.DEBIT, "GIVEN", rounding = true)
        }
        assertFailsWith<IllegalArgumentException> { leg(null, "GIVEN", rounding = true) }
    }

    @Test
    fun `an exchange whose sides agree derives no rounding line`() {
        // USD 100.00 at 129.5 is KES 12950.00, which is exactly what the other fact declares.
        val legs =
            PostingRulePolicy.allocate(
                exchange(),
                exchangeFacts("100.00", "129.5", "12950.00"),
                "KES",
            )

        assertEquals(2, legs.size, "a zero difference produces no line at all")
        assertEquals(
            listOf(PostingSide.DEBIT, PostingSide.CREDIT),
            legs.map { it.side },
        )
    }

    @Test
    fun `a gap of a minor unit is carried by the rounding leg on the side that restores balance`() {
        // USD 100.01 at 129.53 is 12954.2953, KES 12954.30. EUR 100.00 at 129.542948 is
        // 12954.2948, KES 12954.29: the debits exceed the credits by 0.01.
        val legs =
            PostingRulePolicy.allocate(
                exchange(fact = "EUR_RECEIVED"),
                mapOf(
                    "GIVEN" to usd("100.01", "129.53"),
                    "EUR_RECEIVED" to
                        FactAmount(
                            MonetaryAmount(BigDecimal("100.00"), "EUR"),
                            functionalPerUnitRate = BigDecimal("129.542948"),
                        ),
                ),
                "KES",
            )

        assertEquals(3, legs.size)
        val rounding = legs.last()
        assertEquals(rounds, rounding.accountId)
        assertEquals(PostingSide.CREDIT, rounding.side)
        assertEquals("0.01", rounding.amount.amount.toPlainString())
        assertEquals("KES", rounding.amount.currency)
        assertEquals(
            0,
            legs
                .filter { it.side == PostingSide.DEBIT }
                .sumOf { it.functionalAmount!! }
                .compareTo(
                    legs.filter { it.side == PostingSide.CREDIT }.sumOf {
                        it.functionalAmount
                            ?: it.amount.amount
                    },
                ),
        )
    }

    @Test
    fun `a gap the other way is a debit, and a rate below one converts the same way`() {
        // 1000 JPY at 0.0067 USD is 6.70; the other fact declares USD 6.69 (a functional leg).
        val legs =
            PostingRulePolicy.allocate(
                exchange(given = "GIVEN", fact = "RECEIVED"),
                mapOf(
                    "GIVEN" to
                        FactAmount(
                            MonetaryAmount(BigDecimal("1000"), "JPY"),
                            functionalPerUnitRate = BigDecimal("0.0067"),
                        ),
                    "RECEIVED" to FactAmount(MonetaryAmount(BigDecimal("6.71"), "USD")),
                ),
                "USD",
            )

        val rounding = legs.last()
        assertEquals(PostingSide.DEBIT, rounding.side)
        assertEquals("0.01", rounding.amount.amount.toPlainString())
    }

    @Test
    fun `a foreign leg with no declared rate leaves the rounding leg underived`() {
        val legs =
            PostingRulePolicy.allocate(
                exchange(),
                mapOf(
                    "GIVEN" to FactAmount(MonetaryAmount(BigDecimal("100.00"), "USD")),
                    "RECEIVED" to kes("12950.00"),
                ),
                "KES",
            )

        assertEquals(2, legs.size, "the missing rate is refused where the legs settle")
    }

    @Test
    fun `a rounding leg is no fact, no side and no share in the shape rules`() {
        PostingRulePolicy.requireWellFormed(exchange())
        // Alone with one side, it does not make a two-sided version.
        val oneSided =
            assertFailsWith<InvalidOperationException> {
                PostingRulePolicy.requireWellFormed(
                    listOf(leg(1, PostingSide.DEBIT, cash, source = "GIVEN"), roundingLeg(2)),
                )
            }
        assertEquals(PostingRulePolicy.LEGS_ONE_SIDED, oneSided.code)
    }

    @Test
    fun `the legs of one fact on two account currencies are refused, an exchange is not`() {
        val usdAccount = uuidV7()
        val currencies =
            mapOf(cash to "USD", liability to "KES", fee to "KES", usdAccount to "USD")
                .mapValues { (id, currency) -> chartAccount(id, currency) }
        // One fact on accounts of one currency each, two facts in two currencies: an exchange.
        ExchangeRulePolicy.requireExchangeShape(
            listOf(
                leg(1, PostingSide.DEBIT, cash, source = "GIVEN"),
                leg(2, PostingSide.CREDIT, liability, source = "RECEIVED"),
            ),
            currencies::get,
        )
        val conflict =
            assertFailsWith<InvalidOperationException> {
                ExchangeRulePolicy.requireExchangeShape(
                    listOf(
                        leg(1, PostingSide.DEBIT, cash, source = "GIVEN", percentage = "50"),
                        leg(2, PostingSide.DEBIT, fee, source = "GIVEN", residual = true),
                        leg(3, PostingSide.CREDIT, liability, source = "RECEIVED"),
                    ),
                    currencies::get,
                )
            }
        assertEquals(ExchangeRulePolicy.FACT_CURRENCY_CONFLICT, conflict.code)
    }

    private val rounds = uuidV7()

    private fun chartAccount(
        id: UUID,
        currency: String,
        designation: GlAccountDesignation? = null,
    ) = GlAccount(
        id = id,
        organisationId = uuidV7(),
        code = AccountCode("1010"),
        name = "Account",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        status = GlAccountStatus.ACTIVE,
        currencyCode = currency,
        designation = designation,
    )

    @Test
    fun `a rounding leg on any account but the FX-rounding one is refused`() {
        val wrong = mapOf(rounds to chartAccount(rounds, "KES"))
        val refused =
            assertFailsWith<InvalidOperationException> {
                ExchangeRulePolicy.requireExchangeShape(listOf(roundingLeg(1)), wrong::get)
            }
        assertEquals(ExchangeRulePolicy.ROUNDING_ACCOUNT_INVALID, refused.code)

        val right = mapOf(rounds to chartAccount(rounds, "KES", GlAccountDesignation.FX_ROUNDING))
        ExchangeRulePolicy.requireExchangeShape(listOf(roundingLeg(1)), right::get)
    }

    /** GIVEN (USD) debited, [fact] credited, and the rounding leg. */
    private fun exchange(
        given: String = "GIVEN",
        fact: String = "RECEIVED",
    ) = listOf(
        leg(1, PostingSide.DEBIT, cash, source = given),
        leg(2, PostingSide.CREDIT, liability, source = fact),
        roundingLeg(3),
    )

    private fun exchangeFacts(
        given: String,
        rate: String,
        received: String,
    ) = mapOf("GIVEN" to usd(given, rate), "RECEIVED" to kes(received))

    private fun roundingLeg(number: Int) =
        PostingRuleLeg(
            legNumber = number,
            side = null,
            accountResolution = AccountResolution.FIXED_ACCOUNT,
            accountId = rounds,
            amountSource = null,
            amountPercentage = BigDecimal(100),
            isResidual = false,
            narrative = null,
            isRounding = true,
        )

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
        accountResolution = AccountResolution.FIXED_ACCOUNT,
        accountId = account,
        amountSource = source,
        amountPercentage = BigDecimal(percentage),
        isResidual = residual,
        narrative = null,
    )

    private fun kes(amount: String) = FactAmount(MonetaryAmount(BigDecimal(amount), "KES"))

    private fun usd(
        amount: String,
        rate: String,
    ) = FactAmount(
        MonetaryAmount(BigDecimal(amount), "USD"),
        functionalPerUnitRate = BigDecimal(rate),
    )
}

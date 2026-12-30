package com.finaxis.platform.lending.domain

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lending.SecurityKind
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the terms of a loan product have to be, and what they post (ADR 0069 N1, N8, N9). */
class LoanTermsRulesTests {
    @Test
    fun `complete terms have no problem`() {
        assertNull(problem(TERMS))
        assertNull(
            problem(
                TERMS.copy(
                    interest = TERMS.interest.copy(annualRate = BigDecimal.ZERO),
                    security =
                        listOf(
                            SecurityRequirement(SecurityKind.DEPOSITS, BigDecimal(40)),
                            SecurityRequirement(SecurityKind.GUARANTORS, BigDecimal(60)),
                        ),
                    appraisal =
                        TERMS.appraisal.copy(
                            rules = AppraisalRuleType.entries.map { AppraisalRule(it, TWO) },
                            route = ProductStage.entries,
                            newMemberMonths = 6,
                        ),
                    charges = listOf(FEE, PREMIUM),
                    penalty = PENALTY,
                ),
            ),
        )
    }

    @Test
    fun `amounts are of the currency and in order`() {
        assertField("amount_min", TERMS.copy(amountMin = BigDecimal.ZERO))
        assertField("amount_min", TERMS.copy(amountMin = BigDecimal("10.001")))
        assertField("amount_max", TERMS.copy(amountMax = BigDecimal("99")))
        assertField("repayment.rounding_step", repaid { copy(roundingStep = BigDecimal(101)) })
        assertField("repayment.rounding_step", repaid { copy(roundingStep = BigDecimal("0.001")) })
    }

    @Test
    fun `flat interest is as scheduled, and a rate is a percent`() {
        val interest = TERMS.interest
        listOf("-1", "200.1", "1.0000001").forEach {
            assertField(
                "interest.annual_rate",
                TERMS.copy(interest = interest.copy(annualRate = BigDecimal(it))),
            )
        }
        val flat = interest.copy(method = InterestMethod.FLAT)
        assertField("interest.late_interest", TERMS.copy(interest = flat))
        assertNull(problem(TERMS.copy(interest = flat.copy(late = LateInterest.AS_SCHEDULED))))
    }

    @Test
    fun `the instalments, their grace and their dates fit together`() {
        assertField("repayment.instalments_min", repaid { copy(instalmentsMin = 0) })
        assertField("repayment.instalments_min", repaid { copy(instalmentsMin = 13) })
        assertField("repayment.instalments_max", repaid { copy(instalmentsMax = 521) })
        assertField("repayment.principal_grace", repaid { copy(principalGrace = 3) })
        assertField("repayment.interest_grace", repaid { copy(interestGrace = 1) })
        assertNull(problem(repaid { copy(principalGrace = 2, interestGrace = 2) }))
        assertField("repayment.due_day", repaid { copy(dueDay = 32) })
        assertField(
            "repayment.due_day",
            repaid { copy(frequency = RepaymentFrequency.WEEKLY, dueDay = 5) },
        )
        assertField("repayment.first_instalment_days", repaid { copy(firstInstalmentDays = 93) })
        assertField(
            "repayment.allocation_order",
            repaid { copy(allocationOrder = LoanComponent.entries.drop(1)) },
        )
        assertField(
            "repayment.allocation_order",
            repaid { copy(allocationOrder = List(4) { LoanComponent.FEE }) },
        )
        assertField(
            "repayment.principal_grace",
            repaid { copy(principalGrace = 1) }.copy(
                interest = TERMS.interest.copy(method = InterestMethod.BULLET),
            ),
        )
    }

    @Test
    fun `each rule is stated once, with a limit it can have`() {
        fun rules(vararg rules: Pair<AppraisalRuleType, String>) =
            TERMS.copy(
                appraisal =
                    TERMS.appraisal.copy(
                        rules = rules.map { AppraisalRule(it.first, BigDecimal(it.second)) },
                    ),
            )
        val tenure = AppraisalRuleType.TENURE
        assertField("appraisal.rules", rules(tenure to "1", tenure to "2"))
        listOf(
            tenure to "1.5",
            tenure to "0",
            tenure to "121",
            AppraisalRuleType.NET_PAY to "100.5",
            AppraisalRuleType.SHARES to "0.001",
            AppraisalRuleType.EXISTING_LOANS to "21",
        ).forEach { assertField("appraisal.rules[0]", rules(it)) }
        assertNull(problem(rules(AppraisalRuleType.SHARES to "1000000")))
        assertField(
            "appraisal.new_member_months",
            TERMS.copy(appraisal = TERMS.appraisal.copy(newMemberMonths = 0)),
        )
    }

    @Test
    fun `guarantors and property are confirmed, and nothing else is`() {
        val both = listOf(ProductStage.APPRAISAL, ProductStage.SECURITY_CONFIRMATION)

        fun secured(
            route: List<ProductStage>,
            vararg kinds: SecurityKind,
        ) = TERMS.copy(
            appraisal = TERMS.appraisal.copy(route = route),
            security = kinds.map { SecurityRequirement(it, BigDecimal.TEN) },
        )
        val route = "appraisal.route"
        assertField(route, secured(listOf(ProductStage.EMPLOYER_CONFIRMATION)))
        assertField(route, secured(both + both))
        assertField(route, secured(both))
        assertField(route, secured(both.take(1), SecurityKind.GUARANTORS))
        assertNull(problem(secured(both, SecurityKind.GUARANTORS)))
        assertNull(problem(secured(both.take(1), SecurityKind.DEPOSITS)))
        assertField(
            "security",
            secured(both.take(1), SecurityKind.DEPOSITS, SecurityKind.DEPOSITS),
        )
        val tooMuch = SecurityRequirement(SecurityKind.DEPOSITS, BigDecimal(101))
        assertField("security[0]", TERMS.copy(security = listOf(tooMuch)))
    }

    @Test
    fun `a charge and a penalty say what they are a part of`() {
        fun charged(vararg charges: LoanCharge) = TERMS.copy(charges = charges.toList())
        assertField("charges", charged(FEE, FEE))
        listOf(
            FEE.copy(code = "fee"),
            FEE.copy(name = " "),
            FEE.copy(value = BigDecimal(101)),
            FEE.copy(minimum = TWO, maximum = BigDecimal.ONE),
            FEE.copy(basis = ChargeBasis.FLAT, minimum = TWO),
            PREMIUM.copy(timing = ChargeTiming.AT_PAYOFF),
        ).forEach { assertField("charges[1]", charged(PREMIUM, it.copy(code = it.code + "X"))) }

        fun late(penalty: PenaltyRule) = TERMS.copy(penalty = penalty)
        assertField("penalty.value", late(PENALTY.copy(value = BigDecimal.ZERO)))
        assertField("penalty.base", late(PENALTY.copy(base = null)))
        assertField("penalty.base", late(PENALTY.copy(basis = ChargeBasis.FLAT)))
        assertField("penalty.grace_days", late(PENALTY.copy(graceDays = 366)))
        assertField("penalty.maximum", late(PENALTY.copy(maximum = BigDecimal.ZERO)))
    }

    @Test
    fun `an offer can be accepted, for a time`() {
        val offer = TERMS.offer
        assertField(
            "offer.acceptance_methods",
            TERMS.copy(offer = offer.copy(acceptanceMethods = emptyList())),
        )
        assertField("offer.days", TERMS.copy(offer = offer.copy(days = 0)))
        assertField("authority_approval_reference", TERMS.copy(authorityApprovalReference = " "))
    }

    @Test
    fun `terms need an account rule for what their loans will post, and no more`() {
        val always = setOf(LoanPostingEvent.LOAN_PAID_OUT, LoanPostingEvent.LOAN_REPAID)
        val free = TERMS.copy(interest = TERMS.interest.copy(annualRate = BigDecimal.ZERO))
        assertEquals(always, LoanPostingEvent.neededBy(free))
        assertEquals(
            always +
                setOf(
                    LoanPostingEvent.LOAN_INTEREST_ACCRUED,
                    LoanPostingEvent.LOAN_PENALTY,
                    LoanPostingEvent.LOAN_REFINANCED,
                    LoanPostingEvent.LOAN_REPAID_BY_LOAN,
                    LoanPostingEvent.LOAN_CHARGE_FROM_LOAN,
                    LoanPostingEvent.LOAN_CHARGE_DUE,
                    LoanPostingEvent.LOAN_INSURANCE_FROM_LOAN,
                    LoanPostingEvent.LOAN_INSURANCE_DUE,
                ),
            LoanPostingEvent.neededBy(
                TERMS.copy(
                    penalty = PENALTY,
                    topUpAllowed = true,
                    charges =
                        listOf(
                            FEE,
                            FEE.copy(timing = ChargeTiming.AT_PAYOFF),
                            PREMIUM,
                            PREMIUM.copy(timing = ChargeTiming.PERIODIC),
                        ),
                ),
            ),
        )
    }

    @Test
    fun `a term is measured in months, also when instalments are counted in days`() {
        assertTrue(RepaymentFrequency.MONTHLY.fitsWithin(60, 60))
        assertFalse(RepaymentFrequency.MONTHLY.fitsWithin(61, 60))
        assertTrue(RepaymentFrequency.QUARTERLY.fitsWithin(20, 60))
        assertFalse(RepaymentFrequency.QUARTERLY.fitsWithin(21, 60))
        assertTrue(RepaymentFrequency.WEEKLY.fitsWithin(52, 12))
        assertFalse(RepaymentFrequency.WEEKLY.fitsWithin(53, 12))
        assertTrue(RepaymentFrequency.FORTNIGHTLY.fitsWithin(26, 12))
        assertFalse(RepaymentFrequency.FORTNIGHTLY.fitsWithin(27, 12))
    }

    private fun repaid(change: RepaymentTerms.() -> RepaymentTerms) =
        TERMS.copy(repayment = TERMS.repayment.change())

    private fun problem(terms: LoanTerms) = LoanTermsRules.problemWith(terms, "KES")

    private fun assertField(
        field: String,
        terms: LoanTerms,
    ) = assertEquals(field, problem(terms)?.field)

    private companion object {
        val TWO = BigDecimal(2)
        val FEE =
            LoanCharge(
                code = "FEE",
                name = "Processing fee",
                basis = ChargeBasis.PERCENT,
                value = TWO,
                minimum = null,
                maximum = null,
                timing = ChargeTiming.DEDUCTED,
                role = ChargeRole.FEES,
            )
        val PREMIUM =
            FEE.copy(
                code = "PREMIUM",
                basis = ChargeBasis.FLAT,
                timing = ChargeTiming.CAPITALISED,
                role = ChargeRole.INSURANCE_PAYABLE,
            )
        val PENALTY =
            PenaltyRule(
                basis = ChargeBasis.PERCENT,
                value = TWO,
                base = PenaltyBase.INSTALMENT,
                graceDays = 5,
                monthly = true,
                maximum = BigDecimal(500),
            )
        val TERMS =
            LoanTerms(
                effectiveFrom = LocalDate.of(2027, 1, 1),
                amountMin = BigDecimal(100),
                amountMax = BigDecimal(1000),
                interest =
                    InterestTerms(
                        method = InterestMethod.REDUCING_ANNUITY,
                        annualRate = BigDecimal(12),
                        late = LateInterest.ACTUAL_BALANCE,
                        dayCount = DayCount.ACTUAL_365,
                    ),
                repayment =
                    RepaymentTerms(
                        frequency = RepaymentFrequency.MONTHLY,
                        instalmentsMin = 3,
                        instalmentsMax = 12,
                        principalGrace = 0,
                        interestGrace = 0,
                        dueDay = 31,
                        firstInstalmentDays = 14,
                        roundingStep = BigDecimal.ONE,
                        allocationOrder = LoanComponent.entries,
                        prepaymentMode = PrepaymentMode.REDUCE_TERM,
                    ),
                appraisal =
                    AppraisalTerms(
                        rules = emptyList(),
                        route = listOf(ProductStage.APPRAISAL),
                        newMemberMonths = null,
                    ),
                security = emptyList(),
                charges = emptyList(),
                penalty = null,
                offer = OfferTerms(listOf(AcceptanceMethod.SIGNED_AGREEMENT), 30),
                topUpAllowed = false,
                tranchesAllowed = false,
                authorityApprovalReference = null,
                mappingSetId = uuidV7(),
                approvalPolicyId = uuidV7(),
            )
    }
}

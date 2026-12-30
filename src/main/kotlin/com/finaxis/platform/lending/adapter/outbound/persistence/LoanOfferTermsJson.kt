package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.DayCount
import com.finaxis.platform.lending.domain.InterestMethod
import com.finaxis.platform.lending.domain.InterestTerms
import com.finaxis.platform.lending.domain.LateInterest
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanComponent
import com.finaxis.platform.lending.domain.OfferedTerms
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import com.finaxis.platform.lending.domain.PrepaymentMode
import com.finaxis.platform.lending.domain.RepaymentFrequency
import com.finaxis.platform.lending.domain.SecurityKind
import com.finaxis.platform.lending.domain.SecurityRequirement
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** The terms inside an offer, as [LoanOfferJson] stores them. */
internal object LoanOfferTermsJson {
    /** The tree of [terms]. */
    fun encode(terms: OfferedTerms): ObjectNode {
        val node =
            lendingJson
                .createObjectNode()
                .put("interest_method", terms.interest.method.name)
                .putNumber("annual_rate", terms.interest.annualRate)
                .put("late_interest", terms.interest.late.name)
                .put("day_count", terms.interest.dayCount.name)
                .put("frequency", terms.frequency.name)
                .put("prepayment_mode", terms.prepaymentMode.name)
        val order = node.putArray("allocation_order")
        terms.allocationOrder.forEach { order.add(it.name) }
        val security = node.putArray("security")
        terms.security.forEach {
            security
                .addObject()
                .put("kind", it.kind.name)
                .putNumber("cover_percent", it.coverPercent)
        }
        terms.penalty?.let { node.set("penalty", penalty(it)) }
        val payoff = node.putArray("payoff_charges")
        terms.payoffCharges.forEach {
            payoff
                .addObject()
                .put("code", it.code)
                .put("name", it.name)
                .put("basis", it.basis.name)
                .putNumber("value", it.value)
                .putIfStated("minimum", it.minimum)
                .putIfStated("maximum", it.maximum)
                .put("role", it.role.name)
        }
        return node
    }

    /** The terms in the stored [node]. */
    fun decode(node: JsonNode) =
        OfferedTerms(
            interest =
                InterestTerms(
                    method = InterestMethod.valueOf(node.text("interest_method")),
                    annualRate = node.number("annual_rate"),
                    late = LateInterest.valueOf(node.text("late_interest")),
                    dayCount = DayCount.valueOf(node.text("day_count")),
                ),
            frequency = RepaymentFrequency.valueOf(node.text("frequency")),
            allocationOrder =
                node.items("allocation_order").map { LoanComponent.valueOf(it.stringValue()) },
            prepaymentMode = PrepaymentMode.valueOf(node.text("prepayment_mode")),
            security =
                node.items("security").map {
                    SecurityRequirement(
                        SecurityKind.valueOf(it.text("kind")),
                        it.number("cover_percent"),
                    )
                },
            penalty = node.get("penalty")?.let(::penaltyOf),
            payoffCharges =
                node.items("payoff_charges").map {
                    LoanCharge(
                        code = it.text("code"),
                        name = it.text("name"),
                        basis = ChargeBasis.valueOf(it.text("basis")),
                        value = it.number("value"),
                        minimum = it.numberOrNull("minimum"),
                        maximum = it.numberOrNull("maximum"),
                        timing = ChargeTiming.AT_PAYOFF,
                        role = ChargeRole.valueOf(it.text("role")),
                    )
                },
        )

    private fun penalty(penalty: PenaltyRule): ObjectNode {
        val node =
            lendingJson
                .createObjectNode()
                .put("basis", penalty.basis.name)
                .putNumber("value", penalty.value)
                .put("grace_days", penalty.graceDays)
                .put("monthly", penalty.monthly)
                .putIfStated("maximum", penalty.maximum)
        penalty.base?.let { node.put("base", it.name) }
        return node
    }

    private fun penaltyOf(node: JsonNode) =
        PenaltyRule(
            basis = ChargeBasis.valueOf(node.text("basis")),
            value = node.number("value"),
            base = node.textOrNull("base")?.let(PenaltyBase::valueOf),
            graceDays = node.count("grace_days"),
            monthly = node.flag("monthly"),
            maximum = node.numberOrNull("maximum"),
        )
}

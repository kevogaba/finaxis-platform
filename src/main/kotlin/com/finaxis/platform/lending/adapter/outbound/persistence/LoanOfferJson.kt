package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.application.applications.LoanOfferCodec
import com.finaxis.platform.lending.application.applications.MadeOffer
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.OfferedAmounts
import com.finaxis.platform.lending.domain.OfferedCharge
import com.finaxis.platform.lending.domain.OfferedInstalment
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat

/** [LoanOfferCodec] over [LoanOfferJson]. */
@Component
class JsonLoanOfferCodec : LoanOfferCodec {
    override fun seal(
        offer: LoanOffer,
        expiresOn: LocalDate,
    ): MadeOffer {
        val content = LoanOfferJson.encode(offer)
        return MadeOffer(content, LoanOfferJson.digestOf(content), expiresOn)
    }
}

/**
 * An offer as it is stored. The database keeps the tree and not the text, so the digest is of the
 * canonical text: no blanks, the names of each object in alphabetical order, every amount as text.
 * Anybody can make that text again from what is stored.
 */
internal object LoanOfferJson {
    /** The canonical text of [offer]. */
    fun encode(offer: LoanOffer): String {
        val node =
            lendingJson
                .createObjectNode()
                .put("offered_on", offer.offeredOn.toString())
                .put("currency_code", offer.currencyCode)
        node.set("amounts", amounts(offer.amounts))
        node.set("terms", LoanOfferTermsJson.encode(offer.terms))
        val charges = node.putArray("charges")
        offer.charges.forEach {
            charges
                .addObject()
                .put("code", it.code)
                .put("name", it.name)
                .put("timing", it.timing.name)
                .put("role", it.role.name)
                .putNumber("amount", it.amount)
        }
        val schedule = node.putArray("schedule")
        offer.schedule.forEach {
            schedule
                .addObject()
                .put("number", it.number)
                .put("due_on", it.dueOn.toString())
                .putNumber("principal", it.principal)
                .putNumber("interest", it.interest)
                .putNumber("charges", it.charges)
                .putNumber("principal_after", it.principalAfter)
        }
        return canonical(node)
    }

    /** The offer in the stored [content], which has to be the one that [digest] is of. */
    fun open(
        content: String,
        digest: String,
    ): LoanOffer {
        val node = lendingJson.readTree(content)
        check(digestOf(canonical(node)) == digest) { "A stored offer is not as it was made." }
        return LoanOffer(
            offeredOn = node.date("offered_on"),
            currencyCode = node.text("currency_code"),
            amounts = amountsOf(checkNotNull(node.get("amounts"))),
            terms = LoanOfferTermsJson.decode(checkNotNull(node.get("terms"))),
            charges =
                node.items("charges").map {
                    OfferedCharge(
                        code = it.text("code"),
                        name = it.text("name"),
                        timing = ChargeTiming.valueOf(it.text("timing")),
                        role = ChargeRole.valueOf(it.text("role")),
                        amount = it.number("amount"),
                    )
                },
            schedule =
                node.items("schedule").map {
                    OfferedInstalment(
                        number = it.count("number"),
                        dueOn = it.date("due_on"),
                        principal = it.number("principal"),
                        interest = it.number("interest"),
                        charges = it.number("charges"),
                        principalAfter = it.number("principal_after"),
                    )
                },
        )
    }

    /** The SHA-256 digest of [content], in hexadecimal digits. */
    fun digestOf(content: String): String =
        HexFormat
            .of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(content.toByteArray()))

    private fun canonical(node: JsonNode): String = lendingJson.writeValueAsString(sorted(node))

    private fun sorted(node: JsonNode): JsonNode =
        when {
            node.isObject -> {
                lendingJson.createObjectNode().also { copy ->
                    node.propertyNames().sorted().forEach { copy.set(it, sorted(node.get(it))) }
                }
            }

            node.isArray -> {
                lendingJson.createArrayNode().also { copy ->
                    node.values().forEach { copy.add(sorted(it)) }
                }
            }

            else -> {
                node
            }
        }

    private fun amounts(amounts: OfferedAmounts): ObjectNode =
        lendingJson
            .createObjectNode()
            .putNumber("approved", amounts.approved)
            .putNumber("deducted", amounts.deducted)
            .putNumber("capitalised", amounts.capitalised)
            .putNumber("net_payout", amounts.netPayout)
            .putNumber("principal", amounts.principal)
            .putNumber("total_interest", amounts.totalInterest)
            .putNumber("total_payable", amounts.totalPayable)
            .putNumber("effective_rate_percent", amounts.effectiveRatePercent)

    private fun amountsOf(node: JsonNode) =
        OfferedAmounts(
            approved = node.number("approved"),
            deducted = node.number("deducted"),
            capitalised = node.number("capitalised"),
            netPayout = node.number("net_payout"),
            principal = node.number("principal"),
            totalInterest = node.number("total_interest"),
            totalPayable = node.number("total_payable"),
            effectiveRatePercent = node.number("effective_rate_percent"),
        )
}

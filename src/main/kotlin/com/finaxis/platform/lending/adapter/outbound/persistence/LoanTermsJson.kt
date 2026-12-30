package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.lending.domain.AppraisalRule
import com.finaxis.platform.lending.domain.AppraisalRuleType
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import com.finaxis.platform.lending.domain.SecurityKind
import com.finaxis.platform.lending.domain.SecurityRequirement
import org.jooq.JSONB
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

private val mapper: JsonMapper = JsonMapper.builder().build()

/**
 * The three terms a version keeps as `JSONB`: its rules, its security and its penalty. Every
 * number with a fraction is text, so none passes through a floating-point number. It writes and
 * reads the tree itself, with its own mapper, so neither the API's JSON settings nor reflection
 * decide what a stored row means.
 */
internal object LoanTermsJson {
    private const val TYPE = "type"
    private const val LIMIT = "limit"
    private const val KIND = "kind"
    private const val COVER = "cover_percent"
    private const val BASIS = "basis"
    private const val VALUE = "value"
    private const val BASE = "base"
    private const val GRACE_DAYS = "grace_days"
    private const val MONTHLY = "monthly"
    private const val MAXIMUM = "maximum"

    /** The rules, each with its limit. */
    fun encodeRules(rules: List<AppraisalRule>): JSONB {
        val array = mapper.createArrayNode()
        rules.forEach {
            array.addObject().put(TYPE, it.type.name).put(LIMIT, it.limit.toPlainString())
        }
        return json(array)
    }

    /** The stored rules. */
    fun decodeRules(stored: JSONB): List<AppraisalRule> =
        tree(stored).values().map {
            AppraisalRule(AppraisalRuleType.valueOf(it.text(TYPE)), it.number(LIMIT))
        }

    /** The kinds of security, each with its cover. */
    fun encodeSecurity(security: List<SecurityRequirement>): JSONB {
        val array = mapper.createArrayNode()
        security.forEach {
            array.addObject().put(KIND, it.kind.name).put(COVER, it.coverPercent.toPlainString())
        }
        return json(array)
    }

    /** The stored kinds of security. */
    fun decodeSecurity(stored: JSONB): List<SecurityRequirement> =
        tree(stored).values().map {
            SecurityRequirement(SecurityKind.valueOf(it.text(KIND)), it.number(COVER))
        }

    /** The penalty; what it does not state is left out. */
    fun encodePenalty(penalty: PenaltyRule): JSONB {
        val node =
            mapper
                .createObjectNode()
                .put(BASIS, penalty.basis.name)
                .put(VALUE, penalty.value.toPlainString())
                .put(GRACE_DAYS, penalty.graceDays)
                .put(MONTHLY, penalty.monthly)
        penalty.base?.let { node.put(BASE, it.name) }
        penalty.maximum?.let { node.put(MAXIMUM, it.toPlainString()) }
        return json(node)
    }

    /** The stored penalty. */
    fun decodePenalty(stored: JSONB): PenaltyRule {
        val node = tree(stored)
        return PenaltyRule(
            basis = ChargeBasis.valueOf(node.text(BASIS)),
            value = node.number(VALUE),
            base = node.get(BASE)?.stringValue()?.let(PenaltyBase::valueOf),
            graceDays = checkNotNull(node.get(GRACE_DAYS)).intValue(),
            monthly = checkNotNull(node.get(MONTHLY)).booleanValue(),
            maximum = node.get(MAXIMUM)?.stringValue()?.toBigDecimal(),
        )
    }
}

private fun json(node: JsonNode): JSONB = JSONB.valueOf(mapper.writeValueAsString(node))

private fun tree(stored: JSONB): JsonNode = mapper.readTree(stored.data())

private fun JsonNode.text(name: String): String =
    checkNotNull(get(name)?.stringValue()) { "A stored term has no '$name'." }

private fun JsonNode.number(name: String): BigDecimal = text(name).toBigDecimal()

package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.DEFAULT_LANGUAGE
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MARKET_CURRENCY
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.SUPPORTED_LANGUAGES
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType

/**
 * The cross-key rules of a version: the default language is one of the supported languages
 * (ADR 0060 W1), a MONEY value's currency is the market currency (#506 decision D), and
 * unexplained money is not escalated before it is late (ADR 0067 M8). A rule
 * reads only a key that was given exactly once and passed its own check, so a refused value never
 * produces a second, derived violation.
 */
internal object ParameterCrossKeyRules {
    private const val DEFAULT_OUTSIDE_SUPPORTED =
        "default_language must be one of supported_languages."

    private const val CURRENCY_NOT_MARKET =
        "The currency must be the version's market_currency."

    private const val MARKET_CURRENCY_NOT_GIVEN =
        "The currency must be the version's market_currency, which is not given."

    private const val ESCALATED_BEFORE_LATE =
        "reconciliation_escalate_days must not be below reconciliation_resolve_days."

    /**
     * The violations of the cross-key rules over the [accepted] parameters.
     * [submittedKeys] is every key given, valid or not, so that a missing market currency is told
     * apart from an invalid one.
     */
    fun violations(
        accepted: List<ValidatedParameter>,
        submittedKeys: Set<String>,
    ): List<ParameterViolation> {
        val single =
            accepted
                .groupBy { it.parameterKey }
                .filterValues { it.size == 1 }
                .mapValues { it.value.single() }
        return defaultLanguage(single) + escalation(single) +
            money(accepted, single, submittedKeys)
    }

    private fun defaultLanguage(single: Map<String, ValidatedParameter>): List<ParameterViolation> {
        val default = single[DEFAULT_LANGUAGE] ?: return emptyList()
        val supported = single[SUPPORTED_LANGUAGES] ?: return emptyList()
        val language = CanonicalJson.parseOrNull(default.canonicalValueJson)?.textOrNull()
        val languages = CanonicalJson.parseOrNull(supported.canonicalValueJson)?.textItems()
        return if (languages == null || language in languages) {
            emptyList()
        } else {
            listOf(
                ParameterViolation(
                    DEFAULT_LANGUAGE,
                    RegulatoryParameterErrors.INCONSISTENT,
                    DEFAULT_OUTSIDE_SUPPORTED,
                ),
            )
        }
    }

    private fun escalation(single: Map<String, ValidatedParameter>): List<ParameterViolation> {
        val resolve = single[RECONCILIATION_RESOLVE_DAYS] ?: return emptyList()
        val escalate = single[RECONCILIATION_ESCALATE_DAYS] ?: return emptyList()
        // Both passed their own check, so each is a whole number.
        return if (escalate.canonicalValueJson.toBigDecimal() <
            resolve.canonicalValueJson.toBigDecimal()
        ) {
            listOf(
                ParameterViolation(
                    RECONCILIATION_ESCALATE_DAYS,
                    RegulatoryParameterErrors.INCONSISTENT,
                    ESCALATED_BEFORE_LATE,
                ),
            )
        } else {
            emptyList()
        }
    }

    private fun money(
        accepted: List<ValidatedParameter>,
        single: Map<String, ValidatedParameter>,
        submittedKeys: Set<String>,
    ): List<ParameterViolation> {
        val marketCode =
            single[MARKET_CURRENCY]
                ?.canonicalValueJson
                ?.let(
                    CanonicalJson::parseOrNull,
                )?.textOrNull()
        return accepted
            .filter { it.valueType == RegulatoryParameterValueType.MONEY }
            .mapNotNull { money ->
                val currency =
                    CanonicalJson
                        .parseOrNull(money.canonicalValueJson)
                        ?.get("currency")
                        ?.textOrNull()
                when {
                    MARKET_CURRENCY !in submittedKeys -> {
                        moneyViolation(
                            money,
                            MARKET_CURRENCY_NOT_GIVEN,
                        )
                    }

                    marketCode == null -> {
                        null
                    }

                    currency != marketCode -> {
                        moneyViolation(money, CURRENCY_NOT_MARKET)
                    }

                    else -> {
                        null
                    }
                }
            }
    }

    private fun moneyViolation(
        money: ValidatedParameter,
        detail: String,
    ): ParameterViolation =
        ParameterViolation(money.parameterKey, RegulatoryParameterErrors.INCONSISTENT, detail)
}

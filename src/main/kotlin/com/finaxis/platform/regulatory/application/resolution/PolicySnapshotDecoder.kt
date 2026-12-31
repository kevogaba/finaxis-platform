package com.finaxis.platform.regulatory.application.resolution

import com.fasterxml.jackson.databind.JsonNode
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDefinition
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.BusinessDayConvention
import com.finaxis.platform.regulatory.application.policy.EntityDocument
import com.finaxis.platform.regulatory.application.policy.EntityIdentifier
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.IndividualDocument
import com.finaxis.platform.regulatory.application.policy.LoanApplicationField
import com.finaxis.platform.regulatory.application.policy.LoanSecurityRule
import com.finaxis.platform.regulatory.application.policy.MemberIdentityDocument
import com.finaxis.platform.regulatory.application.policy.RegulatoryMoney
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.MonthDay
import java.time.ZoneId
import java.util.Collections
import java.util.Currency
import java.util.EnumSet

/**
 * Decodes a version's parameters into the typed values a `PolicySnapshot` holds (ADR 0060 W3 step
 * 4, #510 decision C). Values are decoded eagerly, once per load, from the canonical JSON the
 * catalogue wrote, enum constants included (decision I): a stored name that is not a constant
 * refuses here, so no snapshot holding one is ever cached. A stored key the catalogue no longer
 * defines is skipped. A value whose stored type differs from the catalogue's, or whose JSON shape
 * is wrong, can only be a catalogue or decoder bug, so it refuses with the key alone named.
 */
internal class PolicySnapshotDecoder {
    /** The list keys whose members are constants of an enum, each decoded as a set. */
    private val enumSets: Map<String, (JsonNode) -> Any?> =
        mapOf(
            RegulatoryParameterCatalog.WEEKEND_DAYS to { enumSet<DayOfWeek>(it) },
            RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT to
                { enumSet<MemberIdentityDocument>(it) },
            RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS to
                { enumSet<IndividualDocument>(it) },
            RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS to
                { enumSet<EntityDocument>(it) },
            RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS to
                { enumSet<EntityIdentifier>(it) },
            RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS to
                { enumSet<LoanApplicationField>(it) },
        )

    /** The typed values of [parameters] by key; keys the catalogue does not define are skipped. */
    fun decode(parameters: List<ValidatedParameter>): Map<String, Any> {
        val values = LinkedHashMap<String, Any>()
        parameters.forEach { parameter ->
            val definition =
                RegulatoryParameterCatalog.definition(parameter.parameterKey)
                    ?: return@forEach
            values[parameter.parameterKey] = decodeOne(definition, parameter)
        }
        return values
    }

    private fun decodeOne(
        definition: RegulatoryParameterDefinition,
        parameter: ValidatedParameter,
    ): Any {
        if (parameter.valueType != definition.valueType) refuse(definition.key)
        val node =
            CanonicalJson.parseOrNull(parameter.canonicalValueJson)
                ?: refuse(definition.key)
        return try {
            decodeValue(definition, node) ?: refuse(definition.key)
        } catch (_: IllegalArgumentException) {
            refuse(definition.key)
        } catch (_: DateTimeException) {
            refuse(definition.key)
        }
    }

    private fun decodeValue(
        definition: RegulatoryParameterDefinition,
        node: JsonNode,
    ): Any? =
        when {
            definition.key in enumSets -> {
                enumSets.getValue(definition.key)(node)
            }

            definition.key == RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES -> {
                texts(node)?.let { Collections.unmodifiableSet(it.toSet()) }
            }

            definition.valueType == RegulatoryParameterValueType.LANGUAGE_LIST ||
                definition.list -> {
                texts(node)
            }

            definition.valueType == RegulatoryParameterValueType.ENUM -> {
                decodeEnum(definition, node)
            }

            definition.valueType in TEXT_TYPES -> {
                decodeText(definition.valueType, node)
            }

            else -> {
                decodeScalar(definition.valueType, node)
            }
        }

    /**
     * An enum constant, looked up by name. A name that is not a constant throws inside
     * [decodeOne]'s catch, so the refusal names the key and never the stored name.
     */
    private fun decodeEnum(
        definition: RegulatoryParameterDefinition,
        node: JsonNode,
    ): Any? {
        val text = node.takeIf { it.isTextual }?.asText() ?: return null
        return when (definition.key) {
            RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION -> {
                BusinessDayConvention.valueOf(text)
            }

            RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE -> {
                IdentityVerificationSource.valueOf(text)
            }

            RegulatoryParameterCatalog.LOAN_SECURITY_RULE -> {
                LoanSecurityRule.valueOf(text)
            }

            RegulatoryParameterCatalog.UNCLAIMED_DESTINATION -> {
                text.takeIf { it in definition.allowedValues }
            }

            else -> {
                null
            }
        }
    }

    /** A list of enum names as one unmodifiable set, in the enum's order; `[]` is empty. */
    private inline fun <reified E : Enum<E>> enumSet(node: JsonNode): Set<E>? {
        val names = texts(node) ?: return null
        val members = names.mapTo(EnumSet.noneOf(E::class.java)) { enumValueOf<E>(it) }
        return Collections.unmodifiableSet(members)
    }

    /** A text value, converted to the type its accessor returns where that type is a JDK one. */
    private fun decodeText(
        type: RegulatoryParameterValueType,
        node: JsonNode,
    ): Any? {
        val text = node.takeIf { it.isTextual }?.asText() ?: return null
        return when (type) {
            RegulatoryParameterValueType.CURRENCY -> Currency.getInstance(text)
            RegulatoryParameterValueType.TIMEZONE -> ZoneId.of(text)
            RegulatoryParameterValueType.MONTH_DAY -> monthDay(text)
            else -> text
        }
    }

    /** A number, a boolean or a money object; a text value of the decimal types is exact. */
    private fun decodeScalar(
        type: RegulatoryParameterValueType,
        node: JsonNode,
    ): Any? =
        when (type) {
            RegulatoryParameterValueType.PERCENT,
            RegulatoryParameterValueType.DECIMAL,
            -> node.takeIf { it.isTextual }?.let { BigDecimal(it.asText()) }

            RegulatoryParameterValueType.INTEGER -> node.takeIf { it.isIntegralNumber }?.longValue()

            RegulatoryParameterValueType.BOOLEAN -> node.takeIf { it.isBoolean }?.booleanValue()

            RegulatoryParameterValueType.MONEY -> money(node)

            else -> null
        }

    /** A list of text values, unmodifiable; a non-array or non-text item is a shape refusal. */
    private fun texts(node: JsonNode): List<String>? {
        if (!node.isArray) return null
        val items = node.map { item -> item.takeIf { it.isTextual }?.asText() ?: return null }
        return Collections.unmodifiableList(items)
    }

    /**
     * `dd-MM` as the month and day of the year, as the catalogue writes `financial_year_start`. A
     * value without exactly one `-` is refused by [require]; a day or month out of range by
     * [MonthDay.of]. Both are caught by [decodeOne], so the refusal names the key alone.
     */
    private fun monthDay(text: String): MonthDay {
        val parts = text.split('-')
        require(parts.size == 2) { "A month and day is dd-MM." }
        return MonthDay.of(parts[1].toInt(), parts[0].toInt())
    }

    /** `{"amount": "<decimal>", "currency": "<ISO 4217>"}`. */
    private fun money(node: JsonNode): RegulatoryMoney? {
        val amount = node.get("amount")?.takeIf { it.isTextual }?.asText() ?: return null
        val currency = node.get("currency")?.takeIf { it.isTextual }?.asText() ?: return null
        return RegulatoryMoney(BigDecimal(amount), Currency.getInstance(currency))
    }

    private fun refuse(key: String): Nothing =
        throw RegulatoryPolicyErrors.parameterUndecodable(key)

    private companion object {
        /** The types whose canonical value is JSON text. */
        val TEXT_TYPES =
            setOf(
                RegulatoryParameterValueType.LANGUAGE,
                RegulatoryParameterValueType.ENUM,
                RegulatoryParameterValueType.CURRENCY,
                RegulatoryParameterValueType.TIMEZONE,
                RegulatoryParameterValueType.MONTH_DAY,
            )
    }
}

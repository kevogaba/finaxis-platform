package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode

/**
 * The ENUM rule (#506 decision I): one member of a closed set the catalogue names, or,
 * for a list key, distinct members within its item bounds. A list is returned in the declaration
 * order of the allowed values, so the same members always store the same text.
 */
internal object EnumValueRules {
    /** The canonical text of an ENUM value, or null when it is refused. */
    fun canonical(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        if (definition.list) {
            list(definition, value)
        } else {
            value.textOrNull()?.takeIf { it in definition.allowedValues }?.let { quotedText(it) }
        }

    /** The refusal text of an ENUM key. */
    fun describe(definition: RegulatoryParameterDefinition): String {
        val members = definition.allowedValues.joinToString()
        return if (definition.list) {
            "an array of ${definition.minimumItems} to ${definition.maximumItems} distinct " +
                "members of $members"
        } else {
            "one of $members"
        }
    }

    private fun list(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? {
        val members = value.textItems() ?: return null
        val valid =
            members.size in definition.minimumItems..definition.maximumItems &&
                members.distinct().size == members.size &&
                members.all { it in definition.allowedValues }
        return if (valid) {
            arrayOfText(definition.allowedValues.filter { it in members })
        } else {
            null
        }
    }
}

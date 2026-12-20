package com.finaxis.platform.regulatory.domain

import java.time.OffsetDateTime
import java.util.UUID

/**
 * One cited parameter of a [RegulatoryPackVersion]: a key, its typed value and the citation that
 * sources it (ADR 0060 D5). A parameter belongs to one `parameterRevision` of its version, so an
 * amendment adds a revision rather than rewriting approved rows. Mirrors `regulatory_parameter` in
 * `docs/database/regulatory-erd.md`.
 *
 * [valueJson] is the JSONB text as stored. The domain holds it as a string so that no jOOQ type
 * reaches it; the catalogue that validates each key's value and its type is #506's.
 */
data class RegulatoryParameter(
    val id: UUID,
    val packVersionId: UUID,
    val parameterRevision: Int,
    val parameterKey: String,
    val valueType: RegulatoryParameterValueType,
    val valueJson: String,
    val sourceCitation: String,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
)

/**
 * The shape of a [RegulatoryParameter]'s value. Mirrors `chk_regulatory_parameter_value_type`; a
 * key is bound to one of these by the parameter catalogue (#506), not by this type.
 */
enum class RegulatoryParameterValueType {
    /** A true or false value. */
    BOOLEAN,

    /** A whole number. */
    INTEGER,

    /** A decimal number. */
    DECIMAL,

    /** A percentage. */
    PERCENT,

    /** An amount of money in a currency. */
    MONEY,

    /** A month and day with no year, such as a fiscal year start. */
    MONTH_DAY,

    /** A single language code. */
    LANGUAGE,

    /** An ordered list of language codes. */
    LANGUAGE_LIST,

    /** A currency code. */
    CURRENCY,

    /** An IANA time zone identifier. */
    TIMEZONE,

    /** One member of a closed set of codes that the catalogue names. */
    ENUM,
}

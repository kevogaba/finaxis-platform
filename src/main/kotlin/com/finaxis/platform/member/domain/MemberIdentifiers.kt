package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import java.text.Normalizer
import java.time.LocalDate

/** The kinds of identifier a member may hold (ADR 0062 "Catalogue"). */
enum class IdentifierType {
    /** A national identity card number. */
    NATIONAL_ID,

    /** A passport number. */
    PASSPORT,

    /** A tax authority's number. */
    TAX_ID,

    /** A group's or company's registration number. */
    REGISTRATION_NUMBER,

    /** A telephone number. */
    PHONE,

    /** An email address. */
    EMAIL,
    ;

    /** The blind-index context of this type, so equal values of two types do not collide. */
    val blindIndexContext: String get() = "member_identifier.${name.lowercase()}"

    /** Whether an expiry date may be recorded. */
    val mayExpire: Boolean get() = this == NATIONAL_ID || this == PASSPORT

    /**
     * Whether a member of [memberType] may hold one. A joint member's phone and tax numbers are
     * its signatories' (ADR 0062 P4).
     */
    fun allowedFor(memberType: MemberType): Boolean =
        when (memberType) {
            MemberType.INDIVIDUAL -> this != REGISTRATION_NUMBER
            MemberType.JOINT -> this == EMAIL
            MemberType.GROUP, MemberType.CORPORATE -> this != NATIONAL_ID && this != PASSPORT
        }
}

/** The part of an identifier the type rules read; it carries no value. */
data class IdentifierShape(
    val type: IdentifierType,
    val expiresOn: LocalDate? = null,
)

/** Why a set of identifiers is refused. */
enum class IdentifierRuleViolation {
    /** More than one current identifier of a type. */
    DUPLICATE_TYPE,

    /** A type this kind of member does not hold. */
    TYPE_NOT_ALLOWED,

    /** An expiry date on a type that does not expire. */
    EXPIRY_NOT_ALLOWED,
}

/** The first rule the current [identifiers] of a member break, or `null` when they break none. */
fun identifierRuleViolation(
    memberType: MemberType,
    identifiers: List<IdentifierShape>,
): IdentifierRuleViolation? =
    when {
        identifiers.map { it.type }.toSet().size != identifiers.size -> {
            IdentifierRuleViolation.DUPLICATE_TYPE
        }

        identifiers.any { !it.type.allowedFor(memberType) } -> {
            IdentifierRuleViolation.TYPE_NOT_ALLOWED
        }

        identifiers.any { it.expiresOn != null && !it.type.mayExpire } -> {
            IdentifierRuleViolation.EXPIRY_NOT_ALLOWED
        }

        else -> {
            null
        }
    }

/**
 * The canonical form of an identifier, which is what is encrypted and indexed. Each function
 * answers `null` for text that does not have the general shape of its kind; no country's format is
 * checked (ADR 0062 P11). Phone numbers are not normalised here yet.
 */
object IdentifierNormalisation {
    private const val MAX_EMAIL = 254
    private val DOCUMENT_NUMBER = Regex("[A-Z0-9]{4,30}")
    private val REGISTRATION_NUMBER = Regex("(?=.*[A-Z0-9])[A-Z0-9/.-]{4,30}")
    private val EMAIL = Regex("[^@\\s\\p{Cntrl}\\p{Cf}]+@[^@\\s\\p{Cntrl}\\p{Cf}]+")

    /** A national ID, passport or tax number: spaces and hyphens do not count. */
    fun documentNumber(raw: String): String? =
        canonical(raw) { it.isWhitespace() || it == '-' }.takeIf(DOCUMENT_NUMBER::matches)

    /** A registration number: spaces do not count; `/`, `-` and `.` are part of it. */
    fun registrationNumber(raw: String): String? =
        canonical(raw, Char::isWhitespace).takeIf(REGISTRATION_NUMBER::matches)

    /** An email address: NFC, trimmed, in lower case, with no invisible format character. */
    fun email(raw: String): String? =
        Normalizer
            .normalize(raw.trim().lowercase(), Normalizer.Form.NFC)
            .takeIf { it.length <= MAX_EMAIL && EMAIL.matches(it) }

    private fun canonical(
        raw: String,
        ignored: (Char) -> Boolean,
    ): String =
        Normalizer
            .normalize(raw, Normalizer.Form.NFKC)
            .uppercase()
            .filterNot(ignored)
}

package com.finaxis.platform.member.domain

import com.finaxis.platform.member.MemberType
import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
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

    /**
     * [value] as shown to a reader who may not see it whole: its last four characters, fewer when
     * that would leave less than half hidden. An email address keeps its first character (none of
     * a one-character name) and its domain.
     */
    fun mask(value: String): String {
        if (this == EMAIL) {
            val name = value.substringBefore('@')
            val first = if (name.length > 1) name.take(1) else ""
            return "$first$MASK_OF_NAME@${value.substringAfter('@')}"
        }
        return maskAllButTail(value)
    }

    /** Whether a document proves it (#538): a phone number or an email address has none. */
    val verifiable: Boolean get() = this != PHONE && this != EMAIL

    /**
     * The only document that may record a check of one (#538, owner decision); `null` for a
     * type that is not [verifiable].
     */
    val provingDocument: DocumentSeen?
        get() =
            when (this) {
                NATIONAL_ID -> DocumentSeen.NATIONAL_ID_CARD
                PASSPORT -> DocumentSeen.PASSPORT
                TAX_ID -> DocumentSeen.TAX_CERTIFICATE
                REGISTRATION_NUMBER -> DocumentSeen.REGISTRATION_CERTIFICATE
                PHONE, EMAIL -> null
            }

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

    private companion object {
        const val MASK_OF_NAME = "***"
    }
}

private const val SHOWN = 4

/**
 * [value] with only its last four characters shown, fewer when that would leave less than half
 * hidden.
 */
fun maskAllButTail(value: String): String {
    val shown = minOf(SHOWN, value.length / 2)
    return "*".repeat(value.length - shown) + value.takeLast(shown)
}

/** What is known of an identifier's truth; only an identity check moves it (#538). */
enum class VerificationStatus {
    /** Stated, not yet checked. */
    UNVERIFIED,

    /** Checked and found true. */
    VERIFIED,

    /** Checked and found false. */
    FAILED,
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
 * checked (ADR 0062 P11).
 */
object IdentifierNormalisation {
    private const val MAX_EMAIL = 254
    private val DOCUMENT_NUMBER = Regex("[A-Z0-9]{4,30}")
    private val REGISTRATION_NUMBER = Regex("(?=.*[A-Z0-9])[A-Z0-9/.-]{4,30}")
    private val EMAIL = Regex("[^@\\s\\p{Cntrl}\\p{Cf}]+@[^@\\s\\p{Cntrl}\\p{Cf}]+")

    private val SHORT_REFERENCE = Regex("(?=.*[A-Z0-9])[A-Z0-9/.-]{1,40}")

    // No letters: the parser would read them as keypad digits.
    private val PHONE = Regex("\\+?[0-9 ().-]{3,30}")

    // Digits and the marks between them alone, and too long for a house number.
    private val PHONE_LIKE = Regex("\\s*\\+?[0-9 ().-]{7,}\\s*")

    /** The canonical form of a value of [type]; [region] is read for a phone number only. */
    fun of(
        type: IdentifierType,
        raw: String,
        region: () -> String,
    ): String? =
        when (type) {
            IdentifierType.NATIONAL_ID, IdentifierType.PASSPORT, IdentifierType.TAX_ID -> {
                documentNumber(raw)
            }

            IdentifierType.REGISTRATION_NUMBER -> {
                registrationNumber(raw)
            }

            IdentifierType.PHONE -> {
                phone(raw, region())
            }

            IdentifierType.EMAIL -> {
                email(raw)
            }
        }

    /**
     * A telephone number in E.164. A number without a `+` is read as one of [region] (ISO 3166-1
     * alpha-2). Only its length is checked, not the country's number ranges, and an extension,
     * which E.164 cannot hold, is refused.
     */
    fun phone(
        raw: String,
        region: String,
    ): String? {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
        if (!PHONE.matches(text)) return null
        val numbers = PhoneNumberUtil.getInstance()
        return try {
            val number = numbers.parse(text, region)
            val possible = numbers.isPossibleNumberWithReason(number)
            if (possible == PhoneNumberUtil.ValidationResult.IS_POSSIBLE &&
                !number.hasExtension()
            ) {
                numbers.format(number, PhoneNumberUtil.PhoneNumberFormat.E164)
            } else {
                null
            }
        } catch (ignored: NumberParseException) {
            null
        }
    }

    /**
     * A free-text contact (a phone number, an email address or a postal address): one that can
     * only be a phone number is kept as [phone] gives it, and is null when it is not one. Any
     * other text is kept as stated.
     */
    fun contact(
        raw: String,
        region: () -> String,
    ): String? = if (PHONE_LIKE.matches(raw)) phone(raw, region()) else raw

    /** A national ID, passport or tax number: spaces and hyphens do not count. */
    fun documentNumber(raw: String): String? =
        canonical(raw) { it.isWhitespace() || it == '-' }.takeIf(DOCUMENT_NUMBER::matches)

    /** A registration number: spaces do not count; `/`, `-` and `.` are part of it. */
    fun registrationNumber(raw: String): String? =
        canonical(raw, Char::isWhitespace).takeIf(REGISTRATION_NUMBER::matches)

    /**
     * A short reference such as a payroll number, an employer code or a check-off code: upper
     * case, and spaces do not count; `/`, `-` and `.` are part of it.
     */
    fun shortReference(raw: String): String? =
        canonical(raw, Char::isWhitespace).takeIf(SHORT_REFERENCE::matches)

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

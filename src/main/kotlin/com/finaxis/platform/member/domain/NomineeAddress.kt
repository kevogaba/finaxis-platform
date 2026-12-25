package com.finaxis.platform.member.domain

import java.time.LocalDate

private const val ADULT_AGE = 18L

/** Where a nominee can be told of a death; both null means staff have to call them. */
data class NomineeAddress(
    val phoneNumber: String?,
    val email: String?,
) {
    /** True when neither a message nor an email can reach them. */
    val unreachable: Boolean
        get() = phoneNumber == null && email == null

    override fun toString(): String = "NomineeAddress([redacted])"
}

/**
 * The contact of [nominee] to write to: the guardian's while the nominee is under 18 on [today],
 * read as an email address or as a phone number of [countryCode]; anything else is neither.
 */
fun nomineeContact(
    nominee: RelatedParty,
    today: LocalDate,
): String? {
    val born = nominee.dateOfBirth
    val minor = born != null && born.plusYears(ADULT_AGE) > today
    return if (minor) nominee.guardianContact else nominee.contact
}

/** [nomineeContact] read as an email address or a phone number. */
fun nomineeAddress(
    nominee: RelatedParty,
    today: LocalDate,
    countryCode: String,
): NomineeAddress {
    val contact = nomineeContact(nominee, today) ?: return NomineeAddress(null, null)
    val email = IdentifierNormalisation.email(contact)
    return if (email != null) {
        NomineeAddress(null, email)
    } else {
        NomineeAddress(IdentifierNormalisation.phone(contact, countryCode), null)
    }
}

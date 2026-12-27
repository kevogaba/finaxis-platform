package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelatedPartyViolation
import com.finaxis.platform.member.domain.relatedPartyViolation
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** What the register accepts of a draft's related parties, and the form it keeps them in. */
@Component
class MemberRelatedPartyRules(
    private val businessDates: MemberBusinessDateLookup,
    private val countries: MemberCountryLookup,
) {
    /**
     * The values to write for [parties]. A contact stated exactly as one is [held] stays as it is,
     * so one recorded before phone numbers were normalised is not a change. A refusal about one
     * entry names its position, never a person or a value.
     */
    fun prepare(
        organisationId: UUID,
        parties: List<RelatedParty>,
        held: Set<RelatedParty> = emptySet(),
    ): List<RelatedParty> {
        val region by lazy { countries.countryCode(organisationId) }
        val contacts = held.flatMap { listOfNotNull(it.contact, it.guardianContact) }.toSet()
        val normalised =
            parties.mapIndexed { index, party ->
                if (party in held) party else normalised(party, entry(index), contacts) { region }
            }
        val businessDate by lazy { businessDate(organisationId) }
        requireRules(normalised) { businessDate }
        return normalised
    }

    private fun businessDate(organisationId: UUID): LocalDate =
        businessDates.currentBusinessDate(organisationId)
            ?: throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )

    private fun requireRules(
        parties: List<RelatedParty>,
        businessDate: () -> LocalDate,
    ) {
        parties.forEachIndexed { index, party ->
            relatedPartyViolation(listOf(party), businessDate)
                ?.let { throw refusalOf(it, entry(index)) }
        }
        // What is left is a rule of the set, about no one entry.
        relatedPartyViolation(parties, businessDate)?.let { throw refusalOf(it) }
    }

    private fun entry(position: Int) = "related_parties[$position]"

    /**
     * Trimmed text, two decimals on a share, a canonical identification number, and a phone
     * number in E.164 as the member's own is (MG-19). An optional
     * text that trims to nothing (Unicode spaces pass `@NotBlank`) is absent.
     */
    private fun normalised(
        party: RelatedParty,
        field: String,
        heldContacts: Set<String>,
        region: () -> String,
    ): RelatedParty =
        party.copy(
            fullName = required(party.fullName, field),
            relationship = required(party.relationship, field),
            contact =
                party.contact.takeIf { it in heldContacts }
                    ?: contact(party.contact, field, region),
            allocationPercent =
                party.allocationPercent?.let {
                    if (it.stripTrailingZeros().scale() > DECIMALS) it else it.setScale(DECIMALS)
                },
            guardianName = optional(party.guardianName),
            guardianContact =
                party.guardianContact.takeIf { it in heldContacts }
                    ?: contact(party.guardianContact, field, region),
            identificationNumber =
                optional(party.identificationNumber)
                    ?.let { number(party.identificationType, it, field) },
        )

    private fun optional(text: String?): String? = text?.trim()?.ifEmpty { null }

    private fun contact(
        text: String?,
        field: String,
        region: () -> String,
    ): String? =
        optional(text)?.let {
            IdentifierNormalisation.contact(it, region)
                ?: throw InvalidOperationException(
                    code = MemberErrors.RELATED_PARTY_CONTACT_INVALID,
                    safeDetail = "A contact that is a phone number is not a valid one.",
                    field = field,
                )
        }

    private fun required(
        text: String,
        field: String,
    ): String =
        optional(text)
            ?: throw InvalidRequestException(
                code = "validation_failed",
                safeDetail = "A related party's name and relationship must not be blank.",
                field = field,
            )

    private fun number(
        type: IdentificationType?,
        raw: String,
        field: String,
    ): String =
        when (type) {
            // Without a type the pair rule refuses it; the value is kept as stated until then.
            null -> raw

            IdentificationType.BIRTH_CERTIFICATE -> IdentifierNormalisation.registrationNumber(raw)

            else -> IdentifierNormalisation.documentNumber(raw)
        } ?: throw InvalidOperationException(
            code = MemberErrors.IDENTIFICATION_INVALID,
            safeDetail = "The identification number is not valid.",
            field = field,
        )

    private companion object {
        const val DECIMALS = 2
    }
}

/** The refusal of [violation]: a fixed sentence, naming no person and no value. */
internal fun refusalOf(
    violation: RelatedPartyViolation,
    field: String? = null,
): InvalidOperationException {
    val (code, detail) =
        when (violation) {
            RelatedPartyViolation.NOMINEE_INCOMPLETE -> {
                MemberErrors.NOMINEE_INCOMPLETE to
                    "A nominee needs a contact, a share and a date of birth."
            }

            RelatedPartyViolation.ALLOCATION_NOT_ALLOWED -> {
                MemberErrors.ALLOCATION_NOT_ALLOWED to "Only a nominee holds a share."
            }

            RelatedPartyViolation.ALLOCATION_INVALID -> {
                MemberErrors.ALLOCATION_INVALID to
                    "A share is from 0.01 to 100.00, with at most two decimals."
            }

            RelatedPartyViolation.ALLOCATION_EXCEEDED -> {
                MemberErrors.ALLOCATION_EXCEEDED to
                    "The nominees' shares total more than 100.00."
            }

            RelatedPartyViolation.GUARDIAN_REQUIRED -> {
                MemberErrors.GUARDIAN_REQUIRED to
                    "A nominee under 18 needs a guardian's name and contact."
            }

            RelatedPartyViolation.GUARDIAN_INCOMPLETE -> {
                MemberErrors.GUARDIAN_INCOMPLETE to
                    "State a guardian's name and contact together."
            }

            RelatedPartyViolation.IDENTIFICATION_INCOMPLETE -> {
                MemberErrors.IDENTIFICATION_INCOMPLETE to
                    "State an identification type and number together."
            }

            RelatedPartyViolation.NEXT_OF_KIN_REQUIRED -> {
                MemberErrors.NEXT_OF_KIN_REQUIRED to "At least one next of kin is required."
            }

            RelatedPartyViolation.ALLOCATION_INCOMPLETE -> {
                MemberErrors.ALLOCATION_INCOMPLETE to
                    "The nominees' shares must total 100.00."
            }
        }
    return InvalidOperationException(code = code, safeDetail = detail, field = field)
}

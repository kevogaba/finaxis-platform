package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelatedPartyViolation
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.relatedPartyViolation
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val MAX_VALUE = 254
private const val MAX_LINE = 200
private const val MAX_PLACE = 100
private const val MAX_POSTAL = 20
private const val MAX_PARTY_NAME = 200
private const val MAX_RELATIONSHIP = 60
private const val MAX_ROLE = 60
private const val MAX_NUMBER_TEXT = 40
private const val MAX_PAYROLL = 60
private const val DECIMALS = 2
private val COUNTRY = Regex("[A-Z]{2}")
private val SHARE = Regex("\\d{1,3}(\\.\\d{1,6})?")
private val HUNDRED = BigDecimal("100")

/** An employer of the tenant as a file names it. */
data class ImportEmployer(
    val id: UUID,
    val active: Boolean,
)

/** What the lines below a member are judged against. */
class DetailLineContext(
    val businessDate: LocalDate,
    val employers: Map<String, ImportEmployer>,
    val country: () -> String,
)

/** Reads the lines that state parts of a member; null for a refused one. */
class MemberImportDetailReader(
    private val context: DetailLineContext,
) {
    /** An `IDENTIFIER` line of a member of [memberType]. */
    fun identifier(
        line: ImportLine,
        memberType: MemberType,
    ): ImportedIdentifier? {
        line.required("identifier_type", ImportLine.CONSTANT_LENGTH)
        val type = line.constant<IdentifierType>("identifier_type")
        val raw = line.required("value", MAX_VALUE)
        val expires = line.date("expires_on")
        if (type == null || raw == null) return null
        if (!type.allowedFor(memberType)) {
            return line.refuse(ImportCode.NOT_FOR_MEMBER_TYPE, "identifier_type")
        }
        if (expires != null && !type.mayExpire) {
            line.report(ImportCode.INVALID_VALUE, "expires_on")
        }
        return IdentifierNormalisation.of(type, raw, context.country)?.let {
            ImportedIdentifier(line.line, type, it, expires)
        } ?: line.refuse(ImportCode.INVALID_VALUE, "value")
    }

    /** An `ADDRESS` line. */
    fun address(line: ImportLine): MemberAddress? {
        line.required("address_type", ImportLine.CONSTANT_LENGTH)
        val type = line.constant<AddressType>("address_type")
        val line1 = line.required("line1", MAX_LINE)
        val line2 = line.optional("line2", MAX_LINE)
        val locality = line.optional("locality", MAX_PLACE)
        val region = line.optional("region", MAX_PLACE)
        val postal = line.optional("postal_code", MAX_POSTAL)
        val country = countryCode(line)
        return if (type == null || line1 == null || country == null) {
            null
        } else {
            MemberAddress(type, line1, line2, locality, region, postal, country)
        }
    }

    /** A `RELATED_PARTY` line. A nominee's gaps are warnings; a wrong share is an error. */
    fun relatedParty(line: ImportLine): RelatedParty? {
        line.required("kind", ImportLine.CONSTANT_LENGTH)
        val kind = line.constant<RelationKind>("kind")
        val name = line.required("full_name", MAX_PARTY_NAME)
        val relationship = line.required("relationship", MAX_RELATIONSHIP)
        val contact = line.optional("contact", MAX_LINE)
        val share = share(line, kind)
        val born = line.date("date_of_birth")
        if (born != null && born > context.businessDate) {
            line.report(ImportCode.DATE_IN_FUTURE, "date_of_birth")
        }
        val guardian = line.optional("guardian_name", MAX_PARTY_NAME)
        val guardianContact = line.optional("guardian_contact", MAX_LINE)
        val identificationType = line.constant<IdentificationType>("identification_type")
        val number = identificationNumber(line, identificationType)
        if (kind == null || name == null || relationship == null) return null
        if ((guardian == null) != (guardianContact == null)) {
            line.report(ImportCode.INCOMPLETE_PAIR, "guardian_name")
        }
        val party =
            RelatedParty(
                kind = kind,
                fullName = name,
                relationship = relationship,
                contact = contact,
                allocationPercent = share,
                dateOfBirth = born,
                guardianName = guardian.takeIf { guardianContact != null },
                guardianContact = guardianContact.takeIf { guardian != null },
                identificationType = identificationType.takeIf { number != null },
                identificationNumber = number,
            )
        gaps(line, party)
        return party.takeIf { kind != RelationKind.NOMINEE || share != null }
    }

    private fun gaps(
        line: ImportLine,
        party: RelatedParty,
    ) {
        if (party.kind != RelationKind.NOMINEE || party.allocationPercent == null) return
        if (party.contact == null || party.dateOfBirth == null) {
            line.report(ImportCode.NOMINEE_INCOMPLETE)
            return
        }
        val violation = relatedPartyViolation(listOf(party)) { context.businessDate }
        if (violation == RelatedPartyViolation.GUARDIAN_REQUIRED) {
            line.report(ImportCode.GUARDIAN_MISSING, "guardian_name")
        }
    }

    private fun share(
        line: ImportLine,
        kind: RelationKind?,
    ): BigDecimal? {
        val text = line.optional("allocation_percent", ImportLine.CONSTANT_LENGTH)
        if (kind != RelationKind.NOMINEE) {
            if (text != null && kind != null) {
                line.report(ImportCode.ALLOCATION_NOT_ALLOWED, "allocation_percent")
            }
            return null
        }
        if (text == null) return line.refuse(ImportCode.REQUIRED, "allocation_percent")
        val share = text.takeIf(SHARE::matches)?.toBigDecimal()
        return share
            ?.takeIf {
                it.signum() > 0 && it <= HUNDRED && it.stripTrailingZeros().scale() <= DECIMALS
            }?.setScale(DECIMALS)
            ?: line.refuse(ImportCode.ALLOCATION_INVALID, "allocation_percent")
    }

    private fun identificationNumber(
        line: ImportLine,
        type: IdentificationType?,
    ): String? {
        val raw = line.optional("identification_number", MAX_NUMBER_TEXT)
        if ((raw == null) != (type == null)) {
            line.report(ImportCode.INCOMPLETE_PAIR, "identification_number")
        }
        if (raw == null || type == null) return null
        val number =
            if (type == IdentificationType.BIRTH_CERTIFICATE) {
                IdentifierNormalisation.registrationNumber(raw)
            } else {
                IdentifierNormalisation.documentNumber(raw)
            }
        return number ?: line.refuse(ImportCode.INVALID_VALUE, "identification_number")
    }

    /** An `EMPLOYMENT` line. */
    fun employment(line: ImportLine): ImportedEmployment? {
        val employer = employer(line)
        val raw = line.optional("payroll_number", MAX_PAYROLL)
        val payroll =
            raw?.let {
                IdentifierNormalisation.shortReference(it)
                    ?: line.refuse(ImportCode.INVALID_VALUE, "payroll_number")
            }
        line.required("from_date", ImportLine.CONSTANT_LENGTH)
        val from = line.date("from_date")
        val to = line.date("to_date")
        if (from != null && to != null && to < from) {
            line.report(ImportCode.INVALID_VALUE, "to_date")
            return null
        }
        return if (employer == null || from == null) {
            null
        } else {
            ImportedEmployment(line.line, employer, payroll, from, to)
        }
    }

    /** A `SIGNATORY` line; who it names is checked against the whole file and the register. */
    fun signatory(line: ImportLine): ImportedSignatory? {
        val number = line.required("signatory_member_number", MAX_NUMBER_TEXT)
        val role = line.required("role", MAX_ROLE)
        return if (number == null || role == null) {
            null
        } else {
            ImportedSignatory(line.line, number, role)
        }
    }

    private fun employer(line: ImportLine): UUID? {
        val raw = line.required("employer_code", MAX_PAYROLL) ?: return null
        val employer =
            IdentifierNormalisation.shortReference(raw)?.let { context.employers[it] }
                ?: return line.refuse(ImportCode.EMPLOYER_UNKNOWN, "employer_code")
        return if (employer.active) {
            employer.id
        } else {
            line.refuse(ImportCode.EMPLOYER_NOT_ACTIVE, "employer_code")
        }
    }

    private fun countryCode(line: ImportLine): String? {
        val text = line.required("country_code", ImportLine.CONSTANT_LENGTH) ?: return null
        return text.uppercase().takeIf(COUNTRY::matches)
            ?: line.refuse(ImportCode.INVALID_VALUE, "country_code")
    }
}

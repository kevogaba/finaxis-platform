package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.isExpired
import java.math.BigDecimal
import java.time.LocalDate

private val HUNDRED = BigDecimal("100")

/**
 * What an application would ask for and an old register may not hold: each gap is a warning that
 * flags the member for a KYC review (owner decision 49). An exited member is not flagged.
 */
class MemberImportCompleteness(
    private val businessDate: LocalDate,
    private val issues: ImportIssues,
    /** The identifiers the tenant's pack asks of a group or company, beyond the usual ones. */
    private val entityRequired: Set<IdentifierType>,
) {
    /** The warnings of [member]. */
    fun check(member: ImportedMember) {
        if (member.exited) return
        personal(member)
        identifiers(member)
        relatedParties(member)
        if (member.consent == null) warn(member, ImportCode.CONSENT_MISSING, "consent_date")
    }

    private fun personal(member: ImportedMember) {
        val person = member.person ?: return
        listOf(
            Triple(person.dateOfBirth, ImportCode.DATE_OF_BIRTH_MISSING, "date_of_birth"),
            Triple(person.gender, ImportCode.GENDER_MISSING, "gender"),
            Triple(person.maritalStatus, ImportCode.MARITAL_STATUS_MISSING, "marital_status"),
            Triple(person.occupation, ImportCode.OCCUPATION_MISSING, "occupation"),
        ).filter { it.first == null }
            .forEach { warn(member, it.second, it.third) }
        if (member.addresses.none { it.type == AddressType.PHYSICAL }) {
            warn(member, ImportCode.ADDRESS_MISSING)
        }
    }

    private fun identifiers(member: ImportedMember) {
        missingIdentifiers(member)
        member.identifiers
            .filter { isExpired(it.expiresOn, businessDate) }
            .forEach {
                issues.add(
                    it.line,
                    ImportCode.IDENTIFIER_EXPIRED,
                    "expires_on",
                    member.memberNumber,
                )
            }
    }

    private fun missingIdentifiers(member: ImportedMember) {
        val held = member.identifiers.map { it.type }.toSet()
        val type = member.memberType
        if (type == MemberType.INDIVIDUAL &&
            IdentifierType.NATIONAL_ID !in held &&
            IdentifierType.PASSPORT !in held
        ) {
            warn(member, ImportCode.IDENTITY_NUMBER_MISSING)
        }
        if (IdentifierType.REGISTRATION_NUMBER.allowedFor(type) &&
            IdentifierType.REGISTRATION_NUMBER !in held
        ) {
            warn(member, ImportCode.REGISTRATION_NUMBER_MISSING)
        }
        if (expectsTaxNumber(type) && IdentifierType.TAX_ID !in held) {
            warn(member, ImportCode.TAX_NUMBER_MISSING)
        }
        if (IdentifierType.PHONE.allowedFor(type) && IdentifierType.PHONE !in held) {
            warn(member, ImportCode.PHONE_MISSING)
        }
    }

    private fun expectsTaxNumber(type: MemberType): Boolean =
        type == MemberType.CORPORATE ||
            (type == MemberType.GROUP && IdentifierType.TAX_ID in entityRequired)

    private fun relatedParties(member: ImportedMember) {
        if (member.memberType == MemberType.INDIVIDUAL &&
            member.relatedParties.none { it.kind == RelationKind.NEXT_OF_KIN }
        ) {
            warn(member, ImportCode.NEXT_OF_KIN_MISSING)
        }
        val shares = member.relatedParties.mapNotNull { it.allocationPercent }
        if (shares.isNotEmpty() && total(shares) < HUNDRED) {
            warn(member, ImportCode.ALLOCATION_INCOMPLETE)
        }
    }

    private fun warn(
        member: ImportedMember,
        code: ImportCode,
        column: String? = null,
    ) = issues.add(member.line, code, column, member.memberNumber)

    private fun total(shares: List<BigDecimal>): BigDecimal =
        shares.fold(BigDecimal.ZERO, BigDecimal::add)
}

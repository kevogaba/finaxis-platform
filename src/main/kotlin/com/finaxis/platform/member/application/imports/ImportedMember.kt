package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.RelatedParty
import java.time.LocalDate
import java.util.UUID

/** A member's consent as an old register states it: only when it states both. */
data class ImportedConsent(
    val givenOn: LocalDate,
    val method: ConsentMethod,
)

/** An identifier of a file line, normalised. The string form holds no value. */
data class ImportedIdentifier(
    val line: Int,
    val type: IdentifierType,
    val value: String,
    val expiresOn: LocalDate?,
) {
    override fun toString(): String = "ImportedIdentifier(line=$line, type=$type, [redacted])"
}

/** An employment of a file line. The string form holds no payroll number. */
data class ImportedEmployment(
    val line: Int,
    val employerId: UUID,
    val payrollNumber: String?,
    val fromDate: LocalDate,
    val toDate: LocalDate?,
) {
    override fun toString(): String = "ImportedEmployment(line=$line, [redacted])"
}

/** A signatory of a file line, named by member number. */
data class ImportedSignatory(
    val line: Int,
    val memberNumber: String,
    val role: String,
) {
    override fun toString(): String = "ImportedSignatory(line=$line, [redacted])"
}

/**
 * One member as a file states them, parsed and normalised: what applying a batch writes (#549b).
 * Personal data: it is never stored outside the register, logged or put in a job.
 */
data class ImportedMember(
    val line: Int,
    val memberNumber: String,
    val memberType: MemberType,
    val status: MemberStatus,
    val homeBranchId: UUID,
    val displayName: String,
    val joinedOn: LocalDate,
    val exitedOn: LocalDate?,
    val preferredLanguage: String,
    /** Null for a joint, group or company member. */
    val person: MemberPerson?,
    val mandateRule: MandateRule?,
    val consent: ImportedConsent?,
    /** Why an exited member left, as far as the file says; a blank cell is null. */
    val exitReason: MemberExitKind? = null,
    val identifiers: List<ImportedIdentifier> = emptyList(),
    val addresses: List<MemberAddress> = emptyList(),
    val relatedParties: List<RelatedParty> = emptyList(),
    val employments: List<ImportedEmployment> = emptyList(),
    val signatories: List<ImportedSignatory> = emptyList(),
) {
    /** An exited member holds no live identifier and is not flagged for review. */
    val exited: Boolean get() = status == MemberStatus.EXITED

    override fun toString(): String = "ImportedMember(line=$line, [redacted])"
}

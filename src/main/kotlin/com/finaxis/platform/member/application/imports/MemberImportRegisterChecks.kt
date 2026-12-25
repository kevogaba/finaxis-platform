package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.member.MemberNumberFormat
import com.finaxis.platform.member.MemberNumberFormatLookup
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberNumberStore
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

private const val PAYROLL_INDEX_CONTEXT = "member_employment.payroll"
private const val FAR_AHEAD = 100_000L

/** The values a file may not repeat, in the file or against the register. */
@Component
class MemberImportRegisterChecks(
    private val lookups: MemberImportLookups,
    private val blindIndex: TenantBlindIndex,
    private val numbers: MemberNumberStore,
    private val formats: MemberNumberFormatLookup,
) {
    /**
     * Refuses a number the register holds, or one that would exhaust the counter. Answers the
     * highest counter value the file's numbers stand for under the tenant's format, if any.
     */
    fun numbers(
        organisationId: UUID,
        members: List<ImportedMember>,
        registered: Map<String, RegisteredMember>,
        issues: ImportIssues,
    ): Long? {
        val next by lazy { numbers.peekNext(organisationId) }
        val formatOf =
            members.map { it.homeBranchId }.distinct().associateWith {
                formats.formatFor(organisationId, it)
            }
        var highest: Long? = null
        for (member in members) {
            val number = member.memberNumber
            if (number in registered) {
                issues.add(member.line, ImportCode.MEMBER_NUMBER_TAKEN, "member_number")
            }
            val value = formatOf.getValue(member.homeBranchId).parse(number) ?: continue
            if (value >= MemberNumberFormat.MAX_NUMBER) {
                issues.add(member.line, ImportCode.MEMBER_NUMBER_EXHAUSTS_COUNTER, "member_number")
            } else if (value - next > FAR_AHEAD) {
                issues.add(
                    member.line,
                    ImportCode.MEMBER_NUMBER_FAR_AHEAD,
                    "member_number",
                    number,
                )
            }
            highest = maxOf(highest ?: value, value)
        }
        return highest
    }

    /**
     * Refuses an identifier two members of the file state, or one a live identifier holds. An
     * exited member's identifiers are history and are not live, and an email may be shared.
     */
    fun identifiers(
        organisationId: UUID,
        members: List<ImportedMember>,
        issues: ImportIssues,
    ) {
        val live =
            members
                .filterNot { it.exited }
                .flatMap { it.identifiers }
                .filter { it.type != IdentifierType.EMAIL }
        for ((type, stated) in live.groupBy { it.type }) {
            stated
                .groupBy { it.value }
                .values
                .filter { it.size > 1 }
                .flatten()
                .forEach {
                    issues.add(it.line, ImportCode.IDENTIFIER_DUPLICATE_IN_FILE, "value")
                }
            val indexed =
                stated.mapNotNull { identifier ->
                    blindIndex
                        .macIfKeyed(organisationId, type.blindIndexContext, identifier.value)
                        ?.let { identifier to it }
                }
            val held = lookups.liveIdentifiers(organisationId, type, indexed.map { it.second })
            indexed
                .filter { (_, index) -> hex(index) in held }
                .forEach { (identifier, _) ->
                    issues.add(identifier.line, ImportCode.IDENTIFIER_ALREADY_HELD, "value")
                }
        }
    }

    /**
     * Refuses a payroll number two employments would hold with one employer on one day. A member
     * who has left holds none: their employments are imported ended.
     */
    fun payrollNumbers(
        organisationId: UUID,
        members: List<ImportedMember>,
        issues: ImportIssues,
    ) {
        val stated =
            members
                .filterNot { it.exited }
                .flatMap { it.employments }
                .filter { it.payrollNumber != null }
        stated
            .groupBy { it.employerId to it.payrollNumber }
            .values
            .forEach { same -> overlapping(same).forEach { payrollTaken(it, issues) } }
        val indexed =
            stated.mapNotNull { employment ->
                blindIndex
                    .macIfKeyed(
                        organisationId,
                        PAYROLL_INDEX_CONTEXT,
                        checkNotNull(employment.payrollNumber),
                    )?.let { employment to it }
            }
        val held =
            lookups
                .heldPayrollNumbers(organisationId, indexed.map { it.second })
                .groupBy { it.employerId to hex(it.blindIndex) }
        indexed
            .filter { (employment, index) ->
                held[employment.employerId to hex(index)].orEmpty().any {
                    overlap(employment.fromDate, employment.toDate, it.fromDate, it.toDate)
                }
            }.forEach { (employment, _) -> payrollTaken(employment, issues) }
    }

    /** Refuses a signatory who is no individual member of the file or the register. */
    fun signatories(
        members: List<ImportedMember>,
        inFile: Map<String, ImportedMember>,
        registered: Map<String, RegisteredMember>,
        issues: ImportIssues,
    ) {
        for (member in members.filter { it.memberType != MemberType.INDIVIDUAL }) {
            val able = member.signatories.count { signs(member, it, inFile, registered, issues) }
            mandate(member, able, issues)
        }
    }

    /** Refuses or flags [signatory], and says whether they count towards [member]'s mandate. */
    private fun signs(
        member: ImportedMember,
        signatory: ImportedSignatory,
        inFile: Map<String, ImportedMember>,
        registered: Map<String, RegisteredMember>,
        issues: ImportIssues,
    ): Boolean {
        val own = inFile[signatory.memberNumber]
        val held = registered[signatory.memberNumber]
        val type = own?.memberType ?: held?.memberType
        if (type != MemberType.INDIVIDUAL || (own == null && held?.erased == true)) {
            issues.add(
                signatory.line,
                ImportCode.SIGNATORY_NOT_ELIGIBLE,
                "signatory_member_number",
            )
            return false
        }
        val status = own?.status ?: held?.status
        // An exited member is not flagged for review.
        if (!member.exited && status != MemberStatus.ACTIVE) {
            issues.add(
                signatory.line,
                ImportCode.SIGNATORY_NOT_ACTIVE,
                "signatory_member_number",
                member.memberNumber,
            )
        }
        // A dormant member still signs, as the register counts it.
        return status?.countsTowardsMandate == true
    }

    private fun mandate(
        member: ImportedMember,
        able: Int,
        issues: ImportIssues,
    ) {
        if (member.exited) return
        val rule = member.mandateRule
        if (rule == null) {
            issues.add(
                member.line,
                ImportCode.MANDATE_RULE_MISSING,
                "mandate_rule",
                member.memberNumber,
            )
        } else if (able < rule.requiredSignatories(member.memberType)) {
            issues.add(
                member.line,
                ImportCode.SIGNATORIES_INSUFFICIENT,
                member = member.memberNumber,
            )
        }
    }

    private fun payrollTaken(
        employment: ImportedEmployment,
        issues: ImportIssues,
    ) = issues.add(employment.line, ImportCode.PAYROLL_NUMBER_TAKEN, "payroll_number")

    private fun overlapping(same: List<ImportedEmployment>): List<ImportedEmployment> =
        same.filter { one ->
            same.any {
                it !== one && overlap(one.fromDate, one.toDate, it.fromDate, it.toDate)
            }
        }

    private fun overlap(
        from: LocalDate,
        to: LocalDate?,
        otherFrom: LocalDate,
        otherTo: LocalDate?,
    ): Boolean = (to == null || otherFrom <= to) && (otherTo == null || from <= otherTo)

    private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)
}

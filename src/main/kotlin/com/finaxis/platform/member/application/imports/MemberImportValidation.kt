package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberCountryLookup
import com.finaxis.platform.member.application.employer.EmployerStore
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.IdentifierNormalisation
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.ImportCode
import com.finaxis.platform.member.domain.ImportFormat
import com.finaxis.platform.member.domain.ImportRecordType
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A dry run's findings and, for [ImportValidation.members], what applying the file writes. */
class ImportValidation(
    val members: List<ImportedMember>,
    val issues: ImportIssues,
    val rowCount: Int,
    val memberCount: Int,
    val highestLegacyNumber: Long?,
) {
    /** The counts a batch keeps of this result. */
    fun outcome() =
        ImportOutcome(
            rowCount = rowCount,
            memberCount = memberCount,
            errorCount = issues.errorCount,
            warningCount = issues.warningCount,
            flaggedCount = issues.flaggedCount,
            highestLegacyNumber = highestLegacyNumber,
        )
}

/** What a file's lines are read against besides the file: branches, country, employers, pack. */
@Component
class MemberImportReferences(
    val branches: MemberBranchLookup,
    val countries: MemberCountryLookup,
    val employers: EmployerStore,
    val policy: RegulatoryPolicy,
)

/**
 * Reads a file and judges it against itself and the register, writing nothing. The dry run calls it
 * and so does applying a batch, which must not trust an older result.
 */
@Component
class MemberImportValidation(
    private val references: MemberImportReferences,
    private val businessDates: MemberBusinessDateLookup,
    private val lookups: MemberImportLookups,
    private val register: MemberImportRegisterChecks,
) {
    /** The findings on [content] as of the tenant's business date. */
    fun run(
        organisationId: UUID,
        content: ByteArray,
    ): ImportValidation {
        val issues = ImportIssues()
        val file = MemberImportFile.read(content, issues)
        val lines = file.of(ImportRecordType.MEMBER)
        val tooMany = lines.size > ImportFormat.MAX_MEMBERS
        if (tooMany) issues.add(0, ImportCode.TOO_MANY_MEMBERS)
        if (lines.isEmpty() && issues.errorCount == 0) {
            issues.add(0, ImportCode.FILE_HAS_NO_MEMBERS)
        }
        if (tooMany || lines.isEmpty()) {
            return ImportValidation(emptyList(), issues, file.rowCount, lines.size, null)
        }
        val businessDate =
            checkNotNull(businessDates.currentBusinessDate(organisationId)) {
                "Organisation $organisationId has no business date to validate an import on."
            }
        val members = assemble(organisationId, file, businessDate, issues)
        val highest = judge(organisationId, members, businessDate, issues)
        return ImportValidation(members, issues, file.rowCount, lines.size, highest)
    }

    private fun assemble(
        organisationId: UUID,
        file: MemberImportFile,
        businessDate: LocalDate,
        issues: ImportIssues,
    ): List<ImportedMember> {
        val memberContext =
            MemberLineContext(businessDate, branchesOf(organisationId, file)) {
                supportedLanguages(organisationId, businessDate)
            }
        val country by lazy { references.countries.countryCode(organisationId) }
        val detailContext =
            DetailLineContext(businessDate, employersOf(organisationId, file)) { country }
        return MemberImportAssembly(
            MemberImportMemberReader(memberContext),
            MemberImportDetailReader(detailContext),
            issues,
        ).assemble(file)
    }

    private fun judge(
        organisationId: UUID,
        members: List<ImportedMember>,
        businessDate: LocalDate,
        issues: ImportIssues,
    ): Long? {
        val named =
            members.map { it.memberNumber } +
                members.flatMap { member -> member.signatories.map { it.memberNumber } }
        val registered = lookups.membersByNumber(organisationId, named.toSet())
        val inFile = members.associateBy { it.memberNumber }
        val highest = register.numbers(organisationId, members, registered, issues)
        register.identifiers(organisationId, members, issues)
        register.payrollNumbers(organisationId, members, issues)
        register.signatories(members, inFile, registered, issues)
        val completeness =
            MemberImportCompleteness(
                businessDate,
                issues,
                entityRequiredIdentifiers(organisationId, businessDate),
            )
        members.forEach(completeness::check)
        return highest
    }

    private fun branchesOf(
        organisationId: UUID,
        file: MemberImportFile,
    ): Map<String, ImportBranch> {
        val codes = cells(file, ImportRecordType.MEMBER, "home_branch_code")
        return references.branches
            .byCode(organisationId, codes)
            .mapValues { (_, id) ->
                ImportBranch(id, references.branches.isActive(organisationId, id) == true)
            }
    }

    private fun employersOf(
        organisationId: UUID,
        file: MemberImportFile,
    ): Map<String, ImportEmployer> {
        val codes =
            cells(file, ImportRecordType.EMPLOYMENT, "employer_code")
                .mapNotNull(IdentifierNormalisation::shortReference)
                .toSet()
        return references.employers
            .byCode(organisationId, codes)
            .associate {
                it.code to ImportEmployer(it.id, it.status == EmployerStatus.ACTIVE)
            }
    }

    /** The distinct non-blank cells of one column, read without judging them. */
    private fun cells(
        file: MemberImportFile,
        type: ImportRecordType,
        column: String,
    ): Set<String> = file.of(type).mapNotNull { it.peek(column) }.toSet()

    /** None when no pack is in force or the one in force states none. */
    private fun entityRequiredIdentifiers(
        organisationId: UUID,
        businessDate: LocalDate,
    ): Set<IdentifierType> =
        try {
            references.policy
                .forTenant(organisationId, businessDate)
                .identity
                .entityRequiredIdentifiers()
                .map { IdentifierType.valueOf(it.name) }
                .toSet()
        } catch (ignored: ConflictException) {
            emptySet()
        }

    /** A society with no pack in force supports the default language only. */
    private fun supportedLanguages(
        organisationId: UUID,
        businessDate: LocalDate,
    ): Set<String> =
        try {
            references.policy
                .forTenant(organisationId, businessDate)
                .supportedLanguages()
                .toSet()
        } catch (ignored: ConflictException) {
            emptySet()
        }
}

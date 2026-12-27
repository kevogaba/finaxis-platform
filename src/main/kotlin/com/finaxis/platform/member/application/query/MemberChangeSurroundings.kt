package com.finaxis.platform.member.application.query

import com.finaxis.platform.member.application.EmploymentPeriod
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDraftRules
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.change.EmploymentValues
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberChangeReplacements
import com.finaxis.platform.member.application.change.SectionChange
import com.finaxis.platform.member.application.employer.EmployerStore
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.EmployerStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What a pending change relies on outside the values it replaces, and that may have closed since
 * it was proposed: the branch it moves the member to, the language, the employers of new
 * employments and the documents its files replace. It locks nothing; the approval asks again.
 */
@Component
class MemberChangeSurroundings(
    private val rules: MemberDraftRules,
    private val employers: EmployerStore,
    private val replacements: MemberChangeReplacements,
) {
    /** The requirement not met, if any; the code of everything else is added to [blocked]. */
    fun problems(
        member: MemberRecord,
        payload: MemberChangePayload,
        files: List<MemberDocument>,
        blocked: MutableList<String>,
    ): List<ApplicationProblem> {
        val organisationId = member.organisationId
        blockable(blocked) { replacements.superseded(member, files, payload) }
        val language = payload.language?.after
        if (language != null &&
            blockable(blocked) { rules.offersLanguage(organisationId, language) } == false
        ) {
            blocked += MemberErrors.LANGUAGE_NOT_SUPPORTED
        }
        if (payload.employments?.let { needsClosedEmployer(organisationId, it) } == true) {
            blocked += MemberErrors.EMPLOYMENT_EMPLOYER_UNAVAILABLE
        }
        val branch = payload.homeBranch?.after
        val closed = branch != null && !rules.isActiveBranch(organisationId, branch)
        return listOf(ApplicationProblem(ApplicationRequirement.HOME_BRANCH_ACTIVE))
            .filter { closed }
    }

    /** An inactive employer still takes an employment that is amended and not lengthened. */
    private fun needsClosedEmployer(
        organisationId: UUID,
        change: SectionChange<List<EmploymentValues>>,
    ): Boolean {
        val added = change.after - change.before.toSet()
        if (added.isEmpty()) return false
        val ending = (change.before - change.after.toSet()).map(::periodOf)
        val found = employers.describe(organisationId, added.map { it.employerId }.toSet())
        return added.any { new ->
            when (found[new.employerId]?.status) {
                EmployerStatus.ACTIVE -> false
                EmployerStatus.INACTIVE -> ending.none { it.amendedBy(periodOf(new)) }
                else -> true
            }
        }
    }

    private fun periodOf(employment: EmploymentValues) =
        EmploymentPeriod(employment.employerId, employment.fromDate, employment.toDate)
}

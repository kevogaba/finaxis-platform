package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.application.MemberDraftRules
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.change.EmploymentValues
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberChangeReplacements
import com.finaxis.platform.member.application.change.SectionChange
import com.finaxis.platform.member.application.employer.Employer
import com.finaxis.platform.member.application.employer.EmployerStore
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.EmployerStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.LocalDate
import kotlin.test.assertEquals

class MemberChangeSurroundingsTests {
    private val organisation = uuidV7()
    private val branch = uuidV7()
    private val member = mock<MemberRecord> { on { organisationId } doReturn organisation }
    private val rules = mock<MemberDraftRules>()
    private val employers = mock<EmployerStore>()
    private val replacements = mock<MemberChangeReplacements>()
    private val surroundings = MemberChangeSurroundings(rules, employers, replacements)

    private val held = EmploymentValues(uuidV7(), "PAY-1", LocalDate.EPOCH, null)

    @Test
    fun `a move needs the branch it goes to active`() {
        val move = MemberChangePayload(homeBranch = SectionChange(uuidV7(), branch))
        whenever(rules.isActiveBranch(organisation, branch)).thenReturn(true, false)

        assertEquals(Answer(), answer(move))
        assertEquals(
            Answer(listOf(ApplicationProblem(ApplicationRequirement.HOME_BRANCH_ACTIVE))),
            answer(move),
        )
    }

    @Test
    fun `a language the market dropped since blocks the change`() {
        val change = MemberChangePayload(language = SectionChange("en", "sw"))
        whenever(rules.offersLanguage(organisation, "sw")).thenReturn(true, false)

        assertEquals(Answer(), answer(change))
        assertEquals(blockedBy(MemberErrors.LANGUAGE_NOT_SUPPORTED), answer(change))
    }

    @Test
    fun `a new employment needs an active employer`() {
        val change = MemberChangePayload(employments = SectionChange(emptyList(), listOf(held)))

        employerIs(EmployerStatus.ACTIVE)
        assertEquals(Answer(), answer(change))
        employerIs(EmployerStatus.INACTIVE)
        assertEquals(blockedBy(MemberErrors.EMPLOYMENT_EMPLOYER_UNAVAILABLE), answer(change))
    }

    @Test
    fun `an inactive employer still lets an employment end`() {
        employerIs(EmployerStatus.INACTIVE)
        val ended = held.copy(toDate = LocalDate.EPOCH.plusYears(1))

        assertEquals(
            Answer(),
            answer(MemberChangePayload(employments = SectionChange(listOf(held), listOf(ended)))),
        )
        assertEquals(
            blockedBy(MemberErrors.EMPLOYMENT_EMPLOYER_UNAVAILABLE),
            answer(MemberChangePayload(employments = SectionChange(listOf(ended), listOf(held)))),
        )
    }

    @Test
    fun `a file that replaces a document no longer current blocks the change`() {
        whenever(replacements.superseded(any(), any(), any()))
            .thenThrow(ConflictException(MemberErrors.CHANGE_STALE, "No longer current."))

        assertEquals(blockedBy(MemberErrors.CHANGE_STALE), answer(MemberChangePayload()))
    }

    private fun employerIs(status: EmployerStatus) {
        val employer = mock<Employer>()
        whenever(employer.status).thenReturn(status)
        whenever(employers.describe(any(), any())).thenReturn(mapOf(held.employerId to employer))
    }

    private fun answer(payload: MemberChangePayload): Answer {
        val blocked = mutableListOf<String>()
        val problems = surroundings.problems(member, payload, emptyList(), blocked)
        return Answer(problems, blocked)
    }

    private fun blockedBy(code: String) = Answer(blockedBy = listOf(code))

    private data class Answer(
        val problems: List<ApplicationProblem> = emptyList(),
        val blockedBy: List<String> = emptyList(),
    )
}

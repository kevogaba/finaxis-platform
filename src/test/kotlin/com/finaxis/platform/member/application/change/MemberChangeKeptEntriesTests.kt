package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.application.MemberEmployment
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberEmploymentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MemberChangeKeptEntriesTests {
    private val organisation = uuidV7()
    private val memberId = uuidV7()
    private val member =
        mock<MemberRecord> {
            on { organisationId } doReturn organisation
            on { id } doReturn memberId
        }
    private val employer = uuidV7()
    private val first = employment("PAY-12345")
    private val second = employment("PAY-67890")
    private val store =
        mock<MemberEmploymentStore> {
            on { current(organisation, memberId) } doReturn listOf(first, second)
        }
    private val held = mock<MemberHeldSections> { on { employments } doReturn store }
    private val entries = MemberChangeKeptEntries(held)

    @Test
    fun `a payroll number left out stays as it is held`() {
        val ended = input(null).copy(toDate = LocalDate.EPOCH.plusYears(1))

        assertEquals(
            listOf(ended.copy(payrollNumber = "PAY-12345")),
            resolved(AmendedEmployment(first.id, ended, removesPayrollNumber = false)),
        )
    }

    @Test
    fun `a stated payroll number replaces the held one, removal asked for or not`() {
        listOf(false, true).forEach { removes ->
            assertEquals(
                listOf(input("PAY-99999")),
                resolved(AmendedEmployment(first.id, input("PAY-99999"), removes)),
            )
        }
    }

    @Test
    fun `a held payroll number is taken off when that is asked`() {
        assertEquals(
            listOf(input(null)),
            resolved(AmendedEmployment(first.id, input(null), removesPayrollNumber = true)),
        )
    }

    @Test
    fun `another employer does not inherit the payroll number`() {
        val moved = input(null).copy(employerId = uuidV7())

        assertEquals(
            listOf(moved),
            resolved(AmendedEmployment(first.id, moved, removesPayrollNumber = false)),
        )
    }

    @Test
    fun `an employment that is kept follows the amended one`() {
        assertEquals(
            listOf(input(null), input("PAY-67890")),
            resolved(
                AmendedEmployment(first.id, input(null), removesPayrollNumber = true),
                kept = listOf(second.id),
            ),
        )
    }

    @Test
    fun `an employment the member does not hold, or named twice, is refused by its position`() {
        val amended = AmendedEmployment(first.id, input(null), removesPayrollNumber = false)

        listOf(amended.copy(id = uuidV7()), amended).forEach { other ->
            val refusal =
                assertFailsWith<InvalidOperationException> { resolved(amended, other) }

            assertEquals(MemberErrors.KEPT_ENTRY_UNKNOWN, refusal.code)
            assertEquals("amended_employments[1]", refusal.field)
        }
    }

    @Test
    fun `an employment that is amended cannot be kept as well`() {
        val amended = AmendedEmployment(first.id, input(null), removesPayrollNumber = false)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                resolved(amended, kept = listOf(first.id))
            }

        assertEquals("kept_employment_ids[0]", refusal.field)
    }

    private fun resolved(
        vararg amended: AmendedEmployment,
        kept: List<UUID>? = null,
    ) = entries
        .resolve(
            member,
            MemberChangeProposal(
                kept = KeptEntries(employments = kept, amendedEmployments = amended.toList()),
            ),
        ).employments

    private fun input(payrollNumber: String?) =
        MemberEmploymentInput(employer, payrollNumber, LocalDate.EPOCH, null)

    private fun employment(payrollNumber: String) =
        MemberEmployment(
            id = uuidV7(),
            employerId = employer,
            employerCode = "TSC",
            employerName = "Teachers",
            payrollNumber = payrollNumber,
            fromDate = LocalDate.EPOCH,
            toDate = null,
        )
}

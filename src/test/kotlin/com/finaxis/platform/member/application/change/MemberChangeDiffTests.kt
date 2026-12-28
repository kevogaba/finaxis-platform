package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.maskAllButTail
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MemberChangeDiffTests {
    private val old = IdentifierValues(IdentifierType.NATIONAL_ID, "1990010112345", null)
    private val new = old.copy(value = "1990010912345")

    private val payload =
        MemberChangePayload(
            identifiers = SectionChange(listOf(old), listOf(new)),
            relatedParties =
                SectionChange(
                    listOf(kin("Neema", "0712000111")),
                    listOf(kin("Neema", "0712000111"), kin("Neema", "0712000111")),
                ),
            employments =
                SectionChange(
                    emptyList(),
                    listOf(EmploymentValues(uuidV7(), "PAY-12345", LocalDate.EPOCH, null)),
                ),
        )

    @Test
    fun `values that mask alike still show as changed`() {
        val diff = payload.diff(ChangeMask.ALL, ChangeMask.ALL).identifiers!!

        assertEquals(
            diff.before
                .single()
                .values.value,
            diff.after
                .single()
                .values.value,
        )
        assertTrue(diff.before.single().changed)
        assertTrue(diff.after.single().changed)
        assertEquals(listOf("national_id.value"), diff.changedFields)
        assertNotEquals(
            old.value,
            diff.before
                .single()
                .values.value,
        )
    }

    @Test
    fun `an unmasked side shows the whole value and the other stays masked`() {
        val diff = payload.diff(ChangeMask.ALL, ChangeMask.NONE)

        assertEquals(
            new.value,
            diff.identifiers!!
                .after
                .single()
                .values.value,
        )
        assertNotEquals(
            old.value,
            diff.identifiers.before
                .single()
                .values.value,
        )
        assertEquals(
            "PAY-12345",
            diff.employments!!
                .after
                .single()
                .values.payrollNumber,
        )
        assertNotEquals(
            "0712000111",
            diff.relatedParties!!
                .before
                .single()
                .values.contact,
        )
    }

    @Test
    fun `a payroll number the record already held stays masked for its proposer`() {
        val shown = employmentChange.diff(ChangeMask.ALL, ChangeMask.NONE).employments!!

        assertEquals(listOf(MASKED), shown.before.map { it.values.payrollNumber })
        assertEquals(listOf(MASKED, "PAY-99999"), shown.after.map { it.values.payrollNumber })
        assertEquals(listOf(true, true), shown.after.map { it.changed })
    }

    @Test
    fun `a payroll number shown on the old side is shown on the new one`() {
        val export = ChangeMask(own = false, relatives = true)
        val shown = employmentChange.diff(export, export).employments!!

        assertEquals(listOf(HELD), shown.before.map { it.values.payrollNumber })
        assertEquals(listOf(HELD, "PAY-99999"), shown.after.map { it.values.payrollNumber })
    }

    @Test
    fun `a second identical entry counts as new`() {
        val diff = payload.diff(ChangeMask.ALL, ChangeMask.ALL).relatedParties!!

        assertEquals(listOf(false, true), diff.after.map { it.changed })
        assertEquals(listOf(false), diff.before.map { it.changed })
    }

    /** The held employment ends, keeping its number, and one with a new number is added. */
    private val employmentChange: MemberChangePayload
        get() {
            val held = EmploymentValues(uuidV7(), HELD, LocalDate.EPOCH, null)
            return MemberChangePayload(
                employments =
                    SectionChange(
                        listOf(held),
                        listOf(
                            held.copy(toDate = LocalDate.EPOCH.plusYears(1)),
                            held.copy(employerId = uuidV7(), payrollNumber = "PAY-99999"),
                        ),
                    ),
            )
        }

    private fun kin(
        name: String,
        contact: String,
    ) = RelatedParty(
        kind = RelationKind.NEXT_OF_KIN,
        fullName = name,
        relationship = "Sister",
        contact = contact,
    )

    private companion object {
        const val HELD = "PAY-12345"
        val MASKED = maskAllButTail(HELD)
    }
}

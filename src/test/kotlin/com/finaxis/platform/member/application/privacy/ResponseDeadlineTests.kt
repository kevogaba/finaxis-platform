package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResponseDeadlineTests {
    private val today = LocalDate.parse("2027-03-10")

    private fun deadline(
        businessDate: LocalDate? = today,
        answer: () -> PolicySnapshot,
    ) = ResponseDeadline(
        object : MemberBusinessDateLookup {
            override fun currentBusinessDate(organisationId: UUID) = businessDate

            override fun lockCurrentBusinessDate(organisationId: UUID) = today
        },
        object : RegulatoryPolicy {
            override fun forTenant(
                organisationId: UUID,
                businessDate: LocalDate,
            ) = answer()

            override fun forPack(
                packCode: String,
                date: LocalDate,
            ) = answer()
        },
    )

    private fun snapshot(days: Long?) =
        PolicySnapshot(
            uuidV7(),
            uuidV7(),
            1,
            today,
            listOfNotNull(
                days?.let { RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS to it },
            ).toMap(),
        )

    @Test
    fun `the pack's period counts from the receipt`() {
        val received = LocalDate.parse("2027-03-01")

        assertEquals(
            LocalDate.parse("2027-03-22"),
            deadline { snapshot(21) }.dueOn(uuidV7(), received),
        )
    }

    @Test
    fun `no value and no binding give no deadline, and another refusal fails`() {
        assertNull(deadline { snapshot(null) }.dueOn(uuidV7(), today))
        assertNull(
            deadline { throw RegulatoryPolicyErrors.bindingMissing }.dueOn(uuidV7(), today),
        )
        assertFailsWith<ConflictException> {
            deadline { throw RegulatoryPolicyErrors.packVersionMissing }.dueOn(uuidV7(), today)
        }
    }

    @Test
    fun `a withdrawal's case is dated whatever the policy answers`() {
        listOf(
            RegulatoryPolicyErrors.packVersionMissing,
            RegulatoryPolicyErrors.contentMismatch,
            RegulatoryPolicyErrors.bindingMissing,
        ).forEach { refusal ->
            val dates = deadline { throw refusal }.forWithdrawal(uuidV7())
            assertEquals(today, dates.receivedOn)
            assertNull(dates.dueOn)
        }
        assertEquals(today.plusDays(21), deadline { snapshot(21) }.forWithdrawal(uuidV7()).dueOn)
    }

    @Test
    fun `a withdrawal without a business date is received on the calendar date`() {
        val before = LocalDate.now(ZoneOffset.UTC)
        val received = deadline(null) { snapshot(null) }.forWithdrawal(uuidV7()).receivedOn

        assertTrue(received == before || received == before.plusDays(1))
        assertFailsWith<ConflictException> {
            deadline(null) { snapshot(21) }.dueOn(uuidV7(), today)
        }
    }
}

package com.finaxis.platform.member.domain

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class ErasureRuleTests {
    private val today = LocalDate.parse("2030-03-01")

    private fun refusal(
        status: MemberStatus,
        exitedOn: LocalDate? = null,
        retentionYears: Int? = 7,
        erased: Boolean = false,
    ) = ErasureRule.refusal(ErasureSubject(status, exitedOn, erased), retentionYears, today)

    @Test
    fun `an applicant who was never admitted and is not under consideration may be erased`() {
        listOf(MemberStatus.DRAFT, MemberStatus.REJECTED, MemberStatus.WITHDRAWN).forEach {
            assertEquals(null, refusal(it, retentionYears = null), it.name)
        }
    }

    @Test
    fun `a current member and an application in progress are refused`() {
        listOf(
            MemberStatus.ACTIVE,
            MemberStatus.DORMANT,
            MemberStatus.SUSPENDED,
            MemberStatus.EXITING,
        ).forEach { assertEquals(ErasureRefusal.CURRENT_MEMBER, refusal(it), it.name) }
        listOf(MemberStatus.SUBMITTED, MemberStatus.UNDER_REVIEW, MemberStatus.APPROVED)
            .forEach { assertEquals(ErasureRefusal.APPLICATION_IN_PROGRESS, refusal(it), it.name) }
    }

    @Test
    fun `a former member waits out the retention period, and no period refuses`() {
        val exited = MemberStatus.EXITED
        assertEquals(
            ErasureRefusal.RETENTION_NOT_CONFIGURED,
            refusal(exited, today.minusYears(20), retentionYears = null),
        )
        assertEquals(
            ErasureRefusal.RETENTION_NOT_ELAPSED,
            refusal(exited, today.minusYears(7).plusDays(1)),
        )
        assertEquals(null, refusal(exited, today.minusYears(7)))
    }

    @Test
    fun `an erased member is not erased again`() {
        assertEquals(ErasureRefusal.ALREADY_ERASED, refusal(MemberStatus.DRAFT, erased = true))
    }
}

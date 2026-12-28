package com.finaxis.platform.member.application.dormancy

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.MemberActivity
import com.finaxis.platform.member.application.policy.DatedSocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.policy.SocietyPolicyValues
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** When [MemberDormancyClock] says nobody, and whom, can be dormant. */
class MemberDormancyClockTests {
    private val organisation = uuidV7()

    @Test
    fun `with no product, or none that runs for the tenant, there is no rule`() {
        assertNull(clock().rule(organisation, TODAY))
        assertNull(clock(product(null)).rule(organisation, TODAY))
    }

    @Test
    fun `by-laws that state no period, or none in force, make no rule`() {
        val product = product(TODAY.minusYears(5))
        listOf(SocietyPolicyErrors.VERSION_MISSING, SocietyPolicyErrors.PARAMETER_MISSING)
            .forEach { assertNull(clock(product, refusal = it).rule(organisation, TODAY)) }
        assertFailsWith<ConflictException> {
            clock(product, refusal = "member.other").rule(organisation, TODAY)
        }
    }

    @Test
    fun `the latest history start must be a whole period old`() {
        val old = product(TODAY.minusYears(5))
        assertNull(clock(old, product(TODAY.minusMonths(12).plusDays(1))).rule(organisation, TODAY))
        assertEquals(
            TODAY.minusMonths(12),
            clock(old, product(TODAY.minusMonths(12)), product(null))
                .rule(organisation, TODAY)
                ?.historyFrom,
        )
    }

    @Test
    fun `a member is due a whole period after the latest of everything known of them`() {
        val quiet = uuidV7()
        val new = uuidV7()
        val used = uuidV7()
        val reactivated = uuidV7()
        val elsewhere = uuidV7()
        val boundary = TODAY.minusMonths(12)
        val clock =
            clock(
                product(TODAY.minusYears(5), mapOf(used to boundary.plusDays(1))),
                product(TODAY.minusYears(4), mapOf(elsewhere to boundary)),
                active = mapOf(reactivated to boundary.plusDays(1)),
            )
        val candidates =
            listOf(quiet, used, reactivated, elsewhere)
                .map { DormancyCandidate(it, TODAY.minusYears(3)) } +
                DormancyCandidate(new, boundary.plusDays(1))

        val due = clock.due(checkNotNull(clock.rule(organisation, TODAY)), candidates)

        assertEquals(listOf(quiet, elsewhere), due)
    }

    private fun product(
        covers: LocalDate?,
        used: Map<UUID, LocalDate> = emptyMap(),
    ) = object : MemberActivity {
        override fun coversFrom(organisationId: UUID): LocalDate? = covers

        override fun lastActivity(
            organisationId: UUID,
            memberIds: Set<UUID>,
        ): Map<UUID, LocalDate> = used.filterKeys { it in memberIds }
    }

    private fun clock(
        vararg providers: MemberActivity,
        refusal: String? = null,
        active: Map<UUID, LocalDate> = emptyMap(),
    ): MemberDormancyClock {
        val policy =
            object : SocietyPolicy {
                override fun forTenant(
                    organisationId: UUID,
                    date: LocalDate,
                ): SocietyPolicySnapshot {
                    refusal?.let { throw ConflictException(code = it, safeDetail = it) }
                    return SocietyPolicySnapshot(
                        uuidV7(),
                        1,
                        SocietyPolicyValues(null, null, 12, null, null),
                    )
                }

                override fun version(
                    organisationId: UUID,
                    policyVersionId: UUID,
                ): SocietyPolicySnapshot = forTenant(organisationId, TODAY)

                override fun minimumMonthlyDeposits(
                    organisationId: UUID,
                    until: LocalDate,
                ): List<DatedSocietyMoney> = error("Dormancy asks for no deposit.")
            }
        val store =
            object : MemberDormancyStore {
                override fun activeMembers(
                    organisationId: UUID,
                    after: UUID?,
                    limit: Int,
                ): List<DormancyCandidate> = emptyList()

                override fun lastBecameActive(
                    organisationId: UUID,
                    memberIds: Set<UUID>,
                ): Map<UUID, LocalDate> = active.filterKeys { it in memberIds }
            }
        return MemberDormancyClock(providers.toList(), policy, store)
    }

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2045, 6, 15)
    }
}

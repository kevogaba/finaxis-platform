package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A by-law may be stricter than its market's law, never looser (ADR 0062 P13). */
class BylawLegalLimitsTests {
    private val date = LocalDate.parse("2027-03-10")
    private val notice = limit(BylawParameterKey.EXIT_NOTICE_DAYS, BylawLimitKind.MAXIMUM, 60)
    private val dormancy = limit(BylawParameterKey.DORMANCY_MONTHS, BylawLimitKind.MINIMUM, 12)

    @Test
    fun `the limits are the ones the pack states`() {
        assertEquals(
            listOf(notice, dormancy),
            limits {
                snapshot(
                    RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS to 60L,
                    RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS to 12L,
                )
            },
        )
        assertEquals(
            listOf(dormancy),
            limits { snapshot(RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS to 12L) },
        )
    }

    @Test
    fun `the months to pay the minimum shares may be fewer than the law's, never more`() {
        val buildup = limit(BylawParameterKey.SHARE_BUILDUP_MONTHS, BylawLimitKind.MAXIMUM, 24)
        val stated = limits { snapshot(RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS to 24L) }

        assertEquals(listOf(buildup), stated)
        assertEquals(
            listOf(BylawLimitBreach(25, buildup)),
            stated.breachedBy(mapOf(BylawParameterKey.SHARE_BUILDUP_MONTHS to 25)),
        )
        assertEquals(
            emptyList(),
            stated.breachedBy(mapOf(BylawParameterKey.SHARE_BUILDUP_MONTHS to 24)),
        )
    }

    @Test
    fun `no value, version or binding is no limit, and another refusal fails`() {
        assertEquals(emptyList(), limits { snapshot() })
        listOf(RegulatoryPolicyErrors.bindingMissing, RegulatoryPolicyErrors.packVersionMissing)
            .forEach { refusal -> assertEquals(emptyList(), limits { throw refusal }) }
        assertFailsWith<ConflictException> {
            limits { throw RegulatoryPolicyErrors.contentMismatch }
        }
    }

    @Test
    fun `an equal or stricter value stands, and a looser one gives way to the limit`() {
        val both = listOf(notice, dormancy)
        val strict = values(notice = 60, dormancy = 24)
        assertEquals(emptyList(), both.breachedBy(strict))
        assertEquals(strict, both.appliedTo(strict))

        val loose = values(notice = 61, dormancy = 11)
        assertEquals(
            listOf(BylawLimitBreach(61, notice), BylawLimitBreach(11, dormancy)),
            both.breachedBy(loose),
        )
        assertEquals(values(notice = 60, dormancy = 12), both.appliedTo(loose))
    }

    @Test
    fun `a value the by-laws do not state is neither judged nor invented`() {
        val stated = mapOf<BylawParameterKey, Any>(BylawParameterKey.DORMANCY_MONTHS to 24)

        assertEquals(emptyList(), listOf(notice).breachedBy(stated))
        assertEquals(stated, listOf(notice).appliedTo(stated))
    }

    private fun values(
        notice: Int,
        dormancy: Int,
    ): Map<BylawParameterKey, Any> =
        mapOf(
            BylawParameterKey.EXIT_NOTICE_DAYS to notice,
            BylawParameterKey.DORMANCY_MONTHS to dormancy,
        )

    private fun limit(
        key: BylawParameterKey,
        kind: BylawLimitKind,
        value: Int,
    ) = BylawLegalLimit(key, kind, value)

    private fun snapshot(vararg values: Pair<String, Any>) =
        PolicySnapshot(uuidV7(), uuidV7(), 1, date, mapOf(*values))

    private fun limits(answer: () -> PolicySnapshot): List<BylawLegalLimit> =
        BylawLegalLimits(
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
        ).on(uuidV7(), date)
}

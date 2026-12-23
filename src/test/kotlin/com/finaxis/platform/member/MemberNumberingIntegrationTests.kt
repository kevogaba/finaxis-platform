package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.member.MemberSchemaFixture.Row
import com.finaxis.platform.member.application.MemberNumberAllocator
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Member numbers on PostgreSQL (#532, ADR 0062 D2, D3, P7). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberNumberingIntegrationTests(
    private val dsl: DSLContext,
    private val allocator: MemberNumberAllocator,
    private val settings: OrganisationSettingsStore,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)
    private val fixture = MemberSchemaFixture(dsl)

    @Test
    fun `allocating outside a transaction is refused`() {
        val organisationId = fixture.organisation()

        assertFailsWith<IllegalTransactionStateException> {
            allocator.allocate(organisationId, fixture.branch(organisationId))
        }
    }

    @Test
    fun `concurrent admissions take gapless numbers`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)
        val executor = Executors.newFixedThreadPool(THREADS)

        val numbers =
            try {
                (1..ADMISSIONS)
                    .map {
                        CompletableFuture.supplyAsync(
                            { admit(organisationId, branchId) },
                            executor,
                        )
                    }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                executor.shutdown()
            }

        assertEquals((1..ADMISSIONS).map { it.toString().padStart(6, '0') }, numbers.sorted())
    }

    @Test
    fun `a rolled back admission hands its number back`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)

        transactions.execute { status ->
            assertEquals("000001", allocator.allocate(organisationId, branchId))
            status.setRollbackOnly()
        }

        assertEquals("000001", admit(organisationId, branchId))
    }

    @Test
    fun `tenants are numbered independently in their own format`() {
        val first = fixture.organisation()
        val second = fixture.organisation()
        val firstBranch = fixture.branch(first, "NRB-01")
        val secondBranch = fixture.branch(second)
        configure(
            first,
            "member_number_prefix" to "M/",
            "member_number_padding" to "3",
            "member_number_includes_branch_code" to "true",
        )

        assertEquals("M/NRB-01-001", admit(first, firstBranch))
        assertEquals("000001", admit(second, secondBranch))
        assertEquals("M/NRB-01-002", admit(first, firstBranch))
    }

    @Test
    fun `a legacy number ahead of the counter moves it past`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)

        import(organisationId, branchId, "000041")

        assertEquals("000042", admit(organisationId, branchId))
    }

    @Test
    fun `a legacy number that does not parse moves nothing and a taken number is skipped`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)
        import(organisationId, branchId, "OLD-900")
        assertEquals("000001", admit(organisationId, branchId))

        // Inserted without reserving, so only the taken-number check can avoid it.
        fixture.member(organisationId, branchId, Row(number = "000002"))

        assertEquals("000003", admit(organisationId, branchId))
    }

    @Test
    fun `a legacy number that would use up the counter is refused`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)
        configure(organisationId, "member_number_padding" to "12")

        assertFailsWith<InvalidOperationException> {
            import(organisationId, branchId, "999999999999")
        }
        assertEquals("000000000001", admit(organisationId, branchId))
        assertEquals(999_999_999_998L, import(organisationId, branchId, "999999999998"))
        assertEquals("999999999999", admit(organisationId, branchId))
    }

    @Test
    fun `admissions and legacy imports run together without colliding`() {
        val organisationId = fixture.organisation()
        val branchId = fixture.branch(organisationId)
        val legacy = LEGACY_NUMBER
        val executor = Executors.newFixedThreadPool(THREADS)

        val admitted =
            try {
                val admissions =
                    (1..ADMISSIONS).map {
                        CompletableFuture.supplyAsync(
                            { admit(organisationId, branchId) },
                            executor,
                        )
                    }
                // One import: two, out of order, could rightly collide with an admission between.
                val imported =
                    CompletableFuture.supplyAsync(
                        { import(organisationId, branchId, legacy) },
                        executor,
                    )
                imported.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                admissions.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                executor.shutdown()
            }

        assertEquals(ADMISSIONS, (admitted.toSet() - legacy).size)
        assertTrue(admit(organisationId, branchId) > legacy)
    }

    @Test
    fun `advanceTo never moves backwards and creates a missing counter`() {
        val organisationId = fixture.organisation()

        advance(organisationId, 10)
        advance(organisationId, 3)

        assertEquals(10L, counter(organisationId))
        advance(organisationId, 12)
        assertEquals(12L, counter(organisationId))
    }

    private fun advance(
        organisationId: UUID,
        atLeast: Long,
    ) {
        transactions.execute {
            ReferenceSequences.advanceTo(
                dsl,
                organisationId,
                ReferenceSequences.SACCO_MEMBER,
                atLeast,
                OffsetDateTime.now(),
            )
        }
    }

    private fun counter(organisationId: UUID): Long? =
        dsl
            .select(REFERENCE_SEQUENCE.NEXT_VALUE)
            .from(REFERENCE_SEQUENCE)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
            .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq(ReferenceSequences.SACCO_MEMBER))
            .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE)

    private fun admit(
        organisationId: UUID,
        branchId: UUID,
    ): String =
        transactions.execute {
            allocator.allocate(organisationId, branchId).also { number ->
                fixture.member(organisationId, branchId, Row(number))
            }
        }

    private fun import(
        organisationId: UUID,
        branchId: UUID,
        number: String,
    ): Long? =
        transactions.execute {
            val read = allocator.reserveLegacy(organisationId, branchId, number)
            fixture.member(organisationId, branchId, Row(number))
            read
        }

    private fun configure(
        organisationId: UUID,
        vararg values: Pair<String, String>,
    ) {
        transactions.execute {
            settings.updateSettings(organisationId, values.toMap(), uuidV7())
        }
    }

    private companion object {
        const val THREADS = 8
        const val ADMISSIONS = 24
        const val TIMEOUT_SECONDS = 60L
        const val LEGACY_NUMBER = "000500"
    }
}

package com.finaxis.platform.common.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * [UuidLockOrder] sorts ids exactly as PostgreSQL's `ORDER BY id` does (PST-19, #398).
 *
 * The set is chosen to expose the difference between `UUID.compareTo` (signed 64-bit halves) and
 * PostgreSQL's unsigned bytewise `uuid` order: ids with the top bit of the most significant half
 * set and clear, ids that differ only in a least significant half whose top bit differs, the
 * extremes, and ordinary UUIDv7 ids, which both orders agree on. The test first proves the set
 * does tell the orders apart, so it cannot pass vacuously.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class UuidLockOrderIntegrationTests(
    private val dsl: DSLContext,
) {
    @Test
    fun `the lock order is PostgreSQL's uuid order, not java's signed one`() {
        val ids =
            listOf(
                "ffffffff-ffff-ffff-ffff-ffffffffffff",
                "80000000-0000-0000-0000-000000000000",
                "7fffffff-ffff-ffff-ffff-ffffffffffff",
                "00000000-0000-0000-8000-000000000000",
                "00000000-0000-0000-7fff-ffffffffffff",
                "00000000-0000-0000-0000-000000000000",
                "c0000000-0000-0000-0000-000000000001",
                "40000000-0000-0000-ffff-ffffffffffff",
            ).map(UUID::fromString) + List(4) { uuidV7() }
        val postgres =
            dsl
                .fetch("select id from unnest(?::uuid[]) as t(id) order by id", ids.toTypedArray())
                .map { it.get(0, UUID::class.java) }

        assertNotEquals(postgres, ids.sorted(), "the set must tell the two orders apart")
        assertEquals(postgres, UuidLockOrder.sorted(ids.shuffled()))
        assertEquals(postgres, UuidLockOrder.sorted(ids + ids), "duplicates are taken once")
    }
}

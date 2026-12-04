package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuild
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The rebuild evidence row is written only inside the rebuild's transaction (#387): on an
 * autocommit connection it would outlive a rebuild that rolled back.
 */
class JooqDailyBalanceRebuildLogTests {
    @Test
    fun `recording evidence outside a transaction is refused before any statement`() {
        val dsl: DSLContext = mock()

        val log = JooqDailyBalanceRebuildLog(dsl)

        val failure = assertFailsWith<IllegalStateException> { log.record(REBUILD) }

        assertTrue(failure.message!!.startsWith("Recording a daily-balance rebuild"))
        verifyNoInteractions(dsl)
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 8, 10)
        val REBUILD =
            DailyBalanceRebuild(
                organisationId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
                accountId = UUID.fromString("33333333-3333-3333-3333-333333333333"),
                branchId = null,
                fromDate = DAY,
                reason = "repairing drift",
                seriesRebuilt = 1,
                builtForBusinessDate = DAY,
                actorId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
                rebuiltAt = Instant.parse("2026-08-10T09:00:00Z"),
            )
    }
}

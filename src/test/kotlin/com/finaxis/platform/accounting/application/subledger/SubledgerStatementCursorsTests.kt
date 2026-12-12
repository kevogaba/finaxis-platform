package com.finaxis.platform.accounting.application.subledger

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.application.reporting.LedgerPageCursors
import com.finaxis.platform.accounting.config.LedgerCursorProperties
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A statement page token is bound to the actor it was issued to (ADR 0051 decision 11): resumed by
 * another actor it is refused with the statement walk's invalid-cursor code, as the general
 * ledger's cursor refuses a foreign actor.
 */
class SubledgerStatementCursorsTests {
    private val cursors =
        SubledgerStatementCursors(
            LedgerPageCursors(
                LedgerCursorProperties("statement-actor-test-secret-0123456789"),
                Clock.systemUTC(),
            ),
        )
    private val actorA = UUID.randomUUID()
    private val actorB = UUID.randomUUID()
    private val scope =
        SubledgerStatementScope(
            actorId = actorA,
            position =
                SubledgerPosition(
                    organisationId = UUID.randomUUID(),
                    ownerModule = "savings",
                    kind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                    reference = "acc|1",
                ),
            branchId = null,
            fromDate = LocalDate.of(2027, 1, 1),
            toDate = LocalDate.of(2027, 1, 31),
        )
    private val resume =
        SubledgerStatementResume(
            after = SubledgerStatementCursor(LocalDate.of(2027, 1, 5), UUID.randomUUID()),
            runningBalance = BigDecimal("-12.50"),
            recordedThrough = "100:110:100,105",
        )

    @Test
    fun `a token resumes for the actor it was issued to`() {
        val opened = cursors.open(cursors.seal(scope, resume), scope)

        assertEquals(resume.after.movementId, opened.after.movementId)
        assertEquals(0, resume.runningBalance.compareTo(opened.runningBalance))
    }

    @Test
    fun `a token issued to one actor is refused for another`() {
        val token = cursors.seal(scope, resume)

        val refused =
            assertFailsWith<InvalidOperationException> {
                cursors.open(token, scope.copy(actorId = actorB))
            }

        assertEquals(StatementWindowPolicy.CURSOR_INVALID, refused.code)
    }
}

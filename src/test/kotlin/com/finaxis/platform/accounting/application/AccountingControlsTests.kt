package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.CannotCreateTransactionException
import java.time.Clock
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The best-effort `DENIED` write (#364): whatever stops the audit row from being written, the
 * caller still receives the refusal it is owed, never the audit failure as a 500.
 */
class AccountingControlsTests {
    @Test
    fun `a refusal survives an exhausted pool that cannot open the audit transaction`() {
        // REQUIRES_NEW needs a second connection; with the pool exhausted Spring raises
        // CannotCreateTransactionException, a TransactionException and not a DataAccessException.
        assertRefusalSurvives(CannotCreateTransactionException("no connection"))
    }

    @Test
    fun `a refusal survives a database failure while writing the audit row`() {
        assertRefusalSurvives(DataAccessResourceFailureException("down"))
    }

    @Test
    fun `a reason of exactly the cap passes and one more code point is refused and recorded`() {
        val atCap = "r".repeat(AccountingControls.MAX_REASON_LENGTH)
        controls.requireReason(ATTEMPT, atCap, ::required)
        assertEquals(0, audits.saved.size)

        val refused =
            assertFailsWith<InvalidOperationException> {
                controls.requireReason(ATTEMPT, atCap + "r", ::required)
            }

        assertEquals(PostingErrorCodes.REASON_TOO_LONG, refused.code)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(mapOf("refusalCode" to PostingErrorCodes.REASON_TOO_LONG), denied.metadata)
    }

    @Test
    fun `a caller's own too-long code replaces the generic one`() {
        val refused =
            assertFailsWith<InvalidOperationException> {
                controls.requireReason(
                    ATTEMPT,
                    "r".repeat(AccountingControls.MAX_REASON_LENGTH + 1),
                    ::required,
                    tooLong = { InvalidOperationException(code = "accounting.test_too_long") },
                )
            }

        assertEquals("accounting.test_too_long", refused.code)
        assertEquals(
            mapOf("refusalCode" to "accounting.test_too_long"),
            audits.saved.single().metadata,
        )
    }

    @Test
    fun `boundReason passes null and the cap, and refuses one more with a DENIED row`() {
        controls.boundReason(ATTEMPT, null)
        controls.boundReason(ATTEMPT, " ")
        controls.boundReason(ATTEMPT, "r".repeat(AccountingControls.MAX_REASON_LENGTH))
        assertEquals(0, audits.saved.size)

        val refused =
            assertFailsWith<InvalidOperationException> {
                controls.boundReason(ATTEMPT, "r".repeat(AccountingControls.MAX_REASON_LENGTH + 1))
            }

        assertEquals(PostingErrorCodes.REASON_TOO_LONG, refused.code)
        assertEquals(
            mapOf("refusalCode" to PostingErrorCodes.REASON_TOO_LONG),
            audits.saved.single().metadata,
        )
    }

    @Test
    fun `the cap counts code points, not UTF-16 units`() {
        val emoji = "\uD83D\uDE00"
        controls.requireReason(
            ATTEMPT,
            emoji.repeat(AccountingControls.MAX_REASON_LENGTH),
            ::required,
        )

        val refused =
            assertFailsWith<InvalidOperationException> {
                controls.requireReason(
                    ATTEMPT,
                    emoji.repeat(AccountingControls.MAX_REASON_LENGTH + 1),
                    ::required,
                )
            }
        assertEquals(PostingErrorCodes.REASON_TOO_LONG, refused.code)
    }

    @Test
    fun `a blank reason is refused with the caller's code and requireText takes no cap`() {
        val blank =
            assertFailsWith<InvalidOperationException> {
                controls.requireReason(ATTEMPT, " ", ::required)
            }
        assertEquals("accounting.test_required", blank.code)

        controls.requireText(
            ATTEMPT,
            "t".repeat(AccountingControls.MAX_REASON_LENGTH * 4),
            ::required,
        )
        val missing =
            assertFailsWith<InvalidOperationException> {
                controls.requireText(ATTEMPT, null, ::required)
            }
        assertEquals("accounting.test_required", missing.code)
    }

    @Test
    fun `refuse records its facts beside the code on the DENIED row and rethrows the instance`() {
        val refusal = ForbiddenOperationException(code = "accounting.test_refusal")

        val raised =
            assertFailsWith<ForbiddenOperationException> {
                controls.refuse(
                    ATTEMPT,
                    refusal,
                    mapOf(AccountingAuditCommands.OPERATION_CLASS to "JOURNAL_APPROVE"),
                )
            }

        assertSame(refusal, raised)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(
            mapOf(
                "refusalCode" to "accounting.test_refusal",
                "operationClass" to "JOURNAL_APPROVE",
            ),
            denied.metadata,
        )
    }

    private val audits = RecordingAudits()
    private val controls =
        AccountingControls(
            FakeAccountingPermissionGuard(),
            NoAmbientContext,
            AuditService(audits, Clock.systemUTC()),
        )

    /** Collects the audit rows written. */
    private class RecordingAudits : AuditEventRepository {
        val saved = mutableListOf<AuditEvent>()

        override fun save(event: AuditEvent) {
            saved += event
        }
    }

    private fun required() = InvalidOperationException(code = "accounting.test_required")

    private fun assertRefusalSurvives(auditFailure: RuntimeException) {
        val controls =
            AccountingControls(
                FakeAccountingPermissionGuard(),
                NoAmbientContext,
                AuditService(AuditEventRepository { throw auditFailure }, Clock.systemUTC()),
            )
        val refusal = ForbiddenOperationException(code = "accounting.test_refusal")

        val raised =
            assertFailsWith<ForbiddenOperationException> {
                controls.refuse(ATTEMPT, refusal)
            }

        assertSame(refusal, raised)
        assertEquals("accounting.test_refusal", raised.code)
    }

    private companion object {
        val ATTEMPT =
            ControlAttempt(
                actorId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
                organisationId = UUID.fromString("22222222-2222-2222-2222-222222222222"),
                action = "gl_account.approve",
                resourceType = "GL_ACCOUNT",
                resourceId = UUID.fromString("33333333-3333-3333-3333-333333333333"),
            )
    }
}

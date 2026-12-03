package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditEventRepository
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

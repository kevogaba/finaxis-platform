package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.domain.AuthorityLimitAuditActions
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The HIGH audit rows of the authority limit lifecycle (#508, ADR 0060 O; decision O of the plan):
 * each act has its own typed writer, a row names the subject user for a user limit, and no row
 * holds a value (no amount, currency or date). The writer takes no open metadata map, so a later
 * caller cannot put a value into a row.
 */
class AuthorityLimitAuditTests {
    private val repository = CapturingAuditEventRepository()
    private val audit =
        AuthorityLimitAudit(
            AuditService(
                repository,
                Clock.fixed(Instant.parse("2026-12-18T08:00:00Z"), ZoneOffset.UTC),
            ),
        )
    private val organisation = uuidV7()
    private val actor = uuidV7()
    private val user = uuidV7()
    private val role = uuidV7()

    @Test
    fun `a proposal of a user limit names the user and holds no value`() {
        val limit = limit(AuthoritySubjectType.USER, userId = user)

        audit.proposed(actor, limit)

        val event = repository.events.single()
        assertEquals(user.toString(), event.subjectUserId)
        assertEquals(AuthorityLimitAuditActions.PROPOSE, event.action)
        assertEquals(AuthorityLimitAuditActions.RESOURCE, event.resourceType)
        assertEquals(limit.id.toString(), event.resourceId)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals(AuditSeverity.HIGH, event.severity)
        assertEquals(setOf("status", "subjectType", "operationClass"), event.metadata.keys)
        assertEquals("JOURNAL_APPROVE", event.metadata["operationClass"])
        assertNoValue(event)
    }

    @Test
    fun `a role limit row names no subject user`() {
        audit.approved(actor, limit(AuthoritySubjectType.ROLE), supersededLimitId = null)

        val event = repository.events.single()
        assertNull(event.subjectUserId)
        assertEquals(AuthorityLimitAuditActions.APPROVE, event.action)
        assertEquals(setOf("status", "subjectType", "operationClass"), event.metadata.keys)
        assertNoValue(event)
    }

    @Test
    fun `an approval that supersedes a limit carries its id and nothing else of the act`() {
        val superseded = uuidV7()

        audit.approved(actor, limit(AuthoritySubjectType.ROLE), supersededLimitId = superseded)

        val event = repository.events.single()
        assertEquals(superseded.toString(), event.metadata["supersededLimitId"])
        assertEquals(
            setOf("status", "subjectType", "operationClass", "supersededLimitId"),
            event.metadata.keys,
        )
        assertNoValue(event)
    }

    @Test
    fun `a rejection carries the length of its reason and never the reason`() {
        audit.rejected(actor, limit(AuthoritySubjectType.ROLE), reasonLength = 42)

        val event = repository.events.single()
        assertEquals(AuthorityLimitAuditActions.REJECT, event.action)
        assertEquals(42, event.metadata["reasonLength"])
        assertNull(event.reason)
        assertNoValue(event)
    }

    @Test
    fun `a withdrawal writes a success row for its limit`() {
        val limit = limit(AuthoritySubjectType.ROLE)

        audit.withdrawn(actor, limit)

        val event = repository.events.single()
        assertEquals(AuthorityLimitAuditActions.WITHDRAW, event.action)
        assertEquals(AuditOutcome.SUCCESS, event.outcome)
        assertEquals(limit.id.toString(), event.resourceId)
        assertNoValue(event)
    }

    @Test
    fun `a refusal records a denied HIGH row naming the act and the code, and no value`() {
        val limitId = uuidV7()

        audit.refused(AuthorityLimitAct.REJECT, actor, organisation, limitId, "iam.code")

        val event = repository.events.single()
        assertEquals(AuthorityLimitAuditActions.REJECT, event.action)
        assertEquals(AuditOutcome.DENIED, event.outcome)
        assertEquals(AuditSeverity.HIGH, event.severity)
        assertEquals("iam.code", event.reason)
        assertEquals(organisation.toString(), event.tenantId)
        assertEquals(limitId.toString(), event.resourceId)
        assertNoValue(event)
    }

    @Test
    fun `a refusal before any limit existed has no resource`() {
        audit.refused(AuthorityLimitAct.PROPOSE, actor, organisation, null, "iam.code")

        val event = repository.events.single()
        assertEquals(AuthorityLimitAuditActions.PROPOSE, event.action)
        assertNull(event.resourceId)
    }

    /** Asserts that no amount, currency or date reached any field of the row. */
    private fun assertNoValue(event: AuditEvent) {
        val rendered = listOf(event.metadata, event.before, event.after, event.reason).toString()
        listOf(AMOUNT, CURRENCY, FROM.toString(), "KES").forEach { value ->
            assertFalse(rendered.contains(value), "the audit row holds $value")
        }
    }

    private fun limit(
        subjectType: AuthoritySubjectType,
        userId: UUID? = null,
    ): AuthorityLimit =
        AuthorityLimit(
            id = uuidV7(),
            organisationId = organisation,
            subjectType = subjectType,
            roleId = if (subjectType == AuthoritySubjectType.ROLE) role else null,
            userId = userId,
            operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
            currencyCode = CURRENCY,
            maxAmount = AMOUNT_VALUE,
            effectiveFrom = FROM,
            effectiveTo = null,
            status = AuthorityLimitStatus.PENDING,
            proposedBy = actor,
            proposedAt = Instant.parse("2026-12-18T08:00:00Z"),
            decidedBy = null,
            decidedAt = null,
            decisionReason = null,
            rowVersion = 0,
        )

    private companion object {
        const val CURRENCY = "KES"
        const val AMOUNT = "123.456000"
        val AMOUNT_VALUE = BigDecimal(AMOUNT)
        val FROM: LocalDate = LocalDate.of(2095, 1, 1)
    }
}

private class CapturingAuditEventRepository : AuditEventRepository {
    val events = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        events.add(event)
    }
}

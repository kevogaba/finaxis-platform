package com.finaxis.platform.accounting.application

import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The one builder of accounting audit commands (#366, ADR 0007).
 *
 * `AccountingAuditFreeTextRuleTests` proves nothing else builds one; these prove what the builder
 * itself can and cannot say. The allow-list is pinned as an exact set so that widening it is a
 * visible edit to this file, to the class and to the table in
 * `docs/architecture/audit-logging.md`, never a side effect of adding a key at a call site.
 */
class AccountingAuditCommandsTests {
    @Test
    fun `the allow-list is exactly the documented set`() {
        assertEquals(
            setOf(
                "accountCode",
                "accountId",
                "amendedFromRowVersion",
                "asOfDate",
                "builtForBusinessDate",
                "businessDate",
                "changedFields",
                "effectiveFrom",
                "entryNumber",
                "externalReferenceLength",
                "from",
                "fromDate",
                "journalEntryId",
                "lineCount",
                "nameLength",
                "narrativeLength",
                "parentAccountId",
                "periodEndOverridden",
                "permissionCode",
                "postingDate",
                "postingRuleId",
                "reasonLength",
                "refusalCode",
                "reversalEntryNumber",
                "reversalJournalEntryId",
                "seriesRebuilt",
                "sourceModule",
                "sourceReference",
                "status",
                "to",
                "toleranceSource",
                "versionNumber",
            ),
            AccountingAuditCommands.ALLOWED_FACT_KEYS,
        )
    }

    @Test
    fun `no allowed key names typed text itself`() {
        // The only keys that stand for something a person typed are the length keys.
        val typedText =
            listOf(
                "reason",
                "narrative",
                "externalReference",
                "note",
                "comment",
                "name",
                "description",
            )
        val offenders =
            AccountingAuditCommands.ALLOWED_FACT_KEYS.filter { key ->
                typedText.any { key.equals(it, ignoreCase = true) }
            }

        assertEquals(emptyList(), offenders)
        val lengthKeys = AccountingAuditCommands.ALLOWED_FACT_KEYS.filter { it.endsWith("Length") }
        assertEquals(
            setOf("externalReferenceLength", "nameLength", "narrativeLength", "reasonLength"),
            lengthKeys.toSet(),
        )
    }

    @Test
    fun `a command carries identifiers and facts, and no reason, summary or subject`() {
        val actor = UUID.randomUUID()
        val organisation = UUID.randomUUID()
        val branch = UUID.randomUUID()
        val resource = UUID.randomUUID()

        val command =
            AccountingAuditCommands.success(
                actorId = actor,
                organisationId = organisation,
                branchId = branch,
                action = "journal.approve",
                resourceType = "MANUAL_JOURNAL",
                resourceId = resource,
                severity = AuditSeverity.CRITICAL,
                facts = mapOf(AccountingAuditCommands.LINE_COUNT to 2),
            )

        assertEquals("USER", command.actorType)
        assertEquals(actor.toString(), command.actorId)
        assertEquals(organisation.toString(), command.tenantId)
        assertEquals(branch.toString(), command.branchId)
        assertEquals(resource.toString(), command.resourceId)
        assertEquals(AuditOutcome.SUCCESS, command.outcome)
        assertEquals(AuditSeverity.CRITICAL, command.severity)
        assertEquals(mapOf("lineCount" to 2), command.metadata)
        assertNull(command.reason)
        assertNull(command.before)
        assertNull(command.after)
        assertNull(command.subjectUserId)
    }

    @Test
    fun `a system command is attributed to the system actor and keeps every other rule`() {
        val organisation = UUID.randomUUID()
        val resource = UUID.randomUUID()

        val command =
            AccountingAuditCommands.system(
                organisationId = organisation,
                action = "reconciliation.tolerance_match",
                resourceType = "CONTROL_ACCOUNT_RECONCILIATION_RUN",
                resourceId = resource,
                severity = AuditSeverity.HIGH,
                facts = mapOf(AccountingAuditCommands.TOLERANCE_SOURCE to "CONFIGURED"),
            )

        assertEquals("SYSTEM", command.actorType)
        assertEquals(SystemActor.ID.toString(), command.actorId)
        assertEquals(organisation.toString(), command.tenantId)
        assertEquals(AuditOutcome.SUCCESS, command.outcome)
        assertEquals(mapOf("toleranceSource" to "CONFIGURED"), command.metadata)
        assertNull(command.reason)
        assertNull(command.before)
        assertNull(command.after)
        assertFailsWith<IllegalArgumentException> {
            AccountingAuditCommands.system(
                organisationId = organisation,
                action = "reconciliation.tolerance_match",
                resourceType = "CONTROL_ACCOUNT_RECONCILIATION_RUN",
                resourceId = resource,
                severity = AuditSeverity.HIGH,
                facts = mapOf("difference" to "50.00"),
            )
        }
    }

    @Test
    fun `a metadata key outside the allow-list is refused, naming the key and never a value`() {
        val secret = "Wanjiru Kamau plot 77"

        val refused =
            assertFailsWith<IllegalArgumentException> {
                AccountingAuditCommands.success(
                    actorId = UUID.randomUUID(),
                    organisationId = UUID.randomUUID(),
                    action = "journal.reject",
                    resourceType = "MANUAL_JOURNAL",
                    resourceId = UUID.randomUUID(),
                    severity = AuditSeverity.CRITICAL,
                    facts = mapOf("narrative" to secret, AccountingAuditCommands.LINE_COUNT to 2),
                )
            }

        assertTrue("narrative" in refused.message.orEmpty(), refused.message)
        assertTrue(secret !in refused.message.orEmpty(), "the refusal must not echo a value")
    }

    @Test
    fun `typed text is represented by its length in characters, and only when it exists`() {
        assertEquals(emptyMap(), AccountingAuditCommands.reasonLength(null))
        assertEquals(mapOf("reasonLength" to 0), AccountingAuditCommands.reasonLength(""))
        assertEquals(mapOf("reasonLength" to 8), AccountingAuditCommands.reasonLength("Reviewed"))
        // A character outside the basic plane is one character, as the column constraints count.
        assertEquals(
            mapOf("narrativeLength" to 2),
            AccountingAuditCommands.lengthOf(
                AccountingAuditCommands.NARRATIVE_LENGTH,
                "a😀",
            ),
        )
        assertEquals(
            emptyMap(),
            AccountingAuditCommands.lengthOf(AccountingAuditCommands.NARRATIVE_LENGTH, null),
        )
    }

    @Test
    fun `a denied command records the refusal code and the missing code, and no text`() {
        val actor = UUID.randomUUID()
        val organisation = UUID.randomUUID()
        val resource = UUID.randomUUID()

        val command =
            AccountingAuditCommands.denied(
                actorId = actor,
                organisationId = organisation,
                action = "fiscal_period.lock",
                resourceType = "FISCAL_PERIOD",
                resourceId = resource,
                refusalCode = "forbidden",
                permissionCode = "fiscal_period.lock",
            )

        assertEquals("USER", command.actorType)
        assertEquals(actor.toString(), command.actorId)
        assertEquals(AuditOutcome.DENIED, command.outcome)
        assertEquals(AuditSeverity.HIGH, command.severity)
        assertEquals(
            mapOf("refusalCode" to "forbidden", "permissionCode" to "fiscal_period.lock"),
            command.metadata,
        )
        assertNull(command.reason)

        val bySystem =
            AccountingAuditCommands.denied(
                actorId = SystemActor.ID,
                organisationId = organisation,
                action = "gl_account.approve",
                resourceType = "GL_ACCOUNT",
                resourceId = resource,
                refusalCode = "accounting.system_actor_refused",
            )
        assertEquals("SYSTEM", bySystem.actorType)
        assertEquals(mapOf("refusalCode" to "accounting.system_actor_refused"), bySystem.metadata)
    }
}

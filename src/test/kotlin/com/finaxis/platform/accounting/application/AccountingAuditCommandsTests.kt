package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.AccountingAuditCommands.FactShape
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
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
                "accountCount",
                "accountId",
                "amendedFromRowVersion",
                "asOfDate",
                "builtForBusinessDate",
                "businessDate",
                "changedFields",
                "closeRequestId",
                "currencyCode",
                "effectiveFrom",
                "endDate",
                "entryNumber",
                "externalReferenceLength",
                "fiscalPeriodId",
                "fiscalYearId",
                "from",
                "fromDate",
                "journalEntryId",
                "journalsPosted",
                "layout",
                "lineCount",
                "linesAdjusted",
                "linesConsidered",
                "nameLength",
                "narrativeLength",
                "operationClass",
                "parentAccountId",
                "periodCount",
                "periodEndOverridden",
                "periodNumber",
                "permissionCode",
                "postingDate",
                "postingRuleId",
                "rateDate",
                "rateType",
                "reasonLength",
                "refusalCode",
                "requestedBy",
                "reversalEntryNumber",
                "reversalJournalEntryId",
                "seriesRebuilt",
                "sourceModule",
                "sourceReference",
                "startDate",
                "status",
                "to",
                "toleranceSource",
                "versionNumber",
            ),
            AccountingAuditCommands.ALLOWED_FACT_KEYS,
        )
    }

    /** A key is half the rule (#386): moving one to a looser shape is a widening too. */
    @Test
    fun `every allowed key has exactly the documented value shape`() {
        assertEquals(
            DOCUMENTED_SHAPES,
            AccountingAuditCommands.FACT_SHAPES,
        )
        assertEquals(
            AccountingAuditCommands.FACT_SHAPES.keys,
            AccountingAuditCommands.ALLOWED_FACT_KEYS,
        )
    }

    @ParameterizedTest
    @MethodSource("keysThatRefuseWords")
    fun `an allowed key given free text is refused, naming the key and never the value`(
        key: String,
    ) {
        // The gap #386 closes: the key was checked and the value was not, so a sentence could ride
        // in `refusalCode` or a name in `status`. `sourceReference` is the documented exception,
        // pinned by the test below.
        listOf(FREE_TEXT, listOf(FREE_TEXT), mapOf("text" to FREE_TEXT)).forEach { value ->
            val refused =
                assertFailsWith<IllegalArgumentException>("$key took $value") {
                    commandWith(mapOf(key to value))
                }
            assertTrue(key in refused.message.orEmpty(), refused.message)
            assertTrue(FREE_TEXT !in refused.message.orEmpty(), "the refusal echoed the value")
        }
    }

    @Test
    fun `a source reference is bounded by its column, not proven free of words`() {
        // The residual the review ruling accepts: the posting contract admits any 1-200 character
        // key that is not blank, so the shape cannot refuse a sentence without turning a valid
        // posting into a 500. It still refuses a list, a map, a control or a format character.
        val key = AccountingAuditCommands.SOURCE_REFERENCE

        assertEquals(mapOf(key to FREE_TEXT), commandWith(mapOf(key to FREE_TEXT)).metadata)
        listOf(listOf(FREE_TEXT), mapOf("text" to FREE_TEXT), "$FREE_TEXT\u200B").forEach {
            val refused =
                assertFailsWith<IllegalArgumentException> { commandWith(mapOf(key to it)) }
            assertTrue(FREE_TEXT !in refused.message.orEmpty(), "the refusal echoed the value")
        }
    }

    @ParameterizedTest
    @MethodSource("realValues")
    fun `each key accepts the value its writers really give it`(
        key: String,
        value: Any,
    ) {
        assertEquals(mapOf(key to value), commandWith(mapOf(key to value)).metadata)
    }

    @ParameterizedTest
    @MethodSource("misshapenValues")
    fun `a value of the wrong shape for its key is refused`(
        key: String,
        value: Any,
    ) {
        assertFailsWith<IllegalArgumentException>("$key took $value") {
            commandWith(mapOf(key to value))
        }
    }

    @Test
    fun `a fact may be absent but never a free-text carrier`() {
        // Null carries nothing, so it fits every shape; an empty list of field names is an
        // amendment that changed nothing nameable, still a closed vocabulary.
        assertEquals(
            mapOf("parentAccountId" to null),
            commandWith(mapOf("parentAccountId" to null)).metadata,
        )
        assertEquals(
            mapOf("changedFields" to emptyList<String>()),
            commandWith(mapOf("changedFields" to emptyList<String>())).metadata,
        )
    }

    @Test
    fun `an action outside the accounting action registry is refused`() {
        // The registry is the scan's single source (#386): an action written under a name it does
        // not hold would fall outside every family the scan reads, so it cannot be written at all.
        val refused =
            assertFailsWith<IllegalArgumentException> {
                AccountingAuditCommands.success(
                    actorId = UUID.randomUUID(),
                    organisationId = UUID.randomUUID(),
                    action = "ledger.something_new",
                    resourceType = "MANUAL_JOURNAL",
                    resourceId = UUID.randomUUID(),
                    severity = AuditSeverity.HIGH,
                )
            }
        assertTrue("ledger.something_new" in refused.message.orEmpty(), refused.message)
        assertFailsWith<IllegalArgumentException> {
            AccountingAuditCommands.denied(
                actorId = UUID.randomUUID(),
                organisationId = UUID.randomUUID(),
                action = "ledger.something_new",
                resourceType = "MANUAL_JOURNAL",
                resourceId = UUID.randomUUID(),
                refusalCode = "forbidden",
            )
        }
    }

    @Test
    fun `a denied command's codes are held to the code shape too`() {
        assertFailsWith<IllegalArgumentException> {
            AccountingAuditCommands.denied(
                actorId = UUID.randomUUID(),
                organisationId = UUID.randomUUID(),
                action = "journal.reject",
                resourceType = "MANUAL_JOURNAL",
                resourceId = UUID.randomUUID(),
                refusalCode = FREE_TEXT,
            )
        }
    }

    @Test
    fun `a denied fact may not overwrite the refusal code or the permission code`() {
        for (reserved in listOf("refusalCode", "permissionCode")) {
            assertFailsWith<IllegalArgumentException> {
                AccountingAuditCommands.denied(
                    actorId = UUID.randomUUID(),
                    organisationId = UUID.randomUUID(),
                    action = "journal.reject",
                    resourceType = "MANUAL_JOURNAL",
                    resourceId = UUID.randomUUID(),
                    refusalCode = "forbidden",
                    facts = mapOf(reserved to "forbidden"),
                )
            }
        }
    }

    private fun commandWith(facts: Map<String, Any?>) =
        AccountingAuditCommands.success(
            actorId = UUID.randomUUID(),
            organisationId = UUID.randomUUID(),
            action = "journal.approve",
            resourceType = "MANUAL_JOURNAL",
            resourceId = UUID.randomUUID(),
            severity = AuditSeverity.CRITICAL,
            facts = facts,
        )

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

    @Test
    fun `a denied command carries its operation class beside the refusal code, never a value`() {
        val command =
            AccountingAuditCommands.denied(
                actorId = UUID.randomUUID(),
                organisationId = UUID.randomUUID(),
                action = "journal.approve",
                resourceType = "MANUAL_JOURNAL",
                resourceId = UUID.randomUUID(),
                refusalCode = "accounting.authority_limit_exceeded",
                facts = mapOf("operationClass" to "JOURNAL_APPROVE"),
            )

        assertEquals(
            mapOf(
                "refusalCode" to "accounting.authority_limit_exceeded",
                "operationClass" to "JOURNAL_APPROVE",
            ),
            command.metadata,
        )
        assertEquals(AuditOutcome.DENIED, command.outcome)
        assertFailsWith<IllegalArgumentException> {
            AccountingAuditCommands.denied(
                actorId = UUID.randomUUID(),
                organisationId = UUID.randomUUID(),
                action = "journal.approve",
                resourceType = "MANUAL_JOURNAL",
                resourceId = null,
                refusalCode = "accounting.authority_limit_exceeded",
                facts = mapOf("amount" to "250.00"),
            )
        }
    }

    private companion object {
        /** Every allowed key and the one shape of value it takes. */
        val DOCUMENTED_SHAPES =
            mapOf(
                "accountCode" to FactShape.ACCOUNT_CODE,
                "accountCount" to FactShape.COUNT,
                "accountId" to FactShape.UUID,
                "amendedFromRowVersion" to FactShape.COUNT,
                "asOfDate" to FactShape.ISO_DATE,
                "builtForBusinessDate" to FactShape.ISO_DATE,
                "businessDate" to FactShape.ISO_DATE,
                "changedFields" to FactShape.ENUMERATION_NAMES,
                "closeRequestId" to FactShape.UUID,
                "currencyCode" to FactShape.ENUMERATION_NAME,
                "effectiveFrom" to FactShape.ISO_DATE,
                "endDate" to FactShape.ISO_DATE,
                "entryNumber" to FactShape.JOURNAL_NUMBER,
                "externalReferenceLength" to FactShape.LENGTH,
                "fiscalPeriodId" to FactShape.UUID,
                "fiscalYearId" to FactShape.UUID,
                "from" to FactShape.ENUMERATION_NAME,
                "fromDate" to FactShape.ISO_DATE,
                "journalEntryId" to FactShape.UUID,
                "journalsPosted" to FactShape.COUNT,
                "layout" to FactShape.ENUMERATION_NAME,
                "lineCount" to FactShape.COUNT,
                "linesAdjusted" to FactShape.COUNT,
                "linesConsidered" to FactShape.COUNT,
                "nameLength" to FactShape.LENGTH,
                "narrativeLength" to FactShape.LENGTH,
                "operationClass" to FactShape.ENUMERATION_NAME,
                "parentAccountId" to FactShape.UUID,
                "periodCount" to FactShape.COUNT,
                "periodEndOverridden" to FactShape.FLAG,
                "periodNumber" to FactShape.COUNT,
                "permissionCode" to FactShape.CODE,
                "postingDate" to FactShape.ISO_DATE,
                "postingRuleId" to FactShape.UUID,
                "rateDate" to FactShape.ISO_DATE,
                "rateType" to FactShape.ENUMERATION_NAME,
                "reasonLength" to FactShape.LENGTH,
                "refusalCode" to FactShape.CODE,
                "requestedBy" to FactShape.UUID,
                "reversalEntryNumber" to FactShape.JOURNAL_NUMBER,
                "reversalJournalEntryId" to FactShape.UUID,
                "seriesRebuilt" to FactShape.COUNT,
                "sourceModule" to FactShape.SOURCE_MODULE,
                "sourceReference" to FactShape.SOURCE_REFERENCE,
                "startDate" to FactShape.ISO_DATE,
                "status" to FactShape.ENUMERATION_NAME,
                "to" to FactShape.ENUMERATION_NAME,
                "toleranceSource" to FactShape.ENUMERATION_NAME,
                "versionNumber" to FactShape.COUNT,
            )

        /** A sentence a person might type: a name, a place, an amount. */
        const val FREE_TEXT = "Wanjiru Kamau plot 77 paid 5,000"

        @JvmStatic
        fun allowedKeys(): List<String> = AccountingAuditCommands.ALLOWED_FACT_KEYS.sorted()

        /** Every key except `sourceReference`, which admits spaces (the #386 review ruling). */
        @JvmStatic
        fun keysThatRefuseWords(): List<String> =
            allowedKeys() - AccountingAuditCommands.SOURCE_REFERENCE

        /** Values of the kind each writer passes today, one per key. */
        @JvmStatic
        fun realValues(): List<Arguments> =
            listOf(
                Arguments.of("accountCode", "1010.01-A"),
                Arguments.of("accountId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("amendedFromRowVersion", 3L),
                Arguments.of("asOfDate", "2026-08-31"),
                Arguments.of("builtForBusinessDate", "2026-08-31"),
                Arguments.of("businessDate", "2026-08-31"),
                Arguments.of("changedFields", listOf("NAME", "MANUAL_POSTING")),
                Arguments.of("effectiveFrom", "2026-09-01"),
                Arguments.of("endDate", "2027-12-31"),
                Arguments.of("entryNumber", "42"),
                Arguments.of("externalReferenceLength", 12),
                Arguments.of("fiscalPeriodId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("fiscalYearId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("from", "PENDING_APPROVAL"),
                Arguments.of("fromDate", "2026-08-01"),
                Arguments.of("journalEntryId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("layout", "CALENDAR_MONTHS"),
                Arguments.of("layout", "FOUR_FOUR_FIVE"),
                Arguments.of("journalsPosted", 2),
                Arguments.of("lineCount", 2),
                Arguments.of("linesAdjusted", 3),
                Arguments.of("linesConsidered", 5),
                Arguments.of("nameLength", 0),
                Arguments.of("narrativeLength", 140),
                Arguments.of("parentAccountId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("periodCount", 12),
                Arguments.of("periodEndOverridden", true),
                Arguments.of("periodNumber", 53),
                Arguments.of("permissionCode", "journal.post_prior_period"),
                Arguments.of("postingDate", "2026-08-15"),
                Arguments.of("postingRuleId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("rateDate", "2027-01-01"),
                Arguments.of("rateType", "DAILY"),
                Arguments.of("currencyCode", "USD"),
                Arguments.of("reasonLength", 8),
                Arguments.of("refusalCode", "accounting.gl_account_self_approval"),
                Arguments.of("reversalEntryNumber", "43"),
                Arguments.of("reversalJournalEntryId", "0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f5a6b"),
                Arguments.of("seriesRebuilt", "3"),
                Arguments.of("seriesRebuilt", 3),
                Arguments.of("seriesRebuilt", "123456789012345678"),
                Arguments.of("sourceModule", "loans"),
                Arguments.of("sourceReference", "manual-journal:0199a3b4-5c6d-7e8f-9a0b-1c2d3e4f"),
                Arguments.of("sourceReference", "INV 2026/001"),
                Arguments.of("sourceReference", "a".repeat(200)),
                Arguments.of("sourceReference", "\uD83D\uDE00".repeat(200)),
                Arguments.of("startDate", "2027-01-01"),
                Arguments.of("status", "ACTIVE"),
                Arguments.of("to", "CLOSED"),
                Arguments.of("toleranceSource", "CONFIGURED"),
                Arguments.of("versionNumber", 1),
            )

        /** A value of the right kind but the wrong shape, one or more per shape. */
        @JvmStatic
        fun misshapenValues(): List<Arguments> =
            listOf(
                Arguments.of("accountId", "not-a-uuid"),
                Arguments.of("accountCode", "1010/with/slashes"),
                Arguments.of("accountCode", "x".repeat(33)),
                Arguments.of("entryNumber", "JE-42"),
                Arguments.of("entryNumber", "0"),
                Arguments.of("refusalCode", "Accounting.Refused"),
                Arguments.of("sourceModule", "Loans"),
                Arguments.of("sourceReference", "a".repeat(201)),
                Arguments.of("sourceReference", "key\twith\ttabs"),
                Arguments.of("sourceReference", ""),
                Arguments.of("sourceReference", "   "),
                Arguments.of("sourceReference", "\uD83D\uDE00".repeat(201)),
                Arguments.of("sourceReference", "INV\u0000001"),
                Arguments.of("sourceReference", "INV\u200B001"),
                Arguments.of("sourceReference", "INV\u200D001"),
                Arguments.of("status", "active"),
                Arguments.of("changedFields", listOf("NAME", "a name")),
                Arguments.of("asOfDate", "31-08-2026"),
                Arguments.of("asOfDate", "2026-02-30"),
                Arguments.of("lineCount", -1),
                Arguments.of("seriesRebuilt", 2.5),
                Arguments.of("seriesRebuilt", "-1"),
                Arguments.of("seriesRebuilt", ""),
                Arguments.of("seriesRebuilt", "1234567890123456789"),
                Arguments.of("seriesRebuilt", "three"),
                Arguments.of("versionNumber", "1 row"),
                Arguments.of("reasonLength", "8"),
                Arguments.of("periodEndOverridden", "true"),
                Arguments.of("layout", "Calendar months"),
                Arguments.of("startDate", "01-01-2027"),
                Arguments.of("periodNumber", -1),
            )
    }
}

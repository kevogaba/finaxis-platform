package com.finaxis.platform.accounting.support

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Scans a tenant's accounting `audit_event` rows for free text (#366, ADR 0007).
 *
 * `audit_event` is append-only with a retention floor of 2,555 days, so a narrative that lands in
 * it cannot be redacted later, and `audit.view` holders read it without any accounting permission.
 * The classification in `docs/architecture/audit-logging.md` therefore lets an accounting row carry
 * identifiers, enumerations, dates, counts and lengths and nothing else. This scan is the
 * behavioural half of that rule: it reads every accounting row of the tenant back the way the audit
 * read side would and fails if any holds a `reason`, a before or after summary, or any of the
 * [freeText] strings a test fed into the operation it ran - in any column, not only the ones that
 * hold free text today. It also fails on a metadata key outside
 * [AccountingAuditCommands.ALLOWED_FACT_KEYS], or on a value that does not fit its key's
 * [AccountingAuditCommands.FactShape] (#386), which no writer can produce through the factory but a
 * row written some other way could carry. The action families it reads are derived from
 * `AccountingAuditActions`, so a new accounting action is scanned by default.
 */
internal object AccountingAuditScan {
    private val MAPPER = ObjectMapper()

    /**
     * The action families the scan reads, derived from the registry (#386): a hand-kept list let a
     * new family escape the scan, and `AccountingAuditCommands` refuses any action the registry
     * does not hold, so every accounting row falls in one of these.
     */
    val ACCOUNTING_ACTION_PREFIXES: List<String> = AccountingAuditActions.FAMILIES.sorted()

    /** The tenant's accounting audit rows: each as its action and its whole row as JSON text. */
    fun rows(
        dsl: DSLContext,
        organisationId: UUID,
    ): List<ScannedRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.BEFORE_JSONB,
                AUDIT_EVENT.AFTER_JSONB,
                AUDIT_EVENT.METADATA_JSONB,
                DSL.field("to_jsonb(audit_event)::text", String::class.java),
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(
                DSL.or(
                    ACCOUNTING_ACTION_PREFIXES.map { AUDIT_EVENT.ACTION.startsWith(it) },
                ),
            ).orderBy(AUDIT_EVENT.ID)
            .fetch { record ->
                ScannedRow(
                    action = record.value1()!!,
                    reason = record.value2(),
                    hasBeforeOrAfter = record.value3() != null || record.value4() != null,
                    metadata =
                        MAPPER.readValue(
                            record.value5()!!.data(),
                            object : TypeReference<Map<String, Any?>>() {},
                        ),
                    wholeRow = record.value6()!!,
                )
            }

    /**
     * Fails unless the tenant has at least one accounting audit row and none of them carries a
     * reason, a before or after summary, or any of [freeText].
     */
    fun assertCarriesNoFreeText(
        dsl: DSLContext,
        organisationId: UUID,
        vararg freeText: String,
    ) {
        val rows = rows(dsl, organisationId)
        assertTrue(rows.isNotEmpty(), "the scan is vacuous: the tenant has no accounting audit row")
        rows.forEach { row ->
            assertNull(row.reason, "${row.action} stores a reason body: ${row.reason}")
            assertTrue(
                !row.hasBeforeOrAfter,
                "${row.action} stores a before or after summary: ${row.wholeRow}",
            )
            assertTrue(
                AccountingAuditCommands.ALLOWED_FACT_KEYS.containsAll(row.metadataKeys),
                "${row.action} carries metadata keys outside the allow-list: " +
                    "${row.metadataKeys - AccountingAuditCommands.ALLOWED_FACT_KEYS}",
            )
            row.metadata.forEach { (key, value) ->
                val shape = AccountingAuditCommands.FACT_SHAPES[key]
                assertTrue(
                    shape == null || value == null || shape.fits(value),
                    "${row.action} stores a $key that is not ${shape?.description}: " +
                        row.wholeRow,
                )
            }
            freeText.forEach { text ->
                assertTrue(
                    !row.wholeRow.contains(text),
                    "${row.action} stores the free text \"$text\": ${row.wholeRow}",
                )
            }
        }
    }

    /** One accounting audit row, as the scan reads it. */
    data class ScannedRow(
        val action: String,
        val reason: String?,
        val hasBeforeOrAfter: Boolean,
        val metadata: Map<String, Any?>,
        val wholeRow: String,
    ) {
        /** The metadata keys the row carries. */
        val metadataKeys: Set<String>
            get() = metadata.keys
    }
}

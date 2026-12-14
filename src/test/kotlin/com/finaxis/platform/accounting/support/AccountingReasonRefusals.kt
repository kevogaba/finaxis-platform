package com.finaxis.platform.accounting.support

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import org.jooq.DSLContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The audit evidence of a refused accounting act with no reason (#389).
 *
 * Every accounting act that requires a reason checks it through `AccountingControls.requireReason`,
 * which writes one `DENIED` row through `AuditService.recordIndependently` before raising the
 * refusal, so the rollback the refusal causes cannot take the row. These assertions read the row
 * back the way the audit read side does: exactly one, the attempted act's own action, the stable
 * refusal code and nothing else, then the whole tenant through [AccountingAuditScan].
 */
internal object AccountingReasonRefusals {
    private val MAPPER = ObjectMapper()

    /**
     * Fails unless the tenant holds exactly one `DENIED` row for [action], carrying [refusalCode]
     * as its only metadata and no reason, about [resourceId], and its accounting rows are clean of
     * [freeText].
     */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    fun assertOneDeniedRow(
        dsl: DSLContext,
        organisationId: UUID,
        action: String,
        refusalCode: String,
        resourceId: UUID?,
        vararg freeText: String,
    ) {
        val rows =
            dsl
                .select(AUDIT_EVENT.ENTITY_ID, AUDIT_EVENT.REASON, AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .fetch()
        assertEquals(1, rows.size, "$action: expected one DENIED row, found $rows")
        val row = rows.single()
        assertEquals(resourceId, row.value1(), "$action names the refused record")
        assertNull(row.value2(), "$action stores a reason body")
        assertEquals(
            mapOf("refusalCode" to refusalCode),
            MAPPER.readValue(
                row.value3()!!.data(),
                object : TypeReference<Map<String, Any?>>() {},
            ),
            "$action carries the refusal code and no text",
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, organisationId, *freeText)
    }
}

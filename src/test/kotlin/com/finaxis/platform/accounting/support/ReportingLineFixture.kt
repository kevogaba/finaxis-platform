package com.finaxis.platform.accounting.support

import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_CLASSIFICATION
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import org.jooq.DSLContext
import org.jooq.JSONB
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Writes reporting lines as the owner, since the application role may only read them (`V72`), and
 * classification rows as whichever context the caller passes.
 */
class ReportingLineFixture(
    private val ownerDsl: DSLContext,
) {
    /** A reporting line to write; the defaults make a valid `CASH_FLOW` operating line. */
    data class LineRow(
        val packId: UUID,
        val scheme: String = "CASH_FLOW",
        val statementCode: String = scheme,
        val section: String? = if (scheme == "CASH_FLOW") "OPERATING" else null,
        val lineCode: String = "LINE_1",
        val parentLineId: UUID? = null,
        val sign: Int = 1,
        val sortOrder: Int = 1,
        val labels: String = """{"en":"Line"}""",
        val effectiveFrom: LocalDate = LocalDate.of(2000, 1, 1),
        val effectiveTo: LocalDate? = null,
        val rowVersion: Long = 0,
    )

    /** Inserts [row] and returns its id. */
    fun line(row: LineRow): UUID =
        ownerDsl
            .insertInto(REPORTING_LINE)
            .set(REPORTING_LINE.PACK_ID, row.packId)
            .set(REPORTING_LINE.SCHEME, row.scheme)
            .set(REPORTING_LINE.STATEMENT_CODE, row.statementCode)
            .set(REPORTING_LINE.SECTION, row.section)
            .set(REPORTING_LINE.LINE_CODE, row.lineCode)
            .set(REPORTING_LINE.PARENT_LINE_ID, row.parentLineId)
            .set(REPORTING_LINE.SIGN, row.sign.toShort())
            .set(REPORTING_LINE.SORT_ORDER, row.sortOrder)
            .set(REPORTING_LINE.LABELS, JSONB.valueOf(row.labels))
            .set(REPORTING_LINE.EFFECTIVE_FROM, row.effectiveFrom)
            .set(REPORTING_LINE.EFFECTIVE_TO, row.effectiveTo)
            .set(REPORTING_LINE.CREATED_AT, OffsetDateTime.now())
            .set(REPORTING_LINE.UPDATED_AT, OffsetDateTime.now())
            .set(REPORTING_LINE.ROW_VERSION, row.rowVersion)
            .returning(REPORTING_LINE.ID)
            .fetchOne()!!
            .id!!

    companion object {
        /** Writes one classification row through [dsl]; [form] is the scheme and statement code. */
        fun classification(
            dsl: DSLContext,
            organisationId: UUID,
            accountId: UUID,
            lineId: UUID,
            form: Pair<String, String> = "CASH_FLOW" to "CASH_FLOW",
        ) {
            val (scheme, statementCode) = form
            dsl
                .insertInto(GL_ACCOUNT_CLASSIFICATION)
                .set(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID, organisationId)
                .set(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID, accountId)
                .set(GL_ACCOUNT_CLASSIFICATION.SCHEME, scheme)
                .set(GL_ACCOUNT_CLASSIFICATION.STATEMENT_CODE, statementCode)
                .set(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID, lineId)
                .set(GL_ACCOUNT_CLASSIFICATION.CREATED_AT, OffsetDateTime.now())
                .set(GL_ACCOUNT_CLASSIFICATION.UPDATED_AT, OffsetDateTime.now())
                .execute()
        }
    }
}

package com.finaxis.platform.segregation

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Plants a statement of a tenant's settlement account and its one line (#571), as rows. */
internal class StatementResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The import and line of [account], laid out as [profile]; [marker] is the reference. */
    fun seed(
        organisation: UUID,
        account: UUID,
        profile: UUID,
        marker: String,
    ): Map<ResourceKind, UUID> {
        val now = OffsetDateTime.now()
        val import =
            dsl
                .insertInto(STATEMENT_IMPORT)
                .set(STATEMENT_IMPORT.ORGANISATION_ID, organisation)
                .set(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID, account)
                .set(STATEMENT_IMPORT.FILE_PROFILE_ID, profile)
                .set(STATEMENT_IMPORT.STORED_OBJECT_ID, file(organisation, now))
                .set(STATEMENT_IMPORT.CONTENT_DIGEST, ByteArray(DIGEST_BYTES))
                .set(STATEMENT_IMPORT.PERIOD_FROM, DAY)
                .set(STATEMENT_IMPORT.PERIOD_TO, DAY)
                .set(STATEMENT_IMPORT.STATUS, "PARSED")
                .set(STATEMENT_IMPORT.LINE_COUNT, 1)
                .set(STATEMENT_IMPORT.NEW_LINE_COUNT, 1)
                .set(STATEMENT_IMPORT.CREATED_AT, now)
                .set(STATEMENT_IMPORT.UPDATED_AT, now)
                .returning(STATEMENT_IMPORT.ID)
                .fetchSingle()
                .id!!
        val line =
            dsl
                .insertInto(STATEMENT_LINE)
                .set(STATEMENT_LINE.ORGANISATION_ID, organisation)
                .set(STATEMENT_LINE.SETTLEMENT_ACCOUNT_ID, account)
                .set(STATEMENT_LINE.STATEMENT_IMPORT_ID, import)
                .set(STATEMENT_LINE.LINE_NUMBER, 1)
                .set(STATEMENT_LINE.BOOKED_ON, DAY)
                .set(STATEMENT_LINE.VALUE_DATE, DAY)
                .set(STATEMENT_LINE.DIRECTION, "IN")
                .set(STATEMENT_LINE.AMOUNT, BigDecimal.TEN)
                .set(STATEMENT_LINE.REFERENCE, marker)
                .set(STATEMENT_LINE.OCCURRENCE, 1)
                .set(STATEMENT_LINE.MATCH_STATUS, "UNMATCHED")
                .set(STATEMENT_LINE.CREATED_AT, now)
                .returning(STATEMENT_LINE.ID)
                .fetchSingle()
                .id!!
        return mapOf(
            ResourceKind.STATEMENT_IMPORT to import,
            ResourceKind.STATEMENT_LINE to line,
        )
    }

    /** The row of a file no route reads. */
    private fun file(
        organisation: UUID,
        now: OffsetDateTime,
    ): UUID {
        val id = uuidV7()
        dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ID, id)
            .set(STORED_OBJECT.ORGANISATION_ID, organisation)
            .set(STORED_OBJECT.STORAGE_KEY, id.toString())
            .set(STORED_OBJECT.CONTENT_TYPE, "application/octet-stream")
            .set(STORED_OBJECT.SIZE_BYTES, 1L)
            .set(STORED_OBJECT.SHA256, ByteArray(DIGEST_BYTES))
            .set(STORED_OBJECT.OBJECT_KEY_ENC, "not-read")
            .set(STORED_OBJECT.ENCRYPTION_FORMAT, "AES-256-GCM.v1")
            .set(STORED_OBJECT.STATUS, "STORED")
            .set(STORED_OBJECT.CREATED_AT, now)
            .set(STORED_OBJECT.UPDATED_AT, now)
            .execute()
        return id
    }

    private companion object {
        const val DIGEST_BYTES = 32
        val DAY: LocalDate = LocalDate.of(2026, 12, 1)
    }
}

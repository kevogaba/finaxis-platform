package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The text envelopes of `statement_line` as a [TenantCiphertextSource] (#571, ADR
 * 0060 D11), so a destroy of a key version is refused while one sits under it. A re-key moves the
 * envelope and changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class StatementLineCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(STATEMENT_LINE.DETAILS_ENC)
            .from(STATEMENT_LINE)
            .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
            .and(STATEMENT_LINE.DETAILS_ENC.isNotNull)
            .fetch { TenantCiphertext.keyVersionOf(requireNotNull(it.value1())) }
            .groupingBy { it }
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val rows =
            dsl
                .select(STATEMENT_LINE.ID, STATEMENT_LINE.DETAILS_ENC)
                .from(STATEMENT_LINE)
                .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
                .and(STATEMENT_LINE.DETAILS_ENC.isNotNull)
                .and(
                    STATEMENT_LINE.DETAILS_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(STATEMENT_LINE.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(STATEMENT_LINE)
                .set(
                    STATEMENT_LINE.DETAILS_ENC,
                    cipher.reencrypt(
                        organisationId,
                        detailsContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
                .and(STATEMENT_LINE.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of a line's text. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "statement_line"

        /** The cipher context: table, column and row id. */
        fun detailsContext(id: UUID): String = "$SOURCE_NAME.details_enc:$id"
    }
}

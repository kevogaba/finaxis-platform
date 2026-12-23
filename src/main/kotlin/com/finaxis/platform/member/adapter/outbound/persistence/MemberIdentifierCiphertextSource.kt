package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The value envelopes of `member_identifier` as a [TenantCiphertextSource] (#505, ADR 0062 P8),
 * superseded rows included, so a destroy of a key version is refused while one sits under it. A
 * re-key moves the envelope and changes nothing else: the blind index is under the tenant's index
 * key, which does not change. Plaintext and envelopes are never logged.
 */
@Component
class MemberIdentifierCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(MEMBER_IDENTIFIER.VALUE_ENC)
            .from(MEMBER_IDENTIFIER)
            .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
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
                .select(MEMBER_IDENTIFIER.ID, MEMBER_IDENTIFIER.VALUE_ENC)
                .from(MEMBER_IDENTIFIER)
                .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                .and(
                    MEMBER_IDENTIFIER.VALUE_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(MEMBER_IDENTIFIER.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(MEMBER_IDENTIFIER)
                .set(
                    MEMBER_IDENTIFIER.VALUE_ENC,
                    cipher.reencrypt(
                        organisationId,
                        valueContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_IDENTIFIER.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of an identifier value. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "member_identifier"

        /** The cipher context: table, column and row id (ADR 0062 P8). */
        fun valueContext(id: UUID): String = "$SOURCE_NAME.value_enc:$id"
    }
}

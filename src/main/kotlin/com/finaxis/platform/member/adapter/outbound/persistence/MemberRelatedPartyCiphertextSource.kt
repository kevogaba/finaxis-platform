package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import org.jooq.DSLContext
import org.jooq.TableField
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.MemberRelatedPartyRecord as PartyRow

/**
 * The envelopes of `member_related_party` as a [TenantCiphertextSource] (#505, ADR 0062 P8), ended
 * rows included, so a destroy of a key version is refused while one sits under it. A re-key moves
 * the envelopes and changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class MemberRelatedPartyCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        COLUMNS
            .flatMap { column ->
                dsl
                    .select(column)
                    .from(MEMBER_RELATED_PARTY)
                    .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
                    .and(column.isNotNull)
                    .fetch { TenantCiphertext.keyVersionOf(requireNotNull(it.value1())) }
            }.groupingBy { it }
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    /** A row holds up to four envelopes, so a batch takes a quarter of [limit] rows. */
    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val current = "${TenantCiphertext.PREFIX}.$targetKeyVersion.%"
        val rows =
            dsl
                .selectFrom(MEMBER_RELATED_PARTY)
                .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
                .and(DSL.or(COLUMNS.map { it.notLike(current) }))
                .orderBy(MEMBER_RELATED_PARTY.ID)
                .limit(maxOf(limit / COLUMNS.size, 1))
                .forUpdate()
                .fetch()
        return rows.sumOf { reencrypt(organisationId, targetKeyVersion, it) }
    }

    private fun reencrypt(
        organisationId: UUID,
        targetKeyVersion: Int,
        row: PartyRow,
    ): Int {
        val id = requireNotNull(row.id)
        val moved =
            COLUMNS
                .mapNotNull { column -> row.get(column)?.let { column to it } }
                .filter { TenantCiphertext.keyVersionOf(it.second) != targetKeyVersion }
                .associate { (column, envelope) ->
                    column to
                        cipher.reencrypt(organisationId, context(column.name, id), envelope)
                }
        dsl
            .update(MEMBER_RELATED_PARTY)
            .set(moved)
            .where(MEMBER_RELATED_PARTY.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_RELATED_PARTY.ID.eq(id))
            .execute()
        return moved.size
    }

    /** The source's name and the envelope context of a column. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "member_related_party"

        private val COLUMNS: List<TableField<PartyRow, String?>> =
            listOf(
                MEMBER_RELATED_PARTY.CONTACT_ENC,
                MEMBER_RELATED_PARTY.DATE_OF_BIRTH_ENC,
                MEMBER_RELATED_PARTY.GUARDIAN_CONTACT_ENC,
                MEMBER_RELATED_PARTY.IDENTIFICATION_NUMBER_ENC,
            )

        /** The cipher context: table, column and row id (ADR 0062 P8). */
        fun context(
            column: String,
            id: UUID,
        ): String = "$SOURCE_NAME.$column:$id"
    }
}

package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The organisation settings store as a [TenantCiphertextSource] (#505, ADR 0060 D11): it holds the
 * envelopes of every sensitive setting, history rows included, so a destroy of a key version is
 * refused while any of them sits under it. Counting reads only the stored envelope's version, never
 * its payload, so it needs no tenant scope.
 *
 * Re-encryption (ADR 0060 W6 step 5) moves a row's envelope to the target version and changes
 * nothing else: no `updated_*` column and no change-log row, because the setting's value did not
 * change. It runs inside the tenant's own scope, which the caller opens (see
 * [TenantCiphertextSource.reencryptBatch]). Plaintext and envelopes are never logged.
 */
@Component
class OrganisationSettingCiphertextSource(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    /** Counts the tenant's sensitive setting rows, open and closed, by the version each holds. */
    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(ORGANISATION_SETTING.SETTING_VALUE)
            .from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_SETTING.IS_SENSITIVE.isTrue)
            .fetch { record ->
                val json = requireNotNull(record.get(ORGANISATION_SETTING.SETTING_VALUE)).data()
                TenantCiphertext.keyVersionOf(objectMapper.readValue(json, String::class.java))
            }.groupingBy { it }
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    /**
     * Locks up to [limit] of the tenant's sensitive rows that are not under [targetKeyVersion]
     * (`FOR UPDATE`, by id), re-encrypts each and returns how many it moved. The SQL filter leaves
     * an envelope already under the target out of the batch, so a batch always makes progress and
     * a caller can loop until it returns 0.
     */
    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val rows =
            dsl
                .select(
                    ORGANISATION_SETTING.ID,
                    ORGANISATION_SETTING.SETTING_KEY,
                    ORGANISATION_SETTING.SETTING_VALUE,
                ).from(ORGANISATION_SETTING)
                .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
                .and(ORGANISATION_SETTING.IS_SENSITIVE.isTrue)
                // The stored JSON text of an envelope is its quoted string; an envelope under the
                // target starts with the target's version, so only the others match.
                .and(
                    ORGANISATION_SETTING.SETTING_VALUE
                        .cast(String::class.java)
                        .notLike("\"${TenantCiphertext.PREFIX}.$targetKeyVersion.%"),
                ).orderBy(ORGANISATION_SETTING.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val key = requireNotNull(row.get(ORGANISATION_SETTING.SETTING_KEY))
            val envelope =
                objectMapper.readValue(
                    requireNotNull(row.get(ORGANISATION_SETTING.SETTING_VALUE)).data(),
                    String::class.java,
                )
            val moved = cipher.reencrypt(organisationId, contextOf(key), envelope)
            dsl
                .update(ORGANISATION_SETTING)
                .set(
                    ORGANISATION_SETTING.SETTING_VALUE,
                    JSONB.jsonb(objectMapper.writeValueAsString(moved)),
                ).where(ORGANISATION_SETTING.ID.eq(row.get(ORGANISATION_SETTING.ID)))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of each setting. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "organisation_setting"

        /** The envelope context of one setting: the setting's key, under this source's name. */
        fun contextOf(key: String): String = "$SOURCE_NAME:$key"
    }
}

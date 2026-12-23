package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The date-of-birth envelopes of `member_person` as a [TenantCiphertextSource] (#505, ADR 0062
 * P8), so a destroy of a key version is refused while one sits under it. A re-key moves the
 * envelope and changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class MemberPersonCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(MEMBER_PERSON.DATE_OF_BIRTH_ENC)
            .from(MEMBER_PERSON)
            .where(MEMBER_PERSON.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PERSON.DATE_OF_BIRTH_ENC.isNotNull)
            .fetch { record ->
                TenantCiphertext.keyVersionOf(
                    requireNotNull(record.get(MEMBER_PERSON.DATE_OF_BIRTH_ENC)),
                )
            }.groupingBy { it }
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val rows =
            dsl
                .select(MEMBER_PERSON.MEMBER_ID, MEMBER_PERSON.DATE_OF_BIRTH_ENC)
                .from(MEMBER_PERSON)
                .where(MEMBER_PERSON.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_PERSON.DATE_OF_BIRTH_ENC.isNotNull)
                .and(
                    MEMBER_PERSON.DATE_OF_BIRTH_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(MEMBER_PERSON.MEMBER_ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val memberId = requireNotNull(row.get(MEMBER_PERSON.MEMBER_ID))
            val envelope = requireNotNull(row.get(MEMBER_PERSON.DATE_OF_BIRTH_ENC))
            dsl
                .update(MEMBER_PERSON)
                .set(
                    MEMBER_PERSON.DATE_OF_BIRTH_ENC,
                    cipher.reencrypt(organisationId, dateOfBirthContext(memberId), envelope),
                ).where(MEMBER_PERSON.MEMBER_ID.eq(memberId))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of a date of birth. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "member_person"

        /** The cipher context: table, column and row id (ADR 0062 P8). */
        fun dateOfBirthContext(memberId: UUID): String = "$SOURCE_NAME.date_of_birth_enc:$memberId"
    }
}

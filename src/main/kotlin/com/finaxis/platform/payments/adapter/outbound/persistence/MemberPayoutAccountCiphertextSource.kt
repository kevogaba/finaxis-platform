package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The envelopes of `member_payout_account` as a [TenantCiphertextSource] (#572, ADR 0060 D11), so a
 * destroy of a key version is refused while one sits under it. A re-key moves the envelope and
 * changes nothing else. Plaintext and envelopes are never logged.
 */
@Component
class MemberPayoutAccountCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC)
            .from(MEMBER_PAYOUT_ACCOUNT)
            .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC.isNotNull)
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
                .select(MEMBER_PAYOUT_ACCOUNT.ID, MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC)
                .from(MEMBER_PAYOUT_ACCOUNT)
                .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC.isNotNull)
                .and(
                    MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(MEMBER_PAYOUT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(MEMBER_PAYOUT_ACCOUNT)
                .set(
                    MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC,
                    cipher.reencrypt(
                        organisationId,
                        beneficiaryContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_PAYOUT_ACCOUNT.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of a member's details. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "member_payout_account"

        /** The cipher context: table, column and row id. */
        fun beneficiaryContext(id: UUID): String = "$SOURCE_NAME.beneficiary_enc:$id"
    }
}

package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The account number envelopes of `settlement_account` as a [TenantCiphertextSource] (#505, ADR
 * 0060 D11), closed and refused rows included, so a destroy of a key version is refused while one
 * sits under it. A re-key moves the envelope and changes nothing else. Plaintext and envelopes are
 * never logged.
 */
@Component
class SettlementAccountCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC)
            .from(SETTLEMENT_ACCOUNT)
            .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC.isNotNull)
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
                .select(SETTLEMENT_ACCOUNT.ID, SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC)
                .from(SETTLEMENT_ACCOUNT)
                .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC.isNotNull)
                .and(
                    SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(SETTLEMENT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            dsl
                .update(SETTLEMENT_ACCOUNT)
                .set(
                    SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC,
                    cipher.reencrypt(
                        organisationId,
                        numberContext(id),
                        requireNotNull(row.value2()),
                    ),
                ).where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SETTLEMENT_ACCOUNT.ID.eq(id))
                .execute()
        }
        return rows.size
    }

    /** The source's name and the envelope context of an account number. */
    companion object {
        /** The source's name, used as a telemetry tag and in messages. */
        const val SOURCE_NAME = "settlement_account"

        /** The cipher context: table, column and row id. */
        fun numberContext(id: UUID): String = "$SOURCE_NAME.account_number_enc:$id"
    }
}

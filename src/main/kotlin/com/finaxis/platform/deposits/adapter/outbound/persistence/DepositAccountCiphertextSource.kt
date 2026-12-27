package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

private const val SOURCE_NAME = "deposit_account"

/** The cipher context of a child's name: table, column and row id. */
internal fun nameContext(id: UUID): String = "$SOURCE_NAME.beneficiary_name_enc:$id"

/** The cipher context of a child's date of birth: table, column and row id. */
internal fun bornOnContext(id: UUID): String = "$SOURCE_NAME.beneficiary_born_on_enc:$id"

/**
 * The envelopes of `deposit_account` as a [TenantCiphertextSource] (#588, ADR 0060 D11), so a
 * destroy of a key version is refused while one sits under it. Both envelopes of a row are written
 * together, so they are always under one key version and are re-keyed together.
 */
@Component
class DepositAccountCiphertextSource(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : TenantCiphertextSource {
    override val sourceName: String = SOURCE_NAME

    override fun countByKeyVersion(organisationId: UUID): Map<Int, Long> =
        dsl
            .select(DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC, DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC)
            .from(DEPOSIT_ACCOUNT)
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC.isNotNull)
            .fetch()
            .flatMap { listOfNotNull(it.value1(), it.value2()) }
            .groupingBy(TenantCiphertext::keyVersionOf)
            .eachCount()
            .mapValues { (_, count) -> count.toLong() }

    override fun reencryptBatch(
        organisationId: UUID,
        targetKeyVersion: Int,
        limit: Int,
    ): Int {
        val rows =
            dsl
                .select(
                    DEPOSIT_ACCOUNT.ID,
                    DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC,
                    DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC,
                ).from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(
                    DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC.notLike(
                        "${TenantCiphertext.PREFIX}.$targetKeyVersion.%",
                    ),
                ).orderBy(DEPOSIT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .fetch()
        rows.forEach { row ->
            val id = requireNotNull(row.value1())
            val name = requireNotNull(row.value2())
            val bornOn = requireNotNull(row.value3())
            dsl
                .update(DEPOSIT_ACCOUNT)
                .set(
                    DEPOSIT_ACCOUNT.BENEFICIARY_NAME_ENC,
                    cipher.reencrypt(organisationId, nameContext(id), name),
                ).set(
                    DEPOSIT_ACCOUNT.BENEFICIARY_BORN_ON_ENC,
                    cipher.reencrypt(organisationId, bornOnContext(id), bornOn),
                ).where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.ID.eq(id))
                .execute()
        }
        return rows.size
    }
}

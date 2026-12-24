package com.finaxis.platform.common.datakeys.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.SealedBlindIndexKey
import com.finaxis.platform.common.datakeys.TenantBlindIndexKeyStore
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.TENANT_BLIND_INDEX_KEY
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** jOOQ persistence of `tenant_blind_index_key` (`V81`). Every statement names the tenant. */
@Component
class JooqTenantBlindIndexKeyStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : TenantBlindIndexKeyStore {
    override fun find(organisationId: UUID): SealedBlindIndexKey? =
        dsl
            .select(TENANT_BLIND_INDEX_KEY.ID, TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC)
            .from(TENANT_BLIND_INDEX_KEY)
            .where(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID.eq(organisationId))
            .fetchOne()
            ?.let {
                SealedBlindIndexKey(requireNotNull(it.value1()), requireNotNull(it.value2()))
            }

    override fun insertIfAbsent(
        organisationId: UUID,
        key: SealedBlindIndexKey,
    ) {
        val now = OffsetDateTime.now(clock)
        dsl
            .insertInto(TENANT_BLIND_INDEX_KEY)
            .set(TENANT_BLIND_INDEX_KEY.ID, key.id)
            .set(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID, organisationId)
            .set(TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC, key.envelope)
            .set(TENANT_BLIND_INDEX_KEY.CREATED_AT, now)
            .set(TENANT_BLIND_INDEX_KEY.CREATED_BY, SystemActor.ID)
            .set(TENANT_BLIND_INDEX_KEY.UPDATED_AT, now)
            .set(TENANT_BLIND_INDEX_KEY.UPDATED_BY, SystemActor.ID)
            .onConflict(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID)
            .doNothing()
            .execute()
    }
}

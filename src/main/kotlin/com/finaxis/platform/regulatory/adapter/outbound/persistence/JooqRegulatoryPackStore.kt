package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.RegulatoryPackRecord
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The `regulatory_pack` adapter behind [RegulatoryPackStore] (#503, `V59`).
 *
 * The application role reads packs and updates only their status columns, and holds no `INSERT`
 * or `DELETE` on the table: a pack is written by the platform's own migrations or an owner-run
 * process, never through this adapter. Reads are unqualified by tenant because packs are global.
 */
@Component
class JooqRegulatoryPackStore(
    private val dsl: DSLContext,
) : RegulatoryPackStore {
    override fun findById(packId: UUID): RegulatoryPack? =
        dsl
            .selectFrom(REGULATORY_PACK)
            .where(REGULATORY_PACK.ID.eq(packId))
            .fetchOne()
            ?.let(::toPack)

    override fun findByCode(packCode: String): RegulatoryPack? =
        dsl
            .selectFrom(REGULATORY_PACK)
            .where(REGULATORY_PACK.PACK_CODE.eq(packCode))
            .fetchOne()
            ?.let(::toPack)

    override fun lockForShare(packId: UUID): RegulatoryPack? {
        requireActiveTransaction("Locking a regulatory pack for share")
        return dsl
            .selectFrom(REGULATORY_PACK)
            .where(REGULATORY_PACK.ID.eq(packId))
            .forShare()
            .fetchOne()
            ?.let(::toPack)
    }

    override fun lockForNoKeyUpdate(packId: UUID): RegulatoryPack? {
        requireActiveTransaction("Locking a regulatory pack for a no-key update")
        return dsl
            .selectFrom(REGULATORY_PACK)
            .where(REGULATORY_PACK.ID.eq(packId))
            .forNoKeyUpdate()
            .fetchOne()
            ?.let(::toPack)
    }

    private fun toPack(row: RegulatoryPackRecord) =
        RegulatoryPack(
            id = checkNotNull(row.id),
            packCode = checkNotNull(row.packCode),
            marketCode = checkNotNull(row.marketCode),
            regulator = checkNotNull(row.regulator),
            licenceClass = checkNotNull(row.licenceClass),
            name = checkNotNull(row.name),
            status = RegulatoryPackStatus.valueOf(checkNotNull(row.status)),
            rowVersion = checkNotNull(row.rowVersion),
        )
}

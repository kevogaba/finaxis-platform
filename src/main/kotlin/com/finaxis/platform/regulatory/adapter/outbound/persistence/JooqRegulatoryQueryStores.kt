package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.regulatory.application.query.BindingQueryStore
import com.finaxis.platform.regulatory.application.query.BindingView
import com.finaxis.platform.regulatory.application.query.PackFilter
import com.finaxis.platform.regulatory.application.query.PackQueryStore
import com.finaxis.platform.regulatory.application.query.RegulatoryPage
import com.finaxis.platform.regulatory.application.query.RegulatoryPageRequest
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The jOOQ adapter behind the read ports of the platform regulatory routes and the tenant profile
 * (#513, ADR 0060 W1, W2, W3). One class serves [PackQueryStore] and [BindingQueryStore].
 *
 * Every method is a plain read: it takes no lock and needs no transaction of its own, because the
 * gated query services own the transaction. Pages are ordered deterministically (`pack_code`,
 * `version_number` descending, `created_at` then `id` descending) and each total counts the same
 * predicate the page does. Packs are global, so a pack read carries no tenant; a binding read is
 * always filtered by its organisation.
 */
@Component
class JooqRegulatoryQueryStores(
    private val dsl: DSLContext,
) : PackQueryStore,
    BindingQueryStore {
    override fun listPacks(
        filter: PackFilter,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<RegulatoryPack> {
        val condition = packCondition(filter)
        val items =
            dsl
                .selectFrom(REGULATORY_PACK)
                .where(condition)
                .orderBy(REGULATORY_PACK.PACK_CODE)
                .limit(page.size)
                .offset(offsetOf(page))
                .fetch()
                .map(::toPack)
        val total = dsl.fetchCount(dsl.selectFrom(REGULATORY_PACK).where(condition))
        return RegulatoryPage(items, total.toLong())
    }

    override fun findPack(packId: UUID): RegulatoryPack? =
        dsl
            .selectFrom(REGULATORY_PACK)
            .where(REGULATORY_PACK.ID.eq(packId))
            .fetchOne()
            ?.let(::toPack)

    override fun listVersions(
        packId: UUID,
        status: RegulatoryPackVersionStatus?,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<RegulatoryPackVersion> {
        val condition = versionCondition(packId, status)
        val items =
            dsl
                .selectFrom(REGULATORY_PACK_VERSION)
                .where(condition)
                .orderBy(REGULATORY_PACK_VERSION.VERSION_NUMBER.desc())
                .limit(page.size)
                .offset(offsetOf(page))
                .fetch()
                .map(::toVersion)
        val total = dsl.fetchCount(dsl.selectFrom(REGULATORY_PACK_VERSION).where(condition))
        return RegulatoryPage(items, total.toLong())
    }

    override fun findVersion(
        packId: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(REGULATORY_PACK_VERSION.ID.eq(versionId))
            .fetchOne()
            ?.let(::toVersion)

    override fun findVersionById(versionId: UUID): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.ID.eq(versionId))
            .fetchOne()
            ?.let(::toVersion)

    override fun findPredecessor(
        packId: UUID,
        before: LocalDate,
        excludingId: UUID,
    ): RegulatoryPackVersion? =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(packId))
            .and(
                REGULATORY_PACK_VERSION.STATUS.`in`(
                    RegulatoryPackVersionStatus.APPROVED.name,
                    RegulatoryPackVersionStatus.SUPERSEDED.name,
                ),
            ).and(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.lt(before))
            .and(REGULATORY_PACK_VERSION.ID.ne(excludingId))
            .orderBy(REGULATORY_PACK_VERSION.EFFECTIVE_FROM.desc())
            .limit(1)
            .fetchOne()
            ?.let(::toVersion)

    override fun organisationExists(organisationId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId)),
        )

    override fun listBindings(
        organisationId: UUID,
        status: RegulatoryBindingStatus?,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<BindingView> {
        val condition = bindingCondition(organisationId, status)
        val items =
            bindingRows(condition)
                .orderBy(
                    ORGANISATION_REGULATORY_BINDING.CREATED_AT.desc(),
                    ORGANISATION_REGULATORY_BINDING.ID.desc(),
                ).limit(page.size)
                .offset(offsetOf(page))
                .fetch()
                .map(::toBindingView)
        val total =
            dsl.fetchCount(dsl.selectFrom(ORGANISATION_REGULATORY_BINDING).where(condition))
        return RegulatoryPage(items, total.toLong())
    }

    override fun findBinding(
        organisationId: UUID,
        bindingId: UUID,
    ): BindingView? =
        bindingRows(
            ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                .eq(organisationId)
                .and(ORGANISATION_REGULATORY_BINDING.ID.eq(bindingId)),
        ).fetchOne()?.let(::toBindingView)

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE)

    /** A binding row joined to its pack, with the columns [BindingView] carries. */
    private fun bindingRows(condition: Condition) =
        dsl
            .select(
                ORGANISATION_REGULATORY_BINDING.ID,
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID,
                ORGANISATION_REGULATORY_BINDING.PACK_ID,
                REGULATORY_PACK.PACK_CODE,
                ORGANISATION_REGULATORY_BINDING.STATUS,
                ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM,
                ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO,
                ORGANISATION_REGULATORY_BINDING.REQUESTED_BY,
                ORGANISATION_REGULATORY_BINDING.REQUESTED_AT,
                ORGANISATION_REGULATORY_BINDING.APPROVED_BY,
                ORGANISATION_REGULATORY_BINDING.DECIDED_AT,
                ORGANISATION_REGULATORY_BINDING.DECISION_REASON,
            ).from(ORGANISATION_REGULATORY_BINDING)
            .join(REGULATORY_PACK)
            .on(REGULATORY_PACK.ID.eq(ORGANISATION_REGULATORY_BINDING.PACK_ID))
            .where(condition)

    private fun toBindingView(row: Record): BindingView =
        BindingView(
            id = checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.ID)),
            organisationId = checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID)),
            packId = checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.PACK_ID)),
            packCode = checkNotNull(row.get(REGULATORY_PACK.PACK_CODE)),
            status =
                RegulatoryBindingStatus.valueOf(
                    checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.STATUS)),
                ),
            effectiveFrom = row.get(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM),
            effectiveTo = row.get(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO),
            requestedBy = checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.REQUESTED_BY)),
            requestedAt = checkNotNull(row.get(ORGANISATION_REGULATORY_BINDING.REQUESTED_AT)),
            approvedBy = row.get(ORGANISATION_REGULATORY_BINDING.APPROVED_BY),
            decidedAt = row.get(ORGANISATION_REGULATORY_BINDING.DECIDED_AT),
            decisionReason = row.get(ORGANISATION_REGULATORY_BINDING.DECISION_REASON),
        )
}

/** The pack predicate of [filter]; an absent filter matches every pack. */
private fun packCondition(filter: PackFilter): Condition {
    val market = filter.marketCode?.let { REGULATORY_PACK.MARKET_CODE.eq(it) } ?: DSL.noCondition()
    val status = filter.status?.let { REGULATORY_PACK.STATUS.eq(it.name) } ?: DSL.noCondition()
    return market.and(status)
}

/** The version predicate of [packId], narrowed to [status] when one is given. */
private fun versionCondition(
    packId: UUID,
    status: RegulatoryPackVersionStatus?,
): Condition {
    val byStatus =
        status?.let { REGULATORY_PACK_VERSION.STATUS.eq(it.name) } ?: DSL.noCondition()
    return REGULATORY_PACK_VERSION.PACK_ID.eq(packId).and(byStatus)
}

/** The binding predicate of [organisationId], narrowed to [status] when one is given. */
private fun bindingCondition(
    organisationId: UUID,
    status: RegulatoryBindingStatus?,
): Condition {
    val byStatus =
        status?.let { ORGANISATION_REGULATORY_BINDING.STATUS.eq(it.name) } ?: DSL.noCondition()
    return ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId).and(byStatus)
}

/** The row offset of [page]: `page * size`, widened so a large page number cannot overflow. */
private fun offsetOf(page: RegulatoryPageRequest): Long = page.page.toLong() * page.size

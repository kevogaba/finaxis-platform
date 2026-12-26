package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ShareProductVersionRecord
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.domain.ShareRefundRule
import com.finaxis.platform.shares.domain.ShareVersionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** `share_product_version` (`V101`), read with its product's currency; tenant-scoped throughout. */
@Component
class JooqShareProductVersionStore(
    private val dsl: DSLContext,
) : ShareProductVersionStore {
    override fun insert(
        product: ShareProduct,
        terms: ShareTerms,
        proposedBy: UUID,
    ): ShareProductVersion {
        val now = DSL.currentOffsetDateTime()
        val row =
            dsl
                .insertInto(SHARE_PRODUCT_VERSION)
                .set(SHARE_PRODUCT_VERSION.ORGANISATION_ID, product.organisationId)
                .set(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID, product.id)
                .set(SHARE_PRODUCT_VERSION.VERSION_NUMBER, nextNumber(product))
                .set(SHARE_PRODUCT_VERSION.STATUS, ShareVersionStatus.PENDING.name)
                .set(SHARE_PRODUCT_VERSION.PAR_VALUE, terms.parValue)
                .set(SHARE_PRODUCT_VERSION.MINIMUM_PAID, terms.minimumPaid)
                .set(SHARE_PRODUCT_VERSION.TRANSFERABLE, terms.transferable)
                .set(SHARE_PRODUCT_VERSION.REFUND_RULE, terms.refundRule.name)
                .set(SHARE_PRODUCT_VERSION.SEIZABLE_ON_DEFAULT, terms.seizableOnDefault)
                .set(SHARE_PRODUCT_VERSION.MAPPING_SET_ID, terms.mappingSetId)
                .set(
                    SHARE_PRODUCT_VERSION.REGULATOR_APPROVAL_REFERENCE,
                    terms.regulatorApprovalReference,
                ).set(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM, terms.effectiveFrom)
                .set(SHARE_PRODUCT_VERSION.PROPOSED_BY, proposedBy)
                .set(SHARE_PRODUCT_VERSION.PROPOSED_AT, now)
                .set(SHARE_PRODUCT_VERSION.CREATED_AT, now)
                .set(SHARE_PRODUCT_VERSION.CREATED_BY, proposedBy)
                .set(SHARE_PRODUCT_VERSION.UPDATED_AT, now)
                .set(SHARE_PRODUCT_VERSION.UPDATED_BY, proposedBy)
                .returning()
                .fetchSingle()
        return toVersion(row, product.currencyCode)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): ShareProductVersion? = fetchOne(organisationId, SHARE_PRODUCT_VERSION.ID.eq(id), forUpdate)

    override fun approved(
        organisationId: UUID,
        productId: UUID,
        forUpdate: Boolean,
    ): ShareProductVersion? =
        fetchOne(
            organisationId,
            SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID
                .eq(productId)
                .and(SHARE_PRODUCT_VERSION.STATUS.eq(ShareVersionStatus.APPROVED.name)),
            forUpdate,
        )

    override fun inForce(
        organisationId: UUID,
        productIds: Set<UUID>,
        date: LocalDate,
    ): Map<UUID, ShareProductVersion> {
        if (productIds.isEmpty()) return emptyMap()
        val governs =
            SHARE_PRODUCT_VERSION.STATUS
                .`in`(ShareVersionStatus.APPROVED.name, ShareVersionStatus.SUPERSEDED.name)
                .and(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM.le(date))
                .and(
                    SHARE_PRODUCT_VERSION.EFFECTIVE_TO.isNull
                        .or(SHARE_PRODUCT_VERSION.EFFECTIVE_TO.ge(date)),
                )
        return select(
            organisationId,
            SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.`in`(productIds).and(governs),
        ).fetch { toVersion(it.value1(), checkNotNull(it.value2())) }
            .associateBy { it.shareProductId }
    }

    override fun inForceWhen(
        product: ShareProduct,
        date: LocalDate,
        moment: Instant,
    ): ShareProductVersion? =
        select(
            product.organisationId,
            SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID
                .eq(product.id)
                .and(
                    SHARE_PRODUCT_VERSION.STATUS.`in`(
                        ShareVersionStatus.APPROVED.name,
                        ShareVersionStatus.SUPERSEDED.name,
                    ),
                ).and(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM.le(date))
                .and(SHARE_PRODUCT_VERSION.DECIDED_AT.le(moment.atOffset(ZoneOffset.UTC))),
        ).orderBy(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM.desc())
            .limit(1)
            .fetchOne { toVersion(it.value1(), checkNotNull(it.value2())) }

    override fun decide(
        organisationId: UUID,
        id: UUID,
        to: ShareVersionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(SHARE_PRODUCT_VERSION)
            .set(SHARE_PRODUCT_VERSION.STATUS, to.name)
            .set(SHARE_PRODUCT_VERSION.DECIDED_BY, actorId)
            .set(
                SHARE_PRODUCT_VERSION.SELF_APPROVED,
                DSL.condition(to == ShareVersionStatus.APPROVED).and(
                    SHARE_PRODUCT_VERSION.PROPOSED_BY.eq(actorId),
                ),
            ).set(SHARE_PRODUCT_VERSION.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_PRODUCT_VERSION.DECISION_REASON, reason)
            .set(SHARE_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(SHARE_PRODUCT_VERSION.ROW_VERSION, SHARE_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_PRODUCT_VERSION.ID.eq(id))
            .and(SHARE_PRODUCT_VERSION.STATUS.eq(ShareVersionStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(SHARE_PRODUCT_VERSION)
            .set(SHARE_PRODUCT_VERSION.STATUS, ShareVersionStatus.SUPERSEDED.name)
            .set(SHARE_PRODUCT_VERSION.EFFECTIVE_TO, effectiveTo)
            .set(SHARE_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(SHARE_PRODUCT_VERSION.ROW_VERSION, SHARE_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_PRODUCT_VERSION.ID.eq(id))
            .and(SHARE_PRODUCT_VERSION.STATUS.eq(ShareVersionStatus.APPROVED.name))
            .execute() == 1

    override fun list(
        organisationId: UUID,
        productId: UUID,
        page: Int,
        size: Int,
    ): SharePage<ShareProductVersion> {
        val ofProduct = SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.eq(productId)
        return SharePage(
            items =
                select(organisationId, ofProduct)
                    .orderBy(SHARE_PRODUCT_VERSION.VERSION_NUMBER.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toVersion(it.value1(), checkNotNull(it.value2())) },
            totalItems =
                dsl
                    .fetchCount(
                        SHARE_PRODUCT_VERSION,
                        SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId).and(ofProduct),
                    ).toLong(),
        )
    }

    private fun nextNumber(product: ShareProduct): Int =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.max(SHARE_PRODUCT_VERSION.VERSION_NUMBER), 0).plus(1))
                .from(SHARE_PRODUCT_VERSION)
                .where(SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(product.organisationId))
                .and(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.eq(product.id))
                .fetchSingle()
                .value1(),
        )

    private fun select(
        organisationId: UUID,
        condition: Condition,
    ) = dsl
        .select(SHARE_PRODUCT_VERSION, SHARE_PRODUCT.CURRENCY_CODE)
        .from(SHARE_PRODUCT_VERSION)
        .join(SHARE_PRODUCT)
        .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_PRODUCT_VERSION.ORGANISATION_ID))
        .and(SHARE_PRODUCT.ID.eq(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID))
        .where(SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
        .and(condition)

    private fun fetchOne(
        organisationId: UUID,
        condition: Condition,
        forUpdate: Boolean,
    ): ShareProductVersion? {
        val select = select(organisationId, condition)
        val row =
            if (forUpdate) {
                select.forUpdate().of(SHARE_PRODUCT_VERSION).fetchOne()
            } else {
                select.fetchOne()
            }
        return row?.let { toVersion(it.value1(), checkNotNull(it.value2())) }
    }

    private fun toVersion(
        row: ShareProductVersionRecord,
        currencyCode: String,
    ) = ShareProductVersion(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        shareProductId = checkNotNull(row.shareProductId),
        currencyCode = currencyCode,
        versionNumber = checkNotNull(row.versionNumber),
        status = ShareVersionStatus.valueOf(checkNotNull(row.status)),
        terms =
            ShareTerms(
                effectiveFrom = checkNotNull(row.effectiveFrom),
                parValue = checkNotNull(row.parValue),
                minimumPaid = checkNotNull(row.minimumPaid),
                transferable = checkNotNull(row.transferable),
                refundRule = ShareRefundRule.valueOf(checkNotNull(row.refundRule)),
                seizableOnDefault = checkNotNull(row.seizableOnDefault),
                mappingSetId = checkNotNull(row.mappingSetId),
                regulatorApprovalReference = row.regulatorApprovalReference,
            ),
        effectiveTo = row.effectiveTo,
        proposedBy = checkNotNull(row.proposedBy),
        proposedAt = checkNotNull(row.proposedAt).toInstant(),
        decidedBy = row.decidedBy,
        decidedAt = row.decidedAt?.toInstant(),
        decisionReason = row.decisionReason,
        rowVersion = checkNotNull(row.rowVersion),
    )
}

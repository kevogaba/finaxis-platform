package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.shares.application.buildup.CompulsoryMinimum
import com.finaxis.platform.shares.application.buildup.PaidShares
import com.finaxis.platform.shares.application.buildup.ShareBuildupStore
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareVersionStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Repository
import java.time.LocalDate
import java.util.UUID

/** [ShareBuildupStore] over `share_product_version`, `share_account` and `share_balance`. */
@Repository
class JooqShareBuildupStore(
    private val dsl: DSLContext,
) : ShareBuildupStore {
    override fun compulsoryMinimum(
        organisationId: UUID,
        date: LocalDate,
    ): CompulsoryMinimum? =
        dsl
            .select(
                SHARE_PRODUCT.ID,
                SHARE_PRODUCT_VERSION.MINIMUM_PAID,
                SHARE_PRODUCT.CURRENCY_CODE,
            ).from(SHARE_PRODUCT_VERSION)
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_PRODUCT_VERSION.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID))
            .where(SHARE_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_PRODUCT.SHARE_CLASS.eq(ShareClass.COMPULSORY.name))
            .and(
                SHARE_PRODUCT_VERSION.STATUS.`in`(
                    ShareVersionStatus.APPROVED.name,
                    ShareVersionStatus.SUPERSEDED.name,
                ),
            ).and(SHARE_PRODUCT_VERSION.EFFECTIVE_FROM.le(date))
            .and(
                SHARE_PRODUCT_VERSION.EFFECTIVE_TO.isNull
                    .or(SHARE_PRODUCT_VERSION.EFFECTIVE_TO.ge(date)),
            ).orderBy(SHARE_PRODUCT_VERSION.MINIMUM_PAID.desc(), SHARE_PRODUCT.ID)
            .limit(1)
            .fetchOne { (product, amount, currency) ->
                CompulsoryMinimum(
                    checkNotNull(product),
                    checkNotNull(amount),
                    checkNotNull(currency),
                )
            }

    override fun paidBy(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, PaidShares> =
        dsl
            .select(
                SHARE_ACCOUNT.MEMBER_ID,
                DSL.sum(SHARE_BALANCE.PAID_AMOUNT),
                DSL.min(SHARE_ACCOUNT.BUILDUP_STARTS_ON),
            ).from(SHARE_ACCOUNT)
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
            .join(SHARE_BALANCE)
            .on(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(SHARE_ACCOUNT.ID))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_ACCOUNT.MEMBER_ID.`in`(memberIds))
            .and(SHARE_PRODUCT.SHARE_CLASS.eq(ShareClass.COMPULSORY.name))
            .groupBy(SHARE_ACCOUNT.MEMBER_ID)
            .fetch()
            .associate { (member, paid, since) ->
                checkNotNull(member) to PaidShares(checkNotNull(paid), since)
            }
}

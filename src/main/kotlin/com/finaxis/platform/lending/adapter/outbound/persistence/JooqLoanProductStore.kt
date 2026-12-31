package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanProductRecord
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.product.CreateLoanProductCommand
import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductOverview
import com.finaxis.platform.lending.application.product.LoanProductStore
import com.finaxis.platform.lending.domain.DecisionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `loan_product` (`V139`), always within one tenant. */
@Component
class JooqLoanProductStore(
    private val dsl: DSLContext,
) : LoanProductStore {
    override fun insert(
        organisationId: UUID,
        command: CreateLoanProductCommand,
        currencyCode: String,
        actorId: UUID,
    ): LoanProduct {
        val now = DSL.currentOffsetDateTime()
        return toProduct(
            dsl
                .insertInto(LOAN_PRODUCT)
                .set(LOAN_PRODUCT.ORGANISATION_ID, organisationId)
                .set(LOAN_PRODUCT.CODE, command.code)
                .set(LOAN_PRODUCT.NAME, command.name)
                .set(LOAN_PRODUCT.CURRENCY_CODE, currencyCode)
                .set(LOAN_PRODUCT.CREATED_AT, now)
                .set(LOAN_PRODUCT.CREATED_BY, actorId)
                .set(LOAN_PRODUCT.UPDATED_AT, now)
                .set(LOAN_PRODUCT.UPDATED_BY, actorId)
                .returning()
                .fetchSingle(),
        )
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanProduct? =
        dsl
            .selectFrom(LOAN_PRODUCT)
            .where(LOAN_PRODUCT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_PRODUCT.ID.eq(id))
            .fetchOne()
            ?.let(::toProduct)

    override fun findByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, LoanProduct> =
        dsl
            .selectFrom(LOAN_PRODUCT)
            .where(LOAN_PRODUCT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_PRODUCT.CODE.`in`(codes))
            .fetch(::toProduct)
            .associateBy { it.code }

    override fun overview(
        organisationId: UUID,
        id: UUID,
        date: LocalDate?,
    ): LoanProductOverview? =
        select(date)
            .where(LOAN_PRODUCT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_PRODUCT.ID.eq(id))
            .fetchOne()
            ?.let(::toOverview)

    override fun list(
        organisationId: UUID,
        date: LocalDate?,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductOverview> {
        val own = LOAN_PRODUCT.ORGANISATION_ID.eq(organisationId)
        return LendingPage(
            items =
                select(date)
                    .where(own)
                    .orderBy(LOAN_PRODUCT.CODE)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toOverview),
            totalItems = dsl.fetchCount(LOAN_PRODUCT, own).toLong(),
        )
    }

    private fun select(date: LocalDate?) =
        dsl
            .select(LOAN_PRODUCT.fields().toList() + inForce(date) + PENDING_ID)
            .from(LOAN_PRODUCT)

    /** At most one version applies on a day (`ex_loan_product_version_no_overlap`). */
    private fun inForce(date: LocalDate?): Field<UUID?> {
        val version = LOAN_PRODUCT_VERSION
        return versionWhere(
            if (date == null) {
                DSL.falseCondition()
            } else {
                DSL.and(
                    version.STATUS.`in`(
                        DecisionStatus.APPROVED.name,
                        DecisionStatus.SUPERSEDED.name,
                    ),
                    version.EFFECTIVE_FROM.le(date),
                    version.EFFECTIVE_TO.isNull.or(version.EFFECTIVE_TO.ge(date)),
                )
            },
        ).`as`(IN_FORCE)
    }

    private fun toOverview(row: Record) =
        LoanProductOverview(
            product = toProduct(row.into(LOAN_PRODUCT)),
            versionInForceId = row.get(IN_FORCE, UUID::class.java),
            pendingVersionId = row.get(PENDING_ID),
        )

    private fun toProduct(row: LoanProductRecord) =
        LoanProduct(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            code = checkNotNull(row.code),
            name = checkNotNull(row.name),
            currencyCode = checkNotNull(row.currencyCode),
        )

    private companion object {
        const val IN_FORCE = "in_force_id"

        val PENDING_ID: Field<UUID?> =
            versionWhere(LOAN_PRODUCT_VERSION.STATUS.eq(DecisionStatus.PENDING.name))
                .`as`("pending_id")

        fun versionWhere(condition: Condition): Field<UUID?> =
            DSL.field(
                DSL
                    .select(LOAN_PRODUCT_VERSION.ID)
                    .from(LOAN_PRODUCT_VERSION)
                    .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(LOAN_PRODUCT.ORGANISATION_ID))
                    .and(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID.eq(LOAN_PRODUCT.ID))
                    .and(condition),
            )
    }
}

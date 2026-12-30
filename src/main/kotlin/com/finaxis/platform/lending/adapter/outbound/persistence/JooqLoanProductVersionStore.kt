package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanChargeRecord
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_CHARGE
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.ChargeRole
import com.finaxis.platform.lending.domain.ChargeTiming
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LoanCharge
import com.finaxis.platform.lending.domain.LoanTerms
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `loan_product_version` and `loan_charge` (`V139`), always within one tenant. */
@Component
class JooqLoanProductVersionStore(
    private val dsl: DSLContext,
) : LoanProductVersionStore {
    override fun insert(
        product: LoanProduct,
        terms: LoanTerms,
        proposedBy: UUID,
    ): LoanProductVersion {
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(LOAN_PRODUCT_VERSION)
                    .set(LoanTermsRow.of(terms))
                    .set(LOAN_PRODUCT_VERSION.ORGANISATION_ID, product.organisationId)
                    .set(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID, product.id)
                    .set(LOAN_PRODUCT_VERSION.VERSION_NUMBER, nextNumber(product))
                    .set(LOAN_PRODUCT_VERSION.STATUS, DecisionStatus.PENDING.name)
                    .set(LOAN_PRODUCT_VERSION.PROPOSED_BY, proposedBy)
                    .set(LOAN_PRODUCT_VERSION.PROPOSED_AT, now)
                    .set(LOAN_PRODUCT_VERSION.CREATED_AT, now)
                    .set(LOAN_PRODUCT_VERSION.CREATED_BY, proposedBy)
                    .set(LOAN_PRODUCT_VERSION.UPDATED_AT, now)
                    .set(LOAN_PRODUCT_VERSION.UPDATED_BY, proposedBy)
                    .returning(LOAN_PRODUCT_VERSION.ID)
                    .fetchSingle()
                    .id,
            )
        dsl
            .batch(terms.charges.map { insertCharge(product.organisationId, id, it, proposedBy) })
            .execute()
        return checkNotNull(find(product.organisationId, id, forUpdate = false))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): LoanProductVersion? = fetchOne(organisationId, LOAN_PRODUCT_VERSION.ID.eq(id), forUpdate)

    override fun approved(
        organisationId: UUID,
        productId: UUID,
        forUpdate: Boolean,
    ): LoanProductVersion? =
        fetchOne(
            organisationId,
            LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID
                .eq(productId)
                .and(LOAN_PRODUCT_VERSION.STATUS.eq(DecisionStatus.APPROVED.name)),
            forUpdate,
        )

    override fun inForce(
        organisationId: UUID,
        productId: UUID,
        date: LocalDate,
    ): LoanProductVersion? =
        fetchOne(
            organisationId,
            DSL.and(
                LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID.eq(productId),
                LOAN_PRODUCT_VERSION.STATUS.`in`(
                    DecisionStatus.APPROVED.name,
                    DecisionStatus.SUPERSEDED.name,
                ),
                LOAN_PRODUCT_VERSION.EFFECTIVE_FROM.le(date),
                LOAN_PRODUCT_VERSION.EFFECTIVE_TO.isNull
                    .or(LOAN_PRODUCT_VERSION.EFFECTIVE_TO.ge(date)),
            ),
            forUpdate = false,
        )

    override fun decide(
        version: LoanProductVersion,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean =
        dsl
            .update(LOAN_PRODUCT_VERSION)
            .set(LOAN_PRODUCT_VERSION.STATUS, to.name)
            .set(LOAN_PRODUCT_VERSION.DECIDED_BY, actorId)
            .set(LOAN_PRODUCT_VERSION.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_PRODUCT_VERSION.DECISION_REASON, reason)
            .set(
                LOAN_PRODUCT_VERSION.SELF_APPROVED,
                version.decision.approvedByProposer(to, actorId),
            ).set(LOAN_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(LOAN_PRODUCT_VERSION.ROW_VERSION, LOAN_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(version.organisationId))
            .and(LOAN_PRODUCT_VERSION.ID.eq(version.id))
            .and(LOAN_PRODUCT_VERSION.STATUS.eq(DecisionStatus.PENDING.name))
            .execute() == 1

    override fun supersede(
        version: LoanProductVersion,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(LOAN_PRODUCT_VERSION)
            .set(LOAN_PRODUCT_VERSION.STATUS, DecisionStatus.SUPERSEDED.name)
            .set(LOAN_PRODUCT_VERSION.EFFECTIVE_TO, effectiveTo)
            .set(LOAN_PRODUCT_VERSION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(LOAN_PRODUCT_VERSION.UPDATED_BY, actorId)
            .set(LOAN_PRODUCT_VERSION.ROW_VERSION, LOAN_PRODUCT_VERSION.ROW_VERSION.plus(1))
            .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(version.organisationId))
            .and(LOAN_PRODUCT_VERSION.ID.eq(version.id))
            .and(LOAN_PRODUCT_VERSION.STATUS.eq(DecisionStatus.APPROVED.name))
            .execute() == 1

    override fun list(
        organisationId: UUID,
        productId: UUID,
        page: Int,
        size: Int,
    ): LendingPage<LoanProductVersion> {
        val shown =
            LOAN_PRODUCT_VERSION.ORGANISATION_ID
                .eq(organisationId)
                .and(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID.eq(productId))
        val rows =
            select()
                .where(shown)
                .orderBy(LOAN_PRODUCT_VERSION.VERSION_NUMBER.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch()
        return LendingPage(
            items = withCharges(organisationId, rows),
            totalItems = dsl.fetchCount(LOAN_PRODUCT_VERSION, shown).toLong(),
        )
    }

    private fun fetchOne(
        organisationId: UUID,
        condition: Condition,
        forUpdate: Boolean,
    ): LoanProductVersion? {
        val select =
            select()
                .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(organisationId))
                .and(condition)
        val rows =
            (if (forUpdate) select.forUpdate().of(LOAN_PRODUCT_VERSION) else select).fetch()
        return withCharges(organisationId, rows).singleOrNull()
    }

    private fun select() =
        dsl
            .select(LOAN_PRODUCT_VERSION.fields().toList() + LOAN_PRODUCT.CURRENCY_CODE)
            .from(LOAN_PRODUCT_VERSION)
            .join(LOAN_PRODUCT)
            .on(LOAN_PRODUCT.ORGANISATION_ID.eq(LOAN_PRODUCT_VERSION.ORGANISATION_ID))
            .and(LOAN_PRODUCT.ID.eq(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID))

    private fun withCharges(
        organisationId: UUID,
        rows: List<Record>,
    ): List<LoanProductVersion> {
        val versions = rows.map { it.into(LOAN_PRODUCT_VERSION) }
        val charges =
            dsl
                .selectFrom(LOAN_CHARGE)
                .where(LOAN_CHARGE.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_CHARGE.LOAN_PRODUCT_VERSION_ID.`in`(versions.map { it.id }))
                .orderBy(LOAN_CHARGE.CODE)
                .fetch()
                .groupBy({ it.loanProductVersionId }, ::toCharge)
        return versions.zip(rows) { version, row ->
            toVersion(
                version,
                charges[version.id].orEmpty(),
                checkNotNull(row.get(LOAN_PRODUCT.CURRENCY_CODE)),
            )
        }
    }

    private fun nextNumber(product: LoanProduct): Int =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.max(LOAN_PRODUCT_VERSION.VERSION_NUMBER), 0).plus(1))
                .from(LOAN_PRODUCT_VERSION)
                .where(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(product.organisationId))
                .and(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID.eq(product.id))
                .fetchSingle()
                .value1(),
        )

    private fun insertCharge(
        organisationId: UUID,
        versionId: UUID,
        charge: LoanCharge,
        actorId: UUID,
    ) = dsl
        .insertInto(LOAN_CHARGE)
        .set(LOAN_CHARGE.ORGANISATION_ID, organisationId)
        .set(LOAN_CHARGE.LOAN_PRODUCT_VERSION_ID, versionId)
        .set(LOAN_CHARGE.CODE, charge.code)
        .set(LOAN_CHARGE.NAME, charge.name)
        .set(LOAN_CHARGE.BASIS, charge.basis.name)
        .set(LOAN_CHARGE.VALUE, charge.value)
        .set(LOAN_CHARGE.MINIMUM, charge.minimum)
        .set(LOAN_CHARGE.MAXIMUM, charge.maximum)
        .set(LOAN_CHARGE.TIMING, charge.timing.name)
        .set(LOAN_CHARGE.ROLE, charge.role.name)
        .set(LOAN_CHARGE.CREATED_AT, DSL.currentOffsetDateTime())
        .set(LOAN_CHARGE.CREATED_BY, actorId)

    private fun toCharge(row: LoanChargeRecord) =
        LoanCharge(
            code = checkNotNull(row.code),
            name = checkNotNull(row.name),
            basis = ChargeBasis.valueOf(checkNotNull(row.basis)),
            value = checkNotNull(row.value),
            minimum = row.minimum,
            maximum = row.maximum,
            timing = ChargeTiming.valueOf(checkNotNull(row.timing)),
            role = ChargeRole.valueOf(checkNotNull(row.role)),
        )

    private fun toVersion(
        row: LoanProductVersionRecord,
        charges: List<LoanCharge>,
        currencyCode: String,
    ) = LoanProductVersion(
        id = checkNotNull(row.id),
        organisationId = checkNotNull(row.organisationId),
        productId = checkNotNull(row.loanProductId),
        versionNumber = checkNotNull(row.versionNumber),
        currencyCode = currencyCode,
        terms = LoanTermsRow.toTerms(row, charges),
        effectiveTo = row.effectiveTo,
        decision =
            Decision(
                status = DecisionStatus.valueOf(checkNotNull(row.status)),
                proposedBy = checkNotNull(row.proposedBy),
                proposedAt = checkNotNull(row.proposedAt).toInstant(),
                decidedBy = row.decidedBy,
                decidedAt = row.decidedAt?.toInstant(),
                reason = row.decisionReason,
                selfApproved = checkNotNull(row.selfApproved),
            ),
        rowVersion = checkNotNull(row.rowVersion),
    )
}

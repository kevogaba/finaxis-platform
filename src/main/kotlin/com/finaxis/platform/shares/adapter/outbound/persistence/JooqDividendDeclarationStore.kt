package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.accounting.AppropriationDependants
import com.finaxis.platform.jooq.tables.records.DividendDeclarationRecord
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.DIVIDEND_PRODUCT_RATE
import com.finaxis.platform.shares.application.dividend.DividendApprovalTerms
import com.finaxis.platform.shares.application.dividend.DividendDecision
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.dividend.DividendDeclarationStore
import com.finaxis.platform.shares.application.dividend.DividendRate
import com.finaxis.platform.shares.application.dividend.DividendTerms
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.DividendBasis
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendEligibility
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `dividend_declaration` and `dividend_product_rate` (`V106`); tenant-scoped throughout. */
@Component
class JooqDividendDeclarationStore(
    private val dsl: DSLContext,
) : DividendDeclarationStore,
    AppropriationDependants {
    override fun insert(
        organisationId: UUID,
        appropriationId: UUID,
        terms: DividendTerms,
        actorId: UUID,
    ): DividendDeclaration {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.ORGANISATION_ID, organisationId)
            .set(DIVIDEND_DECLARATION.APPROPRIATION_ID, appropriationId)
            .set(DIVIDEND_DECLARATION.STATUS, DividendDeclarationStatus.DRAFT.name)
            .set(DIVIDEND_DECLARATION.BASIS, terms.basis.name)
            .set(DIVIDEND_DECLARATION.ELIGIBILITY, terms.eligibility.name)
            .set(DIVIDEND_DECLARATION.BYLAW_VERSION_ID, terms.bylawVersionId)
            .set(DIVIDEND_DECLARATION.REQUESTED_RUN, 1)
            .set(DIVIDEND_DECLARATION.CREATED_AT, now)
            .set(DIVIDEND_DECLARATION.CREATED_BY, actorId)
            .set(DIVIDEND_DECLARATION.UPDATED_AT, now)
            .set(DIVIDEND_DECLARATION.UPDATED_BY, actorId)
            .returning()
            .fetchSingle()
            .toDeclaration()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): DividendDeclaration? {
        val select =
            dsl
                .selectFrom(DIVIDEND_DECLARATION)
                .where(DIVIDEND_DECLARATION.ORGANISATION_ID.eq(organisationId))
                .and(DIVIDEND_DECLARATION.ID.eq(id))
        val row = if (forUpdate) select.forUpdate().fetchOne() else select.fetchOne()
        return row?.toDeclaration()
    }

    override fun page(
        organisationId: UUID,
        status: DividendDeclarationStatus?,
        page: Int,
        size: Int,
    ): SharePage<DividendDeclaration> {
        val matches =
            DIVIDEND_DECLARATION.ORGANISATION_ID
                .eq(organisationId)
                .and(status?.let { DIVIDEND_DECLARATION.STATUS.eq(it.name) } ?: DSL.noCondition())
        return SharePage(
            totalItems = dsl.fetchCount(DIVIDEND_DECLARATION, matches).toLong(),
            items =
                dsl
                    .selectFrom(DIVIDEND_DECLARATION)
                    .where(matches)
                    .orderBy(DIVIDEND_DECLARATION.CREATED_AT.desc(), DIVIDEND_DECLARATION.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toDeclaration() },
        )
    }

    override fun rates(
        organisationId: UUID,
        declarationIds: Set<UUID>,
    ): Map<UUID, List<DividendRate>> =
        dsl
            .selectFrom(DIVIDEND_PRODUCT_RATE)
            .where(DIVIDEND_PRODUCT_RATE.ORGANISATION_ID.eq(organisationId))
            .and(DIVIDEND_PRODUCT_RATE.DIVIDEND_DECLARATION_ID.`in`(declarationIds))
            .orderBy(DIVIDEND_PRODUCT_RATE.SHARE_PRODUCT_ID)
            .fetch()
            .groupBy(
                { checkNotNull(it.dividendDeclarationId) },
                { DividendRate(checkNotNull(it.shareProductId), checkNotNull(it.ratePercent)) },
            )

    override fun replaceRates(
        declaration: DividendDeclaration,
        rates: List<DividendRate>,
        actorId: UUID,
    ) {
        dsl
            .deleteFrom(DIVIDEND_PRODUCT_RATE)
            .where(DIVIDEND_PRODUCT_RATE.ORGANISATION_ID.eq(declaration.organisationId))
            .and(DIVIDEND_PRODUCT_RATE.DIVIDEND_DECLARATION_ID.eq(declaration.id))
            .execute()
        val now = DSL.currentOffsetDateTime()
        val insert =
            dsl.insertInto(
                DIVIDEND_PRODUCT_RATE,
                DIVIDEND_PRODUCT_RATE.ORGANISATION_ID,
                DIVIDEND_PRODUCT_RATE.DIVIDEND_DECLARATION_ID,
                DIVIDEND_PRODUCT_RATE.SHARE_PRODUCT_ID,
                DIVIDEND_PRODUCT_RATE.RATE_PERCENT,
                DIVIDEND_PRODUCT_RATE.CREATED_AT,
                DIVIDEND_PRODUCT_RATE.CREATED_BY,
                DIVIDEND_PRODUCT_RATE.UPDATED_AT,
                DIVIDEND_PRODUCT_RATE.UPDATED_BY,
            )
        rates
            .fold(insert) { rows, rate ->
                rows.values(
                    DSL.value(declaration.organisationId),
                    DSL.value(declaration.id),
                    DSL.value(rate.shareProductId),
                    DSL.value(rate.ratePercent),
                    now,
                    DSL.value(actorId),
                    now,
                    DSL.value(actorId),
                )
            }.execute()
    }

    override fun requestRun(
        declaration: DividendDeclaration,
        terms: DividendTerms,
        actorId: UUID,
    ): DividendDeclaration =
        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.REQUESTED_RUN, declaration.requestedRun + 1)
            .set(DIVIDEND_DECLARATION.BASIS, terms.basis.name)
            .set(DIVIDEND_DECLARATION.ELIGIBILITY, terms.eligibility.name)
            .set(DIVIDEND_DECLARATION.BYLAW_VERSION_ID, terms.bylawVersionId)
            .touched(declaration, actorId)

    override fun cancel(
        declaration: DividendDeclaration,
        actorId: UUID,
    ): DividendDeclaration =
        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.STATUS, DividendDeclarationStatus.CANCELLED.name)
            .touched(declaration, actorId)

    override fun restOn(
        organisationId: UUID,
        appropriationId: UUID,
    ): Boolean =
        dsl.fetchExists(
            DIVIDEND_DECLARATION,
            DIVIDEND_DECLARATION.ORGANISATION_ID
                .eq(organisationId)
                .and(DIVIDEND_DECLARATION.APPROPRIATION_ID.eq(appropriationId))
                .and(DIVIDEND_DECLARATION.STATUS.notIn(ENDED)),
        )

    private fun UpdateSetMoreStep<DividendDeclarationRecord>.touched(
        declaration: DividendDeclaration,
        actorId: UUID,
    ): DividendDeclaration =
        set(DIVIDEND_DECLARATION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DIVIDEND_DECLARATION.UPDATED_BY, actorId)
            .set(DIVIDEND_DECLARATION.ROW_VERSION, DIVIDEND_DECLARATION.ROW_VERSION.plus(1))
            .where(DIVIDEND_DECLARATION.ORGANISATION_ID.eq(declaration.organisationId))
            .and(DIVIDEND_DECLARATION.ID.eq(declaration.id))
            .and(DIVIDEND_DECLARATION.STATUS.eq(DividendDeclarationStatus.DRAFT.name))
            .returning()
            .fetchSingle()
            .toDeclaration()

    private companion object {
        val ENDED =
            listOf(
                DividendDeclarationStatus.CANCELLED.name,
                DividendDeclarationStatus.REVERSED.name,
            )
    }
}

internal fun DividendDeclarationRecord.toDeclaration() =
    DividendDeclaration(
        id = checkNotNull(id),
        organisationId = checkNotNull(organisationId),
        appropriationId = checkNotNull(appropriationId),
        status = DividendDeclarationStatus.valueOf(checkNotNull(status)),
        terms =
            DividendTerms(
                DividendBasis.valueOf(checkNotNull(basis)),
                DividendEligibility.valueOf(checkNotNull(eligibility)),
                checkNotNull(bylawVersionId),
            ),
        requestedRun = checkNotNull(requestedRun),
        computationRun = checkNotNull(computationRun),
        totalDeclared = totalDeclared,
        createdBy = checkNotNull(createdBy),
        createdAt = checkNotNull(createdAt).toInstant(),
        rowVersion = checkNotNull(rowVersion),
        decision =
            DividendDecision(
                regulatorApprovalReference = regulatorApprovalReference,
                capitalEvidenceDocumentId = capitalEvidenceDocumentId,
                submittedBy = submittedBy,
                submittedAt = submittedAt?.toInstant(),
                returnReason = returnReason,
                approvedBy = approvedBy,
                approvedAt = approvedAt?.toInstant(),
                selfApproved = checkNotNull(selfApproved),
                terms =
                    withholdingTaxPercent?.let {
                        DividendApprovalTerms(
                            it,
                            checkNotNull(packVersionId),
                            checkNotNull(deductsShareArrears),
                        )
                    },
                reversedBy = reversedBy,
                reversedAt = reversedAt?.toInstant(),
                reversalReason = reversalReason,
            ),
    )

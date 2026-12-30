package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.AppropriationDependants
import com.finaxis.platform.deposits.application.declaration.DeclaredTerms
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationStore
import com.finaxis.platform.deposits.application.declaration.InterestTax
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.InterestSource
import com.finaxis.platform.jooq.tables.records.RebateDeclarationRecord
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import org.jooq.DSLContext
import org.jooq.UpdateSetMoreStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `rebate_declaration` (`V131`); every statement names the tenant. */
@Component
class JooqInterestDeclarationStore(
    private val dsl: DSLContext,
) : InterestDeclarationStore,
    AppropriationDependants {
    override fun insert(
        scope: FamilyScope,
        productId: UUID,
        terms: DeclaredTerms,
        actorId: UUID,
    ): InterestDeclaration? {
        val now = DSL.currentOffsetDateTime()
        val insert =
            dsl
                .insertInto(REBATE_DECLARATION)
                .set(REBATE_DECLARATION.ORGANISATION_ID, scope.organisationId)
                .set(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID, productId)
                .set(REBATE_DECLARATION.DEPOSIT_FAMILY, scope.family.name)
                .set(REBATE_DECLARATION.KIND, terms.kind.name)
                .set(REBATE_DECLARATION.RATE_PERCENT, terms.ratePercent)
                .set(REBATE_DECLARATION.DECLARED_BY, actorId)
                .set(REBATE_DECLARATION.DECLARED_AT, now)
                .set(REBATE_DECLARATION.CREATED_AT, now)
                .set(REBATE_DECLARATION.CREATED_BY, actorId)
                .set(REBATE_DECLARATION.UPDATED_AT, now)
                .set(REBATE_DECLARATION.UPDATED_BY, actorId)
        val stated =
            when (terms) {
                is DeclaredTerms.Year -> {
                    insert
                        .set(REBATE_DECLARATION.STATUS, DeclarationStatus.DRAFT.name)
                        .set(REBATE_DECLARATION.INTEREST_SOURCE, terms.source.name)
                        .set(REBATE_DECLARATION.FISCAL_YEAR_ID, terms.fiscalYearId)
                        .set(REBATE_DECLARATION.YEAR_START_DATE, terms.startDate)
                        .set(REBATE_DECLARATION.YEAR_END_DATE, terms.endDate)
                        .set(REBATE_DECLARATION.BASIS, terms.basis.name)
                        .set(REBATE_DECLARATION.APPROPRIATION_ID, terms.appropriationId)
                }

                is DeclaredTerms.Interim -> {
                    insert
                        .set(REBATE_DECLARATION.STATUS, DeclarationStatus.PENDING.name)
                        .set(REBATE_DECLARATION.INTEREST_SOURCE, InterestSource.EXPENSE.name)
                        .set(REBATE_DECLARATION.EFFECTIVE_FROM, terms.effectiveFrom)
                }
            }
        return stated
            .onConflictDoNothing()
            .returning(REBATE_DECLARATION.ID)
            .fetchOne()
            ?.id
            ?.let { find(scope.organisationId, it) }
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): InterestDeclaration? {
        val select = dsl.selectDeclarations(organisationId, REBATE_DECLARATION.ID.eq(id))
        val row =
            if (forUpdate) {
                select.forUpdate().of(REBATE_DECLARATION).fetchOne()
            } else {
                select.fetchOne()
            }
        return row?.toDeclaration()
    }

    override fun computed(
        declaration: InterestDeclaration,
        total: BigDecimal,
    ) {
        update(declaration, declaration.declaredBy) {
            set(REBATE_DECLARATION.TOTAL_GROSS, total)
                .set(REBATE_DECLARATION.STATUS, DeclarationStatus.PENDING.name)
        }
    }

    override fun decide(
        declaration: InterestDeclaration,
        to: DeclarationStatus,
        actorId: UUID,
        reason: String?,
    ): InterestDeclaration =
        update(declaration, actorId) {
            set(REBATE_DECLARATION.STATUS, to.name)
                .set(REBATE_DECLARATION.DECIDED_BY, actorId)
                .set(REBATE_DECLARATION.DECIDED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_DECLARATION.DECISION_REASON, reason)
                .set(
                    REBATE_DECLARATION.SELF_APPROVED,
                    to == DeclarationStatus.APPROVED && actorId == declaration.declaredBy,
                )
        }

    override fun attachMinute(
        declaration: InterestDeclaration,
        documentId: UUID,
        actorId: UUID,
    ): InterestDeclaration =
        update(declaration, actorId) {
            set(REBATE_DECLARATION.MEETING_DOCUMENT_ID, documentId)
        }

    override fun advance(
        declaration: InterestDeclaration,
        to: DeclarationStatus,
        actorId: UUID,
        tax: InterestTax?,
    ): InterestDeclaration =
        update(declaration, actorId) {
            set(REBATE_DECLARATION.STATUS, to.name)
                .set(REBATE_DECLARATION.WITHHOLDING_TAX_PERCENT, tax?.percent)
                .set(REBATE_DECLARATION.PACK_VERSION_ID, tax?.packVersionId)
        }

    override fun reverse(
        declaration: InterestDeclaration,
        on: LocalDate,
        reason: String,
        actorId: UUID,
    ): InterestDeclaration =
        update(declaration, actorId) {
            set(REBATE_DECLARATION.STATUS, DeclarationStatus.REVERSED.name)
                .set(REBATE_DECLARATION.REVERSED_BY, actorId)
                .set(REBATE_DECLARATION.REVERSED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_DECLARATION.REVERSED_ON, on)
                .set(REBATE_DECLARATION.REVERSAL_REASON, reason)
        }

    override fun restOn(
        organisationId: UUID,
        appropriationId: UUID,
    ): Boolean =
        dsl.fetchExists(
            REBATE_DECLARATION,
            REBATE_DECLARATION.ORGANISATION_ID
                .eq(organisationId)
                .and(REBATE_DECLARATION.APPROPRIATION_ID.eq(appropriationId))
                .and(REBATE_DECLARATION.STATUS.notIn(ENDED)),
        )

    private fun update(
        declaration: InterestDeclaration,
        actorId: UUID,
        change: UpdateSetMoreStep<RebateDeclarationRecord>.() ->
        UpdateSetMoreStep<RebateDeclarationRecord>,
    ): InterestDeclaration {
        val updated =
            dsl
                .update(REBATE_DECLARATION)
                .set(REBATE_DECLARATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_DECLARATION.UPDATED_BY, actorId)
                .set(REBATE_DECLARATION.ROW_VERSION, REBATE_DECLARATION.ROW_VERSION.plus(1))
                .change()
                .where(REBATE_DECLARATION.ORGANISATION_ID.eq(declaration.organisationId))
                .and(REBATE_DECLARATION.ID.eq(declaration.id))
                .execute()
        check(updated == 1) { "The declaration is locked by its caller." }
        return checkNotNull(find(declaration.organisationId, declaration.id))
    }

    private companion object {
        val ENDED =
            setOf(
                DeclarationStatus.REJECTED.name,
                DeclarationStatus.WITHDRAWN.name,
                DeclarationStatus.REVERSED.name,
            )
    }
}

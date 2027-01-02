package com.finaxis.platform.creditrisk.adapter.outbound.persistence

import com.finaxis.platform.creditrisk.application.CreditRiskPage
import com.finaxis.platform.creditrisk.application.guarantee.Guarantee
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeExposure
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeFilter
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeProposal
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeStore
import com.finaxis.platform.creditrisk.application.guarantee.GuaranteeTerms
import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.jooq.tables.records.GuaranteeRecord
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.lending.GuaranteeReleaseRule
import com.finaxis.platform.lending.SecuredCredit
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/** `guarantee` (`V150`), always within one tenant. */
@Component
class JooqGuaranteeStore(
    private val dsl: DSLContext,
) : GuaranteeStore {
    override fun insert(
        id: UUID,
        credit: SecuredCredit,
        terms: GuaranteeTerms,
        acknowledgementId: UUID,
        actorId: UUID,
    ): Guarantee {
        val now = DSL.currentOffsetDateTime()
        val insert =
            dsl
                .insertInto(GUARANTEE)
                .set(GUARANTEE.ID, id)
                .set(GUARANTEE.ORGANISATION_ID, credit.organisationId)
                .set(GUARANTEE.GUARANTOR_MEMBER_ID, terms.guarantorId)
                .set(GUARANTEE.BORROWER_MEMBER_ID, terms.borrowerId)
                .set(GUARANTEE.LOAN_APPLICATION_ID, credit.applicationId)
                .set(GUARANTEE.LOAN_ACCOUNT_ID, credit.loanId)
                .set(GUARANTEE.BRANCH_ID, terms.branchId)
                .set(GUARANTEE.CURRENCY_CODE, terms.currencyCode)
                .set(GUARANTEE.AMOUNT, terms.amount)
                .set(GUARANTEE.RELEASE_RULE, terms.releaseRule.name)
                .set(GUARANTEE.STATUS, GuaranteeStatus.REQUESTED.name)
                .set(GUARANTEE.MEMBER_ACKNOWLEDGEMENT_ID, acknowledgementId)
                .set(GUARANTEE.CREATED_AT, now)
                .set(GUARANTEE.CREATED_BY, actorId)
                .set(GUARANTEE.UPDATED_AT, now)
                .set(GUARANTEE.UPDATED_BY, actorId)
        val whole =
            terms.replacesId?.let {
                insert
                    .set(GUARANTEE.REPLACES_GUARANTEE_ID, it)
                    .set(GUARANTEE.PROPOSED_BY, actorId)
                    .set(GUARANTEE.PROPOSED_AT, now)
            } ?: insert
        whole.execute()
        return checkNotNull(find(credit.organisationId, id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): Guarantee? {
        val select =
            dsl
                .selectFrom(GUARANTEE)
                .where(GUARANTEE.ORGANISATION_ID.eq(organisationId))
                .and(GUARANTEE.ID.eq(id))
        return (if (forUpdate) select.forUpdate() else select).fetchOne(::toGuarantee)
    }

    override fun liveOf(
        credit: SecuredCredit,
        forUpdate: Boolean,
    ): List<Guarantee> {
        val subject =
            DSL.or(
                listOfNotNull(
                    credit.applicationId?.let(GUARANTEE.LOAN_APPLICATION_ID::eq),
                    credit.loanId?.let(GUARANTEE.LOAN_ACCOUNT_ID::eq),
                ),
            )
        val select =
            dsl
                .selectFrom(GUARANTEE)
                .where(live(credit.organisationId))
                .and(subject)
                .orderBy(GUARANTEE.ID)
        return (if (forUpdate) select.forUpdate() else select).fetch(::toGuarantee)
    }

    override fun liveBy(
        organisationId: UUID,
        guarantorIds: Set<UUID>,
    ): List<Guarantee> =
        dsl
            .selectFrom(GUARANTEE)
            .where(live(organisationId))
            .and(GUARANTEE.GUARANTOR_MEMBER_ID.`in`(guarantorIds))
            .orderBy(GUARANTEE.ID)
            .fetch(::toGuarantee)

    override fun list(
        organisationId: UUID,
        filter: GuaranteeFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): CreditRiskPage<Guarantee> {
        val shown =
            DSL.and(
                listOfNotNull(
                    GUARANTEE.ORGANISATION_ID.eq(organisationId),
                    branches?.let(GUARANTEE.BRANCH_ID::`in`),
                    filter.guarantorId?.let(GUARANTEE.GUARANTOR_MEMBER_ID::eq),
                    filter.borrowerId?.let(GUARANTEE.BORROWER_MEMBER_ID::eq),
                    filter.applicationId?.let(GUARANTEE.LOAN_APPLICATION_ID::eq),
                    filter.loanId?.let(GUARANTEE.LOAN_ACCOUNT_ID::eq),
                    filter.status?.let { GUARANTEE.STATUS.eq(it.name) },
                ),
            )
        return CreditRiskPage(
            items =
                dsl
                    .selectFrom(GUARANTEE)
                    .where(shown)
                    .orderBy(GUARANTEE.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toGuarantee),
            totalItems = dsl.fetchCount(GUARANTEE, shown).toLong(),
        )
    }

    override fun update(
        changed: Guarantee,
        actorId: UUID,
    ): Guarantee {
        val approval = changed.proposal?.takeIf { it.approvedBy != null }
        val written =
            dsl
                .update(GUARANTEE)
                .set(GUARANTEE.LOAN_ACCOUNT_ID, changed.credit.loanId)
                .set(GUARANTEE.STATUS, changed.status.name)
                .set(GUARANTEE.SECURED_PRINCIPAL, changed.exposure.securedPrincipal)
                .set(GUARANTEE.EXPOSURE, changed.exposure.amount)
                .set(GUARANTEE.SHORTFALL, changed.exposure.shortfall)
                .set(GUARANTEE.ACTIVATED_ON, changed.activatedOn)
                .set(GUARANTEE.ENDED_ON, changed.endedOn)
                .set(GUARANTEE.APPROVED_BY, approval?.approvedBy)
                .set(GUARANTEE.APPROVED_AT, approval?.approvedAt?.atOffset(ZoneOffset.UTC))
                .set(GUARANTEE.SELF_APPROVED, approval?.selfApproved)
                .set(GUARANTEE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(GUARANTEE.UPDATED_BY, actorId)
                .set(GUARANTEE.ROW_VERSION, GUARANTEE.ROW_VERSION.plus(1))
                .where(GUARANTEE.ORGANISATION_ID.eq(changed.organisationId))
                .and(GUARANTEE.ID.eq(changed.id))
                .and(GUARANTEE.ROW_VERSION.eq(changed.rowVersion))
                .execute()
        check(written == 1) { "The locked guarantee was not written." }
        return checkNotNull(find(changed.organisationId, changed.id))
    }

    private fun live(organisationId: UUID): Condition =
        GUARANTEE.ORGANISATION_ID
            .eq(organisationId)
            .and(GUARANTEE.STATUS.`in`(GuaranteeStatus.LIVE.map { it.name }))

    private fun toGuarantee(row: GuaranteeRecord): Guarantee =
        Guarantee(
            id = checkNotNull(row.id),
            credit =
                SecuredCredit(
                    checkNotNull(row.organisationId),
                    row.loanApplicationId,
                    row.loanAccountId,
                ),
            terms =
                GuaranteeTerms(
                    guarantorId = checkNotNull(row.guarantorMemberId),
                    borrowerId = checkNotNull(row.borrowerMemberId),
                    branchId = checkNotNull(row.branchId),
                    currencyCode = checkNotNull(row.currencyCode),
                    amount = checkNotNull(row.amount),
                    releaseRule = GuaranteeReleaseRule.valueOf(checkNotNull(row.releaseRule)),
                    replacesId = row.replacesGuaranteeId,
                ),
            status = GuaranteeStatus.valueOf(checkNotNull(row.status)),
            acknowledgementId = row.memberAcknowledgementId,
            exposure =
                GuaranteeExposure(
                    row.securedPrincipal,
                    checkNotNull(row.exposure),
                    checkNotNull(row.shortfall),
                ),
            activatedOn = row.activatedOn,
            endedOn = row.endedOn,
            proposal = row.toProposal(),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )

    private fun GuaranteeRecord.toProposal(): GuaranteeProposal? =
        proposedBy?.let {
            GuaranteeProposal(
                proposedBy = it,
                proposedAt = checkNotNull(proposedAt).toInstant(),
                approvedBy = approvedBy,
                approvedAt = approvedAt?.toInstant(),
                selfApproved = selfApproved ?: false,
            )
        }
}

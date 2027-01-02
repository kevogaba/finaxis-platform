package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY
import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY_STAGE
import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanDocumentService
import com.finaxis.platform.lending.application.applications.LoanFile
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LoanDocumentType
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants what waits for a decision in a tenant's lending set-up (#606, #605), as rows: a proposal
 * of a policy through the service would need a published pack, which says nothing about
 * segregation.
 */
class LendingResourceSeeder internal constructor(
    private val dsl: DSLContext,
    private val documents: LoanDocumentService,
    private val offered: OfferedLoanSeeder,
) {
    /** A policy, an entry of the insider register and a figure, all proposed by the admin. */
    internal fun seed(holder: ShareAccountSeeder.Holder): Map<ResourceKind, UUID> {
        val policy = policy(holder).also { stage(holder, it) }
        val rows = LoanProductRows(dsl)
        val product = rows.product(holder.organisation) { code = "SEG_LOAN" }
        val references = LoanProductRows.References(anyMappingSet(holder), policy)
        val version =
            rows.version(product, references, holder.admin, holder.today) {
                // The amount the suite asks the calculator about.
                amountMax = BigDecimal("1000")
            }
        rows.charge(version)
        val application = application(holder, version.id!!)
        val paidInPart = offered.paidInPart(holder, version.id!!, policy)
        val loan = LoanAccountSeeder(dsl).seed(holder, version.id!!, paidInPart)
        dsl.seedLoanOpening(holder, product.id!!)
        val offer = offered.seed(holder, version.id!!, policy)
        return mapOf(
            ResourceKind.LOAN_APPROVAL_POLICY to policy,
            ResourceKind.LOAN_PRODUCT to product.id!!,
            ResourceKind.LOAN_PRODUCT_VERSION to version.id!!,
            ResourceKind.LOAN_INSIDER to insider(holder),
            ResourceKind.LOAN_APPLICATION to application,
            ResourceKind.OFFERED_LOAN_APPLICATION to offer,
            ResourceKind.DISBURSED_LOAN_APPLICATION to paidInPart,
            ResourceKind.LOAN_DOCUMENT to file(holder, application),
            ResourceKind.CORE_CAPITAL_FIGURE to figure(holder),
            ResourceKind.LOAN_CHANGE to
                dsl.seedLoanChange(holder, loan.getValue(ResourceKind.LOAN), offer),
        ) + loan
    }

    /** A mapping set of the tenant in any state; the row only refers to it. */
    private fun anyMappingSet(holder: ShareAccountSeeder.Holder): UUID =
        dsl
            .select(GL_ACCOUNT_MAPPING_SET.ID)
            .from(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(holder.organisation))
            .orderBy(GL_ACCOUNT_MAPPING_SET.CODE)
            .limit(1)
            .fetchSingle()
            .value1()!!

    private fun policy(holder: ShareAccountSeeder.Holder): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(APPROVAL_POLICY)
            .set(APPROVAL_POLICY.ORGANISATION_ID, holder.organisation)
            .set(APPROVAL_POLICY.CODE, "SEG_POLICY")
            .set(APPROVAL_POLICY.NAME, holder.marker)
            .set(APPROVAL_POLICY.VERSION_NUMBER, 1)
            .set(APPROVAL_POLICY.STATUS, "PENDING")
            .set(APPROVAL_POLICY.EFFECTIVE_FROM, holder.today)
            .set(APPROVAL_POLICY.PROPOSED_BY, holder.admin)
            .set(APPROVAL_POLICY.PROPOSED_AT, now)
            .set(APPROVAL_POLICY.CREATED_AT, now)
            .set(APPROVAL_POLICY.CREATED_BY, holder.admin)
            .set(APPROVAL_POLICY.UPDATED_AT, now)
            .set(APPROVAL_POLICY.UPDATED_BY, holder.admin)
            .returning(APPROVAL_POLICY.ID)
            .fetchSingle()
            .id!!
    }

    private fun stage(
        holder: ShareAccountSeeder.Holder,
        policy: UUID,
    ) {
        dsl
            .insertInto(APPROVAL_POLICY_STAGE)
            .set(APPROVAL_POLICY_STAGE.ORGANISATION_ID, holder.organisation)
            .set(APPROVAL_POLICY_STAGE.APPROVAL_POLICY_ID, policy)
            .set(APPROVAL_POLICY_STAGE.SEQUENCE, 1)
            .set(APPROVAL_POLICY_STAGE.STAGE_TYPE, "BOARD")
            .set(APPROVAL_POLICY_STAGE.BAND_FROM, BigDecimal.ZERO)
            .set(APPROVAL_POLICY_STAGE.FLAGS, emptyArray<String?>())
            .set(APPROVAL_POLICY_STAGE.SCOPE, "TENANT")
            .set(APPROVAL_POLICY_STAGE.QUORUM, 1)
            .set(APPROVAL_POLICY_STAGE.REJECTION_RULE, "ANY_REJECTS")
            .set(APPROVAL_POLICY_STAGE.USES_AUTHORITY_LIMIT, false)
            .set(APPROVAL_POLICY_STAGE.MAY_OVERRIDE_APPRAISAL, false)
            .set(APPROVAL_POLICY_STAGE.CREATED_AT, OffsetDateTime.now())
            .set(APPROVAL_POLICY_STAGE.CREATED_BY, holder.admin)
            .execute()
    }

    private fun insider(holder: ShareAccountSeeder.Holder): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(LOAN_INSIDER)
            .set(LOAN_INSIDER.ORGANISATION_ID, holder.organisation)
            .set(LOAN_INSIDER.MEMBER_ID, holder.member)
            .set(LOAN_INSIDER.CAPACITY, "BOARD")
            .set(LOAN_INSIDER.EFFECTIVE_FROM, holder.today)
            .set(LOAN_INSIDER.STATUS, "PENDING")
            .set(LOAN_INSIDER.PROPOSED_BY, holder.admin)
            .set(LOAN_INSIDER.PROPOSED_AT, now)
            .set(LOAN_INSIDER.CREATED_AT, now)
            .set(LOAN_INSIDER.CREATED_BY, holder.admin)
            .set(LOAN_INSIDER.UPDATED_AT, now)
            .set(LOAN_INSIDER.UPDATED_BY, holder.admin)
            .returning(LOAN_INSIDER.ID)
            .fetchSingle()
            .id!!
    }

    /** A draft that the admin wrote down for the holder's member. */
    private fun application(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
    ): UUID {
        val record = dsl.newRecord(LOAN_APPLICATION)
        val now = OffsetDateTime.now()
        record.organisationId = holder.organisation
        record.applicationNumber = 1
        record.origin = "STAFF"
        record.kind = "NEW"
        record.memberId = holder.member
        record.branchId = holder.branch
        record.capturedBy = holder.admin
        record.loanProductVersionId = version
        record.requestedAmount = BigDecimal("100")
        record.instalments = 6
        record.purpose = holder.marker
        record.status = "DRAFT"
        record.createdAt = now
        record.createdBy = holder.admin
        record.updatedAt = now
        record.updatedBy = holder.admin
        record.insert()
        return record.id!!
    }

    /** A real file, so that a tenant reads its own. */
    private fun file(
        holder: ShareAccountSeeder.Holder,
        application: UUID,
    ): UUID =
        TenantDataScope.within(holder.organisation) {
            documents
                .add(
                    LendingActor(holder.admin, holder.organisation),
                    LoanApplicationTarget(application, 0),
                    LoanDocumentType.OTHER,
                    LoanFile("%PDF-1.7 segregation".toByteArray(), "application/pdf"),
                ).documentId
        }

    private fun figure(holder: ShareAccountSeeder.Holder): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CORE_CAPITAL_FIGURE)
            .set(CORE_CAPITAL_FIGURE.ORGANISATION_ID, holder.organisation)
            .set(CORE_CAPITAL_FIGURE.AS_OF, holder.today)
            .set(CORE_CAPITAL_FIGURE.AMOUNT, BigDecimal("1000"))
            .set(CORE_CAPITAL_FIGURE.SOURCE_NOTE, holder.marker)
            .set(CORE_CAPITAL_FIGURE.STATUS, "PENDING")
            .set(CORE_CAPITAL_FIGURE.PROPOSED_BY, holder.admin)
            .set(CORE_CAPITAL_FIGURE.PROPOSED_AT, now)
            .set(CORE_CAPITAL_FIGURE.CREATED_AT, now)
            .set(CORE_CAPITAL_FIGURE.CREATED_BY, holder.admin)
            .set(CORE_CAPITAL_FIGURE.UPDATED_AT, now)
            .set(CORE_CAPITAL_FIGURE.UPDATED_BY, holder.admin)
            .returning(CORE_CAPITAL_FIGURE.ID)
            .fetchSingle()
            .id!!
    }
}

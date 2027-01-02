package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_STAGE
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanOfferCodec
import com.finaxis.platform.lending.application.applications.LoanReviewStore
import com.finaxis.platform.lending.domain.AppraisalFigures
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanAppraisal
import com.finaxis.platform.lending.domain.LoanOffer
import com.finaxis.platform.lending.domain.RunningLoans
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants a loan application that was appraised and offered (#608), so that a tenant reads its own
 * appraisal and offer. What the review came to goes through the stores, because both are kept
 * sealed or with a digest.
 */
internal class OfferedLoanSeeder(
    private val dsl: DSLContext,
    private val applications: LoanApplicationStore,
    private val reviews: LoanReviewStore,
    private val quotes: LoanApplicationQuotes,
    private val offers: LoanOfferCodec,
) {
    /** The offered application of the holder's member for [version], decided under [policy]. */
    fun seed(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        policy: UUID,
    ): UUID = offered(holder, version, policy, number = 2)

    /** One that was accepted, and of which the seeded loan is the first part (#610). */
    fun paidInPart(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        policy: UUID,
    ): UUID {
        val id = offered(holder, version, policy, number = 3)
        dsl
            .update(LOAN_APPLICATION)
            .set(LOAN_APPLICATION.STATUS, "DISBURSED")
            .set(LOAN_APPLICATION.ACCEPTANCE_METHOD, "SIGNED_AGREEMENT")
            .set(LOAN_APPLICATION.ACCEPTED_AT, OffsetDateTime.now())
            .set(LOAN_APPLICATION.ACCEPTANCE_RECORDED_BY, holder.admin)
            .where(LOAN_APPLICATION.ID.eq(id))
            .execute()
        // The stage at which the last decision was taken, which the outlook of a payout asks for.
        dsl.newRecord(LOAN_APPLICATION_STAGE).apply {
            organisationId = holder.organisation
            loanApplicationId = id
            round = 1
            sequence = 1
            stageType = "APPRAISAL"
            quorum = 1
            status = "PASSED"
            openedAt = OffsetDateTime.now()
            closedAt = openedAt
            createdAt = openedAt
            updatedAt = openedAt
            insert()
        }
        return id
    }

    private fun offered(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        policy: UUID,
        number: Long,
    ): UUID =
        TenantDataScope.within(holder.organisation) {
            val id = inReview(holder, version, policy, number)
            val before = checkNotNull(applications.find(holder.organisation, id))
            val quoted = quotes.of(before, before.amount, holder.today)
            val reviewed =
                reviews.review(
                    before.copy(
                        review =
                            before.review.copy(
                                appraisal = appraisal(holder),
                                appraisedBy = holder.admin,
                                approvedAmount = before.amount,
                                decidedOn = holder.today,
                            ),
                    ),
                    FIGURES,
                    holder.admin,
                )
            val content = LoanOffer.of(quoted.quote, quoted.version.terms, before.currencyCode)
            applications
                .changeStatus(
                    reviewed,
                    reviewed.copy(
                        status = LoanApplicationStatus.OFFERED,
                        offer = offers.seal(content, holder.today.plusDays(OFFER_DAYS)),
                    ),
                    holder.admin,
                ).id
        }

    private fun inReview(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        policy: UUID,
        number: Long,
    ): UUID {
        val record = dsl.newRecord(LOAN_APPLICATION)
        val now = OffsetDateTime.now()
        record.organisationId = holder.organisation
        record.applicationNumber = number
        record.origin = "STAFF"
        record.kind = "NEW"
        record.memberId = holder.member
        record.branchId = holder.branch
        record.capturedBy = holder.admin
        record.loanProductVersionId = version
        record.approvalPolicyId = policy
        record.requestedAmount = BigDecimal("200")
        record.instalments = 6
        record.purpose = holder.marker
        record.insiderDeclared = false
        record.creditConsent = true
        record.round = 1
        record.status = "IN_REVIEW"
        record.submittedBy = holder.admin
        record.submittedOn = holder.today
        record.decideBy = holder.today
        record.createdAt = now
        record.createdBy = holder.admin
        record.updatedAt = now
        record.updatedBy = holder.admin
        record.insert()
        return record.id!!
    }

    /** One without findings; the versions it names are only shown. */
    private fun appraisal(holder: ShareAccountSeeder.Holder) =
        LoanAppraisal(holder.today, holder.organisation, holder.organisation, emptyList())

    companion object {
        private const val OFFER_DAYS = 30L

        private val FIGURES =
            AppraisalFigures(
                monthlyIncome = BigDecimal("1000"),
                monthlyDeductions = BigDecimal.ZERO,
                otherInstalments = BigDecimal.ZERO,
                deposits = BigDecimal("500"),
                shareCapital = BigDecimal("500"),
                membershipMonths = 12,
                loans = RunningLoans(BigDecimal.ZERO, BigDecimal.ZERO, 0, false),
                coreCapital = BigDecimal("100000"),
            )

        /** The seeder over the beans of [context]. */
        fun of(context: ApplicationContext) =
            OfferedLoanSeeder(
                context.getBean(DSLContext::class.java),
                context.getBean(LoanApplicationStore::class.java),
                context.getBean(LoanReviewStore::class.java),
                context.getBean(LoanApplicationQuotes::class.java),
                context.getBean(LoanOfferCodec::class.java),
            )
    }
}

package com.finaxis.platform.segregation

import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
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
    ): UUID =
        TenantDataScope.within(holder.organisation) {
            val id = inReview(holder, version, policy)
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
    ): UUID {
        val record = dsl.newRecord(LOAN_APPLICATION)
        val now = OffsetDateTime.now()
        record.organisationId = holder.organisation
        record.applicationNumber = 2
        record.origin = "STAFF"
        record.kind = "NEW"
        record.memberId = holder.member
        record.branchId = holder.branch
        record.capturedBy = holder.admin
        record.loanProductVersionId = version
        record.approvalPolicyId = policy
        record.requestedAmount = BigDecimal("100")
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

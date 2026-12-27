package com.finaxis.platform.member.adapter.outbound.accounting

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.member.AdmissionFeeDue
import com.finaxis.platform.member.AdmissionFeeReceipt
import com.finaxis.platform.member.MemberAdmissionFee
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Posts the entrance fee through accounting (#544): the facts of event `MEMBER_ENTRANCE_FEE`, whose
 * posting rule the tenant owns. It names no account. This is the only member class that reaches
 * accounting.
 *
 * The source key holds the member, because accounting allows one posting per source module and key:
 * so a member pays one entrance fee, and a repeat replays the first journal.
 */
@Component
class LedgerMemberAdmissionFee(
    private val posting: PostingService,
    private val mappingSets: AccountMappingSets,
) : MemberAdmissionFee {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun takesFromReceipts(
        organisationId: UUID,
        mappingSetId: UUID?,
        date: LocalDate,
    ): Boolean =
        mappingSets.postsOnly(
            organisationId,
            ProductPosting(
                eventCode = EVENT_CODE,
                productClass = null,
                mappingSetId = mappingSetId,
                side = PostingSide.DEBIT,
            ),
            date,
            GlAccountDesignation.RECEIPTS_CLEARING,
        )

    @Transactional(propagation = Propagation.MANDATORY)
    override fun post(admission: AdmissionFeeDue): AdmissionFeeReceipt {
        val receipt =
            posting.post(
                PostFinancialFactsCommand(
                    context =
                        AccountingContext(
                            admission.organisationId,
                            admission.homeBranchId,
                            admission.actorId,
                        ),
                    source =
                        AccountingSourceReference(
                            sourceModule = SOURCE_MODULE,
                            sourceType = SOURCE_TYPE,
                            sourceId = admission.memberId,
                            idempotencyKey = "$KEY_PREFIX:${admission.memberId}",
                        ),
                    intent =
                        PostingIntent.Facts(
                            eventCode = EVENT_CODE,
                            facts =
                                listOf(
                                    FinancialFact(
                                        FACT_CODE,
                                        MonetaryAmount(admission.amount, admission.currencyCode),
                                    ),
                                ),
                            mappingSetId = admission.mappingSetId,
                        ),
                    // Stated, so that a repeat on a later day has the same fingerprint.
                    dates = PostingDateRequest(postingDate = admission.admittedOn),
                    // A journal is permanent: the number only, no name and no payment reference.
                    narrative = "Entrance fee ${admission.memberNumber}",
                ),
            )
        return AdmissionFeeReceipt(
            postingRequestId = receipt.postingRequestId,
            journalEntryId = receipt.journalEntryId,
            journalReference = receipt.journalReference,
            replayed = receipt.replayed,
        )
    }

    private companion object {
        const val SOURCE_MODULE = "member"
        const val SOURCE_TYPE = "MEMBER_ADMISSION"
        const val KEY_PREFIX = "entrance-fee"
        const val EVENT_CODE = "MEMBER_ENTRANCE_FEE"
        const val FACT_CODE = "ENTRANCE_FEE"
    }
}

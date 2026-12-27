package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.till.TillCash
import com.finaxis.platform.payments.domain.PaymentPostingEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** One amount of a posting, the position it moves and the branch it moves in. */
data class ReceiptFact(
    val code: String,
    val branchId: UUID,
    val position: String? = null,
)

/**
 * A posting of [amount] for a receipt or for held money, made in [branchId] by [actorId]. [key]
 * names it for good. Every fact is of the whole amount.
 */
data class ReceiptEntry(
    val organisationId: UUID,
    val actorId: UUID,
    val branchId: UUID,
    val event: PaymentPostingEvent,
    val mappingSetId: UUID,
    val sourceId: UUID,
    val key: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val facts: List<ReceiptFact>,
    val narrative: String,
) {
    override fun toString(): String = "ReceiptEntry(event=$event, key=$key)"
}

/**
 * Posts and undoes the ledger's side of receipts and held money (ADR 0067 M2), in its caller's
 * posting transaction and under a context the caller installed. It judges no permission.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ReceiptPosting(
    private val posting: PostingService,
    private val tenants: PaymentTenantLookup,
    private val mappingSets: AccountMappingSets,
) {
    /** The tenant's own set for what it holds, whose clearing account is the designated one. */
    fun tenantSet(organisationId: UUID): UUID =
        requireClearing(
            organisationId,
            tenants.paymentsMappingSetId(organisationId)
                ?: conflict(
                    PaymentErrors.MAPPING_SET_MISSING,
                    "The tenant setting payments_mapping_set_id is not set.",
                ),
        )

    /**
     * [mappingSetId], once it clears in the designated receipts clearing account: money that is
     * credited to one account and debited from another would never net to zero.
     */
    fun requireClearing(
        organisationId: UUID,
        mappingSetId: UUID,
    ): UUID {
        val designated =
            mappingSets.mapsDesignated(
                organisationId,
                mappingSetId,
                AccountRole.CLEARING,
                GlAccountDesignation.RECEIPTS_CLEARING,
            )
        if (!designated) {
            conflict(
                PaymentErrors.CLEARING_NOT_DESIGNATED,
                "The mapping set does not map CLEARING to the receipts clearing account.",
            )
        }
        return mappingSetId
    }

    /** Posts [entry]. */
    fun post(entry: ReceiptEntry): PostingReceipt =
        posting.post(
            PostFinancialFactsCommand(
                context = AccountingContext(entry.organisationId, entry.branchId, entry.actorId),
                source =
                    AccountingSourceReference(
                        sourceModule = TillCash.SOURCE_MODULE,
                        sourceType = entry.event.name,
                        sourceId = entry.sourceId,
                        idempotencyKey = entry.key,
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = entry.event.name,
                        facts =
                            entry.facts.map {
                                FinancialFact(
                                    code = it.code,
                                    amount = MonetaryAmount(entry.amount, entry.currencyCode),
                                    positionReference = it.position,
                                    branchId = it.branchId,
                                )
                            },
                        mappingSetId = entry.mappingSetId,
                    ),
                narrative = entry.narrative,
            ),
        )

    /** Undoes [journalId], which was posted in [branchId], and returns the journal that did. */
    fun reverse(
        organisationId: UUID,
        actorId: UUID,
        branchId: UUID,
        journalId: UUID,
        reason: String,
    ): UUID {
        val receipt =
            posting.reverseInTransaction(
                ReversePostingCommand(
                    context = AccountingContext(organisationId, branchId, actorId),
                    originalJournalEntryId = journalId,
                    reason = reason,
                    sourceModule = TillCash.SOURCE_MODULE,
                ),
            )
        check(!receipt.replayed) { "A posting that was still in force was reversed before." }
        return receipt.journalEntryId
    }
}

package com.finaxis.platform.deposits.application.charge

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** The same charge of a month taken from many accounts; [part] tells its postings apart. */
data class ChargePosting(
    val charge: MonthCharge,
    val amount: BigDecimal,
    val mappingSetId: UUID,
    val part: UUID,
) {
    override fun toString(): String = "ChargePosting(charge=$charge)"
}

/**
 * Posts the charges of many accounts as one amount in their branch, today and in the system's
 * name: nobody asked for them.
 */
@Component
class ChargeLedgerPosting(
    private val posting: PostingService,
) {
    /** Posts [posted], or returns the receipt of the posting it already made. */
    fun post(posted: ChargePosting): PostingReceipt {
        val (scope, kind, month) = posted.charge
        val event = DepositPostingEvent.SAVINGS_CHARGE.name
        val charge = kind.name.lowercase()
        // A job has no request, and accounting posts only for who it is posted by.
        return actingFor(scope.organisationId, SystemActor.ID, scope.branchId) {
            posting.post(
                PostFinancialFactsCommand(
                    context =
                        AccountingContext(scope.organisationId, scope.branchId, SystemActor.ID),
                    source =
                        AccountingSourceReference(
                            sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                            sourceType = event,
                            sourceId = scope.productId,
                            // An account is in one product and branch, and pays a month once.
                            idempotencyKey =
                                "${event.lowercase()}:$charge:$month:${posted.part}",
                        ),
                    intent =
                        PostingIntent.Facts(
                            eventCode = event,
                            facts =
                                listOf(
                                    FinancialFact(
                                        DepositLedgerPosting.DEPOSIT_FACT,
                                        MonetaryAmount(posted.amount, scope.currencyCode),
                                        positionReference = "$month",
                                    ),
                                ),
                            productClass = scope.productType.name,
                            mappingSetId = posted.mappingSetId,
                        ),
                    narrative = "Charges of savings accounts for $month",
                ),
            )
        }
    }
}

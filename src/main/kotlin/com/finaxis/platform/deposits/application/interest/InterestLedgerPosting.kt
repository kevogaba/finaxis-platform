package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An [amount] of [event] for the accounts of a run's scope; [part] tells its postings apart. */
data class InterestPosting(
    val run: InterestRun,
    val event: DepositPostingEvent,
    val amount: BigDecimal,
    val mappingSetId: UUID,
    val part: UUID? = null,
    val on: LocalDate = run.accruedOn,
    val actorId: UUID = SystemActor.ID,
) {
    override fun toString(): String = "InterestPosting(event=$event)"
}

/**
 * Posts the interest of many accounts as one amount, in their branch and dated on the day of the
 * run, which is over. Nobody asked for it, so it is posted in the system's name, unless a person
 * ended a term, which is dated on their day.
 */
@Component
class InterestLedgerPosting(
    private val posting: PostingService,
) {
    /** Posts [posted], or returns the receipt of the posting it already made. */
    fun post(posted: InterestPosting): PostingReceipt {
        val scope = posted.run.scope
        val command = commandOf(posted)
        // A person posts under their own request, which accounting checks.
        if (posted.actorId != SystemActor.ID) return posting.accrue(command)
        // A job has no request, and accounting posts only for who it is posted by.
        return actingFor(scope.organisationId, SystemActor.ID, scope.branchId) {
            posting.accrue(command)
        }
    }

    private fun commandOf(posted: InterestPosting): PostFinancialFactsCommand {
        val run = posted.run
        val scope = run.scope
        val part = posted.part?.let { ":$it" }.orEmpty()
        return PostFinancialFactsCommand(
            context = AccountingContext(scope.organisationId, scope.branchId, posted.actorId),
            source =
                AccountingSourceReference(
                    sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                    sourceType = posted.event.name,
                    sourceId = run.id,
                    idempotencyKey = "${posted.event.name.lowercase()}:${run.id}$part",
                ),
            intent =
                PostingIntent.Facts(
                    eventCode = posted.event.name,
                    facts =
                        listOf(
                            FinancialFact(
                                DepositLedgerPosting.DEPOSIT_FACT,
                                MonetaryAmount(posted.amount, scope.currencyCode),
                                positionReference = run.id.toString(),
                            ),
                        ),
                    productClass = scope.productType.name,
                    mappingSetId = posted.mappingSetId,
                ),
            narrative = "Interest of savings on ${posted.on}",
            dates = PostingDateRequest(posted.on, posted.on, posted.on),
        )
    }
}

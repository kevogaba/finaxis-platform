package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.InterestSource
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Who posts what for a [declaration], through which mapping set. */
data class DeclaredPostingContext(
    val declaration: InterestDeclaration,
    val mappingSetId: UUID,
    val actorId: UUID,
)

/** An [amount] of [event] in one branch; [key] tells the postings of a declaration apart. */
data class DeclaredAmount(
    val event: DepositPostingEvent,
    val branchId: UUID,
    val amount: BigDecimal,
    val key: String,
) {
    override fun toString(): String = "DeclaredAmount(event=$event, key=$key)"
}

/**
 * Posts declared interest to the ledger (ADR 0068 N6), many accounts of a branch as one amount. A
 * declaration is approved for the whole society, so each posting acts in its own branch, whichever
 * one the person who asked works in. Nothing a person typed reaches a journal.
 */
@Component
class DeclaredInterestPosting(
    private val posting: PostingService,
) {
    /**
     * Posts what members are owed: in the year that bears it, or today out of the reserve the
     * surplus filled.
     */
    fun declared(
        context: DeclaredPostingContext,
        amount: DeclaredAmount,
    ): PostingReceipt {
        val year = context.declaration.year
        return inBranch(context, amount.branchId) {
            when (year.source) {
                InterestSource.EXPENSE -> {
                    posting.accrue(command(context, amount, facts(context, amount), year.endDate))
                }

                InterestSource.SURPLUS -> {
                    posting.post(command(context, amount, facts(context, amount)))
                }
            }
        }
    }

    /** Posts a payment, or the tax withheld from it, today. */
    fun paid(
        context: DeclaredPostingContext,
        amount: DeclaredAmount,
    ): PostingReceipt =
        inBranch(context, amount.branchId) {
            posting.post(command(context, amount, facts(context, amount)))
        }

    /** Posts a payment that arrives in an account of [toBranchId], which may be another branch. */
    fun paidInto(
        context: DeclaredPostingContext,
        amount: DeclaredAmount,
        toBranchId: UUID,
    ): PostingReceipt {
        val facts =
            listOf(
                DepositLedgerPosting.OUT_FACT to amount.branchId,
                DepositLedgerPosting.IN_FACT to toBranchId,
            ).map { (code, branchId) -> fact(context, code, amount.amount, branchId) }
        return inBranch(context, amount.branchId) {
            posting.post(command(context, amount, facts))
        }
    }

    /** Reverses [journal] of [declarationId] in its branch. */
    fun reversal(
        organisationId: UUID,
        journal: BranchJournal,
        actorId: UUID,
        declarationId: UUID,
    ): PostingReceipt =
        actingFor(organisationId, actorId, journal.branchId) {
            posting.reverseInTransaction(
                ReversePostingCommand(
                    context = AccountingContext(organisationId, journal.branchId, actorId),
                    originalJournalEntryId = journal.journalEntryId,
                    reason = "Reversal of declared interest $declarationId",
                    sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                ),
            )
        }

    private fun inBranch(
        context: DeclaredPostingContext,
        branchId: UUID,
        post: () -> PostingReceipt,
    ): PostingReceipt =
        actingFor(context.declaration.organisationId, context.actorId, branchId, post)

    private fun facts(
        context: DeclaredPostingContext,
        amount: DeclaredAmount,
    ) = listOf(fact(context, DepositLedgerPosting.DEPOSIT_FACT, amount.amount))

    private fun fact(
        context: DeclaredPostingContext,
        code: String,
        amount: BigDecimal,
        branchId: UUID? = null,
    ) = FinancialFact(
        code,
        MonetaryAmount(amount, context.declaration.product.currencyCode),
        positionReference = context.declaration.id.toString(),
        branchId = branchId,
    )

    private fun narrative(terms: DeclaredTerms): String =
        when (terms) {
            is DeclaredTerms.Year -> "Interest on deposits for the year to ${terms.endDate}"
            is DeclaredTerms.Interim -> "Interest on the deposits of a member who left"
        }

    private fun command(
        context: DeclaredPostingContext,
        amount: DeclaredAmount,
        facts: List<FinancialFact>,
        on: LocalDate? = null,
    ): PostFinancialFactsCommand {
        val declaration = context.declaration
        val event = amount.event.name
        return PostFinancialFactsCommand(
            context =
                AccountingContext(declaration.organisationId, amount.branchId, context.actorId),
            source =
                AccountingSourceReference(
                    sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                    sourceType = event,
                    sourceId = declaration.id,
                    idempotencyKey = "${event.lowercase()}:${declaration.id}:${amount.key}",
                ),
            intent =
                PostingIntent.Facts(
                    eventCode = event,
                    facts = facts,
                    productClass = declaration.product.type.name,
                    mappingSetId = context.mappingSetId,
                ),
            narrative = narrative(declaration.terms),
            dates = on?.let { PostingDateRequest(it, it, it) } ?: PostingDateRequest(),
        )
    }
}

package com.finaxis.platform.architecture.fixtures.accountingweb.web

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand

/**
 * Non-compliant: a web adapter that approves a manual journal through the entry that opens its own
 * transaction. `AccountingWebAdapterRuleTests` must refuse it.
 */
class ApprovesThroughOwnTransaction(
    private val manual: ManualJournalService,
) {
    /** Calls the forbidden entry. */
    fun approve(command: ManualJournalTransitionCommand) = manual.approve(command)
}

/** Non-compliant: a web adapter that posts arbitrary facts. */
class PostsDirectly(
    private val posting: PostingService,
) {
    /** Calls the forbidden entry. */
    fun post(command: PostFinancialFactsCommand) = posting.post(command)
}

/** Non-compliant: a web adapter that reverses through the entry that opens its own transaction. */
class ReversesDirectly(
    private val posting: PostingService,
) {
    /** Calls the forbidden entry. */
    fun reverse(command: ReversePostingCommand) = posting.reverse(command)
}

/** Non-compliant: a web adapter that reaches the posting transaction boundary. */
class UsesTheBoundary(
    private val boundary: PostingTransactionBoundary,
) {
    /** Names the forbidden collaborator. */
    fun name(): String = boundary.toString()
}

/** Compliant: a web adapter that depends on none of them. */
class CompliantWebAdapter {
    /** Does nothing forbidden. */
    fun ok(input: String): String = input.trim()
}

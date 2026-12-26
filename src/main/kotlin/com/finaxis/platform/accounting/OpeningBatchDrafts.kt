package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.GatedRead
import java.time.LocalDate
import java.util.UUID

/**
 * What a product module asks before it reads or changes the detail it holds for an opening batch
 * (#557, ADR 0064 S7). The detail is part of what a checker approves, so it may change only while
 * the batch may: accounting owns that rule and this is the one way to ask it.
 */
interface OpeningBatchDrafts {
    /**
     * Locks the draft [batchId] for the rest of the caller's transaction and returns its opening
     * date. Refused, as a change of the batch's own lines is, unless the caller may prepare opening
     * balances, made the batch and it is still a draft.
     */
    fun lockOwnDraft(
        context: AccountingContext,
        batchId: UUID,
    ): LocalDate

    /**
     * Refuses unless [actorId] may read opening balances and [batchId] is one of the tenant's: a
     * module asks it before it shows the detail it holds for the batch.
     */
    @GatedRead
    fun requireReadable(
        organisationId: UUID,
        actorId: UUID,
        batchId: UUID,
    )

    /**
     * The batch of [organisationId] that has neither posted nor ended, or null; a tenant has at
     * most one. A module whose record a batch still names asks before it closes that record.
     */
    fun unposted(organisationId: UUID): UUID?
}

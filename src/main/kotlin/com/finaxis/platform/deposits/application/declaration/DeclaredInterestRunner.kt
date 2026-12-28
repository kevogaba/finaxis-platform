package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.InterestSource
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Posts an approved year's interest in batches, in the background (#593, ADR 0068 N6). It checks
 * no permission: only the job an approval queued calls it, and it posts in the approver's name.
 * A batch is posted and marked together or not at all, so a retry goes on with what is left.
 */
@Service
class DeclaredInterestRunner(
    private val transactions: PostingTransactions,
    private val batches: DeclaredInterestBatches,
) {
    /** Posts what is left of [declarationId], then marks it posted. */
    fun post(
        organisationId: UUID,
        declarationId: UUID,
    ) {
        var next = batches.next(organisationId, declarationId)
        while (next != null) {
            val batch = next
            transactions.execute("Posting declared interest") {
                batches.post(organisationId, declarationId, batch)
            }
            next = batches.next(organisationId, declarationId)
        }
        batches.finish(organisationId, declarationId)
    }
}

/** One batch of an approved year's interest: many accounts of one branch, one journal. */
@Component
class DeclaredInterestBatches(
    private val declarations: InterestDeclarationStore,
    private val allocations: InterestAllocationStore,
    private val appropriated: AppropriatedFunds,
    private val mapping: InterestDeclarationMapping,
    private val ledger: DeclaredInterestPosting,
    private val tenants: DepositTenantLookup,
) {
    /** What names the next batch of an approved [declarationId], or null when none is left. */
    @Transactional(readOnly = true)
    fun next(
        organisationId: UUID,
        declarationId: UUID,
    ): UUID? =
        declarations
            .find(organisationId, declarationId)
            ?.takeIf { it.status == DeclarationStatus.APPROVED }
            ?.let { allocations.nextToPost(it, BATCH_SIZE)?.key }

    /** Posts the batch [key], unless it is no longer the next one. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun post(
        organisationId: UUID,
        declarationId: UUID,
        key: UUID,
    ): PostingReceipt {
        val declaration =
            checkNotNull(declarations.find(organisationId, declarationId, forUpdate = true))
        val batch =
            allocations
                .nextToPost(declaration, BATCH_SIZE)
                ?.takeIf { declaration.status == DeclarationStatus.APPROVED && it.key == key }
                ?: conflict(InterestDeclarationErrors.BATCH_GONE, "The batch is already posted.")
        val year = declaration.year
        val today = checkNotNull(tenants.lockCurrentBusinessDate(organisationId))
        val fund =
            year.appropriationId?.let {
                checkNotNull(
                    appropriated.lock(organisationId, it, AppropriationPurpose.DEPOSIT_INTEREST),
                )
            }
        val receipt =
            ledger.declared(
                DeclaredPostingContext(
                    declaration,
                    mapping.toPost(declaration, fund, today),
                    checkNotNull(declaration.decision).by,
                ),
                DeclaredAmount(EVENTS.getValue(year.source), batch.branchId, batch.gross, "$key"),
            )
        val on =
            if (year.source == InterestSource.EXPENSE) year.endDate else receipt.businessDate
        allocations.posted(declaration, batch, receipt.journalEntryId, on)
        return receipt
    }

    /** Marks [declarationId] posted, unless a batch is left. */
    @Transactional
    fun finish(
        organisationId: UUID,
        declarationId: UUID,
    ) {
        val declaration =
            declarations.find(organisationId, declarationId, forUpdate = true) ?: return
        if (declaration.status == DeclarationStatus.APPROVED &&
            allocations.nextToPost(declaration, limit = 1) == null
        ) {
            declarations.advance(
                declaration,
                DeclarationStatus.POSTED,
                checkNotNull(declaration.decision).by,
            )
        }
    }

    private companion object {
        const val BATCH_SIZE = 1000

        val EVENTS =
            mapOf(
                InterestSource.EXPENSE to DepositPostingEvent.BOSA_INTEREST_ACCRUED,
                InterestSource.SURPLUS to DepositPostingEvent.BOSA_INTEREST_APPROPRIATED,
            )
    }
}

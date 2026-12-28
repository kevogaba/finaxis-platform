package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import com.finaxis.platform.shares.application.actingFor
import com.finaxis.platform.shares.application.buildup.ShareBuildupRules
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.domain.DividendAmounts
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.DividendSplit
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * One batch of an approved dividend. The batch's gross leaves the reserve the appropriation filled
 * and becomes payable to the members; the tax on it, where there is any, is then owed to the
 * revenue authority. What the by-laws take for unpaid shares stays payable to the member until it
 * is turned into shares (#564).
 */
@Component
@Suppress("LongParameterList") // The collaborators of one posting; each is used directly.
class DividendBatchPosting(
    private val declarations: DividendDeclarationStore,
    private val approvals: DividendApprovalStore,
    private val store: DividendPostingStore,
    private val appropriated: AppropriatedFunds,
    private val mapping: DividendMapping,
    private val ledger: ShareLedgerPosting,
    private val members: AdmittedMembers,
    private val buildup: ShareBuildupRules,
    private val tenants: ShareTenantLookup,
) {
    /** The first allocation of the next batch of an approved [declarationId], null for none. */
    @Transactional(readOnly = true)
    fun next(
        organisationId: UUID,
        declarationId: UUID,
    ): UUID? =
        declarations
            .find(organisationId, declarationId)
            ?.takeIf { it.status == DividendDeclarationStatus.APPROVED }
            ?.let { store.next(it, BATCH_SIZE)?.key }

    /** Posts the batch that starts with [batchKey], unless it is no longer the next one. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun post(
        organisationId: UUID,
        declarationId: UUID,
        batchKey: UUID,
    ): PostingReceipt {
        val declaration =
            checkNotNull(declarations.find(organisationId, declarationId, forUpdate = true))
        val batch =
            store
                .next(declaration, BATCH_SIZE)
                ?.takeIf {
                    declaration.status == DividendDeclarationStatus.APPROVED && it.key == batchKey
                } ?: conflict(DividendErrors.BATCH_GONE, "The batch is already posted.")
        val terms = checkNotNull(declaration.decision.terms)
        val approver = checkNotNull(declaration.decision.approvedBy)
        val source =
            checkNotNull(
                appropriated.lock(
                    organisationId,
                    declaration.appropriationId,
                    AppropriationPurpose.DIVIDEND,
                ),
            )
        val splits = split(declaration, batch, terms)
        val tax = splits.values.sumOf { it.withholdingTax }
        val set =
            mapping.setFor(source, organisationId, batch.shareProductId, tax.signum() > 0)

        fun posted(
            event: SharePostingEvent,
            amount: BigDecimal,
        ) = actingFor(organisationId, approver) {
            ledger.dividend(declaration, batch, event, amount, set, approver)
        }

        val receipt = posted(SharePostingEvent.DIVIDEND_DECLARATION, batch.gross)
        val taxReceipt =
            tax
                .takeIf { it.signum() > 0 }
                ?.let { posted(SharePostingEvent.DIVIDEND_TAX, it) }
        store.posted(
            declaration,
            splits,
            DividendJournals(receipt.journalEntryId, taxReceipt?.journalEntryId),
            approver,
        )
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
        if (declaration.status == DividendDeclarationStatus.APPROVED &&
            store.next(declaration, 1) == null
        ) {
            approvals.posted(declaration)
        }
    }

    /** How each allocation of [batch] divides, by allocation id. */
    private fun split(
        declaration: DividendDeclaration,
        batch: DividendBatch,
        terms: DividendApprovalTerms,
    ): Map<UUID, DividendSplit> {
        val arrears =
            if (terms.deductsShareArrears) arrears(declaration, batch) else mutableMapOf()
        return batch.allocations.associate {
            val owed = arrears[it.memberId] ?: BigDecimal.ZERO
            val split =
                DividendAmounts.split(it.gross, terms.taxPercent, owed, batch.currencyCode)
            arrears[it.memberId] = owed - split.arrearsToShares
            it.allocationId to split
        }
    }

    /** What each member of [batch] is behind with, less what this dividend already takes for it. */
    private fun arrears(
        declaration: DividendDeclaration,
        batch: DividendBatch,
    ): MutableMap<UUID, BigDecimal> {
        val organisationId = declaration.organisationId
        val today = checkNotNull(tenants.currentBusinessDate(organisationId))
        val rule = buildup.on(organisationId, today) ?: return mutableMapOf()
        val ids = batch.allocations.map { it.memberId }.toSet()
        val taken = store.takenForShares(declaration, ids)
        return buildup
            .behind(organisationId, members.find(organisationId, ids), rule, today)
            .associateTo(mutableMapOf()) {
                val id = it.memberId
                id to it.arrears.shortfall - (taken[id] ?: BigDecimal.ZERO)
            }
    }

    private companion object {
        const val BATCH_SIZE = 1000
    }
}

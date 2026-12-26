package com.finaxis.platform.shares.application.imports

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.account.MemberOpening
import com.finaxis.platform.shares.application.account.ShareOpeningService
import com.finaxis.platform.shares.application.account.ShareOpeningStore
import com.finaxis.platform.shares.application.account.ShareOpeningTotal
import com.finaxis.platform.shares.application.account.ShareOwnershipCap
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareOpeningCsv
import com.finaxis.platform.shares.domain.ShareRowProblem
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What a file of opening shares holds, and whether it was loaded. */
data class ShareImportReport(
    val loaded: Boolean,
    val rowCount: Int,
    /** Every problem, by row. With one or more, nothing is loaded and the rest is empty. */
    val problems: List<ShareRowProblem>,
    /** Rows of members who would hold more of the capital than the law allows; a warning. */
    val overCapRows: List<Int>,
    /** Whether the pack states the cap, so that [overCapRows] was worked out. */
    val capChecked: Boolean,
    /** What the whole detail of the batch totals with this file. */
    val totals: List<ShareOpeningTotal>,
)

/**
 * Loads what members had paid for shares from a file, behind a draft opening batch (#563, ADR 0064
 * S7). The file is checked whole first and loaded all or nothing, through [ShareOpeningService],
 * whose rules stay the last word. Nobody approves the file by itself: the batch's checker approves
 * the figures with the batch (owner, 2026-12-26). A holding above the ownership cap is history and
 * is reported, not refused.
 */
@Service
class ShareOpeningImportService(
    private val drafts: OpeningBatchDrafts,
    private val matcher: ShareOpeningMatcher,
    private val openings: ShareOpeningStore,
    private val statements: ShareOpeningService,
    private val cap: ShareOwnershipCap,
    private val tenants: ShareTenantLookup,
) {
    /** Checks [csv] for [batchId] and, unless [checkOnly] or a row is at fault, loads it. */
    @Transactional
    fun import(
        actor: ShareActor,
        batchId: UUID,
        csv: String,
        checkOnly: Boolean,
    ): ShareImportReport {
        val organisation = actor.organisationId
        val openingDate =
            drafts.lockOwnDraft(AccountingContext(organisation, null, actor.actorId), batchId)
        val content = ShareOpeningCsv.read(csv)
        val problems = content.problems.toMutableList()
        val matched = matcher.match(organisation, content.rows, openingDate, problems)
        // Row 1 is the header: a problem of the file itself is no row.
        val count = content.rows.size + content.problems.count { it.row > 1 }
        if (problems.isNotEmpty()) {
            return ShareImportReport(
                loaded = false,
                rowCount = count,
                problems = problems.sortedBy { it.row },
                overCapRows = emptyList(),
                capChecked = false,
                totals = emptyList(),
            )
        }
        val after = after(organisation, batchId, matched)
        val totals =
            if (checkOnly) {
                after.totals
            } else {
                statements.state(actor, batchId, matched.map { it.toOpening() })
            }
        val overCap = overCap(organisation, matched, after)
        return ShareImportReport(
            loaded = !checkOnly,
            rowCount = count,
            problems = emptyList(),
            overCapRows = overCap.orEmpty(),
            capChecked = overCap != null,
            totals = totals,
        )
    }

    /** The detail of the batch once [rows] replace what it states for the same accounts. */
    private fun after(
        organisationId: UUID,
        batchId: UUID,
        rows: List<MatchedRow>,
    ): DetailAfter {
        val held =
            openings.accountsOf(organisationId, batchId, rows.map { it.member.memberId }.toSet())
        val accounts = held.associateBy { it.memberId to it.shareProductId }
        val totals =
            openings
                .totals(organisationId, batchId)
                .associateBy { it.branchId to it.currencyCode }
                .toMutableMap()
        val holdings = HashMap<UUID, BigDecimal>()
        held.forEach { holdings.merge(it.memberId, it.amount, BigDecimal::add) }
        rows.forEach { row ->
            val account = accounts[row.key]
            val before = account?.amount ?: BigDecimal.ZERO
            val change = row.source.amount - before
            holdings.merge(row.member.memberId, change, BigDecimal::add)
            // An account stays in the branch it was opened in (S22).
            val branch = account?.branchId ?: row.member.homeBranchId
            val more = row.source.amount.signum() - before.signum()
            totals.compute(branch to row.product.currencyCode) { key, total ->
                val current = total ?: ShareOpeningTotal(key.first, key.second, BigDecimal.ZERO, 0)
                current.copy(amount = current.amount + change, accounts = current.accounts + more)
            }
        }
        return DetailAfter(totals.values.filter { it.accounts > 0 }, holdings)
    }

    /** The rows of members above the cap, or null when the pack does not state it. */
    private fun overCap(
        organisationId: UUID,
        rows: List<MatchedRow>,
        after: DetailAfter,
    ): List<Int>? {
        val today = tenants.currentBusinessDate(organisationId) ?: return null
        val above = cap.judge(organisationId, today) ?: return null
        val capital = after.totals.sumOf { it.amount }
        return rows
            .filter { above(after.holdings.getValue(it.member.memberId), capital) }
            .map { it.source.row }
    }

    private fun MatchedRow.toOpening() =
        MemberOpening(member.memberId, product.id, source.amount, source.firstPaidOn)

    private class DetailAfter(
        val totals: List<ShareOpeningTotal>,
        /** What each member of the file then holds, over every product. */
        val holdings: Map<UUID, BigDecimal>,
    )
}

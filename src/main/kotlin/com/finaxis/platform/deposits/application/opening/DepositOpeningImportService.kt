package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.DepositOpeningCsv
import com.finaxis.platform.deposits.domain.DepositOpeningRow
import com.finaxis.platform.deposits.domain.DepositRowProblem
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.OpeningColumn
import com.finaxis.platform.deposits.domain.TermInstruction
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What a file of opening balances holds, and whether it was loaded. */
data class DepositImportReport(
    val loaded: Boolean,
    val rowCount: Int,
    /** Every problem, by row. With one or more, nothing is loaded and the totals are empty. */
    val problems: List<DepositRowProblem>,
    /** What the rows of this file total. */
    val fileTotals: List<DepositOpeningTotal>,
    /** What the family's whole detail of the batch totals; empty unless the file was loaded. */
    val totals: List<DepositOpeningTotal>,
)

/**
 * Loads what one family's accounts held from a file, behind a draft opening batch (#601, ADR 0068
 * N14). The file is judged whole by the rules of the lines ([DepositOpeningJudge]) and loaded all
 * or nothing, through [DepositOpeningService]. Nobody approves the file by itself: the batch's
 * second person approves the figures with the batch.
 */
@Service
class DepositOpeningImportService(
    private val drafts: OpeningBatchDrafts,
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val judge: DepositOpeningJudge,
    private val statements: DepositOpeningService,
) {
    /** Checks [csv] for [batchId] and, unless [checkOnly] or a row is at fault, loads it. */
    @Transactional
    fun import(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
        csv: String,
        checkOnly: Boolean,
    ): DepositImportReport {
        val organisation = actor.organisationId
        val openingDate =
            drafts.lockOwnDraft(AccountingContext(organisation, null, actor.actorId), batchId)
        val content = DepositOpeningCsv.read(policy.openingColumns, csv)
        val file = judged(organisation, policy, content.rows, openingDate)
        val problems = (content.problems + file.problems).sortedBy { it.row }
        val loaded = problems.isEmpty() && !checkOnly
        return DepositImportReport(
            loaded = loaded,
            // Row 1 is the header: a problem of the file itself is no row.
            rowCount = content.rows.size + content.problems.count { it.row > 1 },
            problems = problems,
            fileTotals = if (problems.isEmpty()) file.totals() else emptyList(),
            totals =
                if (loaded) {
                    statements.state(actor, policy, batchId, file.matched.map { it.line })
                } else {
                    emptyList()
                },
        )
    }

    private fun judged(
        organisationId: UUID,
        policy: FamilyPolicy,
        rows: List<DepositOpeningRow>,
        openingDate: LocalDate,
    ): JudgedFile {
        val named = members.findStaying(organisationId, rows.named(OpeningColumn.MEMBER_NUMBER))
        val offered =
            products.findByCode(
                FamilyScope(organisationId, policy.family),
                rows.named(OpeningColumn.PRODUCT_CODE),
            )
        val problems = ArrayList<DepositRowProblem>()
        val matched =
            rows.mapNotNull { row ->
                val member = named[row.text(OpeningColumn.MEMBER_NUMBER)]
                val product = offered[row.text(OpeningColumn.PRODUCT_CODE)]
                val problem =
                    when {
                        member == null -> MEMBER_UNKNOWN
                        product == null -> PRODUCT_UNKNOWN
                        row.hasHalfATerm() -> DepositOpeningCsv.VALUE_MISSING
                        else -> null
                    }
                if (problem != null) problems += DepositRowProblem(row.row, problem)
                if (member == null || product == null || problem != null) {
                    null
                } else {
                    MatchedRow(row.row, row.toLine(member, product.id), product)
                }
            }
        val verdict = judge.judge(organisationId, policy, matched.map { it.line }, openingDate)
        verdict.problems.mapTo(problems) {
            DepositRowProblem(matched[it.index].row, it.fault.code)
        }
        return JudgedFile(matched, verdict.lines, problems)
    }

    private fun List<DepositOpeningRow>.named(column: OpeningColumn): Set<String> =
        mapNotNull { it.text(column) }.toSet()

    /** A term states its rate and the day it was placed, whatever else it states. */
    private fun DepositOpeningRow.hasHalfATerm(): Boolean =
        TERM_COLUMNS.any { text(it) != null } &&
            (text(OpeningColumn.RATE_PERCENT) == null || text(OpeningColumn.PLACED_ON) == null)

    private fun DepositOpeningRow.toLine(
        memberId: UUID,
        productId: UUID,
    ) = AccountOpeningBalance(
        memberId = memberId,
        depositProductId = productId,
        amount = checkNotNull(number(OpeningColumn.AMOUNT)),
        lineReference = text(OpeningColumn.OLD_ACCOUNT_NUMBER),
        monthlyAmount = number(OpeningColumn.MONTHLY_AMOUNT),
        lastActivityOn = date(OpeningColumn.LAST_ACTIVITY_ON),
        accruedInterest = number(OpeningColumn.ACCRUED_INTEREST),
        term =
            number(OpeningColumn.RATE_PERCENT)?.let { rate ->
                OpeningTerm(
                    ratePercent = rate,
                    placedOn = checkNotNull(date(OpeningColumn.PLACED_ON)),
                    maturesOn = date(OpeningColumn.MATURES_ON),
                    instruction =
                        text(OpeningColumn.INSTRUCTION)?.let(TermInstruction::valueOf),
                )
            },
    )

    /** A row whose member and product are known. */
    private class MatchedRow(
        val row: Int,
        val line: AccountOpeningBalance,
        val product: DepositProduct,
    )

    private class JudgedFile(
        val matched: List<MatchedRow>,
        private val lines: List<NewOpeningLine>,
        val problems: List<DepositRowProblem>,
    ) {
        /** What the accounts of the file hold, by branch and currency. */
        fun totals(): List<DepositOpeningTotal> {
            val currencies = matched.associate { it.product.id to it.product.currencyCode }
            return lines
                .groupBy { it.branchId to currencies.getValue(it.depositProductId) }
                .map { (at, accounts) ->
                    DepositOpeningTotal(
                        branchId = at.first,
                        currencyCode = at.second,
                        amount = accounts.sumOf { it.amount },
                        accounts = accounts.size.toLong(),
                        accruedInterest = accounts.mapNotNull { it.accruedInterest }.sumOf { it },
                        owedInterest = accounts.count { it.accruedInterest != null }.toLong(),
                    )
                }
        }
    }

    /** What a row may break beyond its form and the rules of a line. */
    companion object {
        /** No admitted member who is not leaving has the number. */
        const val MEMBER_UNKNOWN = "member_unknown"

        /** The family has no product of the code. */
        const val PRODUCT_UNKNOWN = "product_unknown"

        private val TERM_COLUMNS =
            listOf(
                OpeningColumn.RATE_PERCENT,
                OpeningColumn.PLACED_ON,
                OpeningColumn.MATURES_ON,
                OpeningColumn.INSTRUCTION,
            )
    }
}

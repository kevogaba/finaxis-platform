package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductStore
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LoanOpeningColumn
import com.finaxis.platform.lending.domain.LoanOpeningCsv
import com.finaxis.platform.lending.domain.LoanOpeningRow
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanRowProblem
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What a file of old loans holds, and whether it was loaded. */
data class LoanImportReport(
    val loaded: Boolean,
    val rowCount: Int,
    /** Every problem, by row. With one or more, nothing is loaded and the totals are empty. */
    val problems: List<LoanRowProblem>,
    /** What the rows of this file total. */
    val fileTotals: List<LoanOpeningTotal>,
    /** What all the loans of the batch total; empty unless the file was loaded. */
    val totals: List<LoanOpeningTotal>,
)

/**
 * Loads the loans that ran in the old books from a file, behind a draft opening batch (#618,
 * ADR 0069 N17). The file is judged whole by the rules of the lines ([LoanOpeningJudge]) and
 * loaded all or nothing, through [LoanOpeningService]. Nobody approves the file by itself: the
 * batch's second person approves the figures with the batch.
 */
@Service
class LoanOpeningImportService(
    private val drafts: OpeningBatchDrafts,
    private val members: AdmittedMembers,
    private val products: LoanProductStore,
    private val judge: LoanOpeningJudge,
    private val statements: LoanOpeningService,
) {
    /** Checks [csv] for [batchId] and, unless [checkOnly] or a row is at fault, loads it. */
    @Transactional
    fun import(
        actor: LendingActor,
        batchId: UUID,
        csv: String,
        checkOnly: Boolean,
    ): LoanImportReport {
        val organisation = actor.organisationId
        val openingDate =
            drafts.lockOwnDraft(AccountingContext(organisation, null, actor.actorId), batchId)
        val content = LoanOpeningCsv.read(csv)
        val file = judged(organisation, content.rows, openingDate)
        val problems = (content.problems + file.problems).sortedBy { it.row }
        val loaded = problems.isEmpty() && !checkOnly
        return LoanImportReport(
            loaded = loaded,
            // Row 1 is the header: a problem of the file itself is no row.
            rowCount = content.rows.size + content.problems.count { it.row > 1 },
            problems = problems,
            fileTotals = if (problems.isEmpty()) file.totals() else emptyList(),
            totals =
                if (loaded) {
                    statements.state(actor, batchId, file.matched.map { it.loan })
                } else {
                    emptyList()
                },
        )
    }

    private fun judged(
        organisationId: UUID,
        rows: List<LoanOpeningRow>,
        openingDate: LocalDate,
    ): JudgedFile {
        val named =
            members.findByNumber(organisationId, rows.named(LoanOpeningColumn.MEMBER_NUMBER))
        val offered =
            products.findByCode(organisationId, rows.named(LoanOpeningColumn.PRODUCT_CODE))
        val problems = ArrayList<LoanRowProblem>()
        val matched =
            rows.mapNotNull { row ->
                val member = named[row.text(LoanOpeningColumn.MEMBER_NUMBER)]
                val product = offered[row.text(LoanOpeningColumn.PRODUCT_CODE)]
                if (member == null) problems += LoanRowProblem(row.row, MEMBER_UNKNOWN)
                if (member != null && product == null) {
                    problems += LoanRowProblem(row.row, PRODUCT_UNKNOWN)
                }
                if (member == null || product == null) {
                    null
                } else {
                    MatchedRow(row.row, row.toLoan(member.memberId, product.id), product)
                }
            }
        val verdict = judge.judge(organisationId, matched.map { it.loan }, openingDate)
        verdict.problems.mapTo(problems) {
            LoanRowProblem(matched[it.index].row, it.fault.code)
        }
        return JudgedFile(matched, verdict.lines, problems)
    }

    private fun List<LoanOpeningRow>.named(column: LoanOpeningColumn): Set<String> =
        mapNotNull { it.text(column) }.toSet()

    private fun LoanOpeningRow.toLoan(
        memberId: UUID,
        productId: UUID,
    ) = OldLoan(
        memberId = memberId,
        loanProductId = productId,
        number = checkNotNull(text(LoanOpeningColumn.OLD_LOAN_NUMBER)),
        disbursedOn = checkNotNull(date(LoanOpeningColumn.PAID_OUT_ON)),
        originalPrincipal = number(LoanOpeningColumn.ORIGINAL_PRINCIPAL),
        owed =
            LoanParts(
                principal = number(LoanOpeningColumn.PRINCIPAL),
                interest = number(LoanOpeningColumn.ACCRUED_INTEREST),
                fees = number(LoanOpeningColumn.FEES),
                penalty = number(LoanOpeningColumn.PENALTIES),
            ),
        overdue =
            OverduePart(
                principal = number(LoanOpeningColumn.PRINCIPAL_OVERDUE),
                interest = number(LoanOpeningColumn.INTEREST_OVERDUE),
                since = date(LoanOpeningColumn.OVERDUE_SINCE),
            ),
        annualRate = number(LoanOpeningColumn.ANNUAL_RATE),
        remaining =
            RemainingInstalments(
                count(LoanOpeningColumn.INSTALMENTS_LEFT),
                date(LoanOpeningColumn.NEXT_DUE_ON),
            ),
        timesRestructured = count(LoanOpeningColumn.TIMES_RESTRUCTURED),
        pledged = number(LoanOpeningColumn.PLEDGED_AMOUNT),
    )

    /** A row whose member and product are known. */
    private class MatchedRow(
        val row: Int,
        val loan: OldLoan,
        val product: LoanProduct,
    )

    private class JudgedFile(
        val matched: List<MatchedRow>,
        private val lines: List<NewLoanOpeningLine>,
        val problems: List<LoanRowProblem>,
    ) {
        /** What the loans of the file come to, by branch and currency. */
        fun totals(): List<LoanOpeningTotal> {
            val currencies = matched.associate { it.product.id to it.product.currencyCode }
            return lines
                .groupBy { it.branchId to currencies.getValue(it.loan.loanProductId) }
                .map { (at, of) ->
                    val (branchId, currencyCode) = at
                    LoanOpeningTotal(
                        branchId = branchId,
                        currencyCode = currencyCode,
                        loans = of.size.toLong(),
                        principal = of.sumOf { it.loan.owed.principal },
                        accruedInterest = of.sumOf { it.loan.owed.interest },
                        owingInterest =
                            of
                                .count {
                                    it.loan.owed.interest
                                        .signum() > 0
                                }.toLong(),
                        fees = of.sumOf { it.loan.owed.fees + it.loan.owed.penalty },
                    )
                }
        }
    }

    /** What a row may break beyond its form and the rules of a line. */
    companion object {
        /** No admitted member who is not leaving has the number. */
        const val MEMBER_UNKNOWN = "member_unknown"

        /** No loan product has the code. */
        const val PRODUCT_UNKNOWN = "product_unknown"
    }
}

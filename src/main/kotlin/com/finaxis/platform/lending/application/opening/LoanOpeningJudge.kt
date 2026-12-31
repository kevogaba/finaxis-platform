package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductStores
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What can be wrong with a stated old loan. */
enum class OpeningFault(
    val code: String,
    val detail: String,
) {
    PRODUCT_UNKNOWN(LoanOpeningErrors.PRODUCT_UNKNOWN, "No loan product has this id."),
    NUMBER_UNFIT(
        LoanOpeningErrors.NUMBER_INVALID,
        "A loan's number is 1 to 60 letters, digits, spaces and . / _ - and starts with a letter " +
            "or digit.",
    ),
    REPEATED(LoanOpeningErrors.NUMBER_REPEATED, "The loan already has a line."),
    AMOUNT_UNFIT(
        LoanOpeningErrors.AMOUNT_INVALID,
        "An amount must not be negative and must fit the currency; what is owed of the " +
            "principal is not above the original one, and what is overdue not above what is owed.",
    ),
    DATE_UNFIT(
        LoanOpeningErrors.DATE_INVALID,
        "The loan was paid out before the opening date; what is overdue, and only that, has a " +
            "date it is late since, after the payout and not after the opening date.",
    ),
    INSTALMENTS_UNFIT(
        LoanOpeningErrors.INSTALMENTS_INVALID,
        "While instalments are left, the next one is due after the opening date and part of the " +
            "principal is not overdue. With none left, all that is owed is overdue.",
    ),
    TERMS_UNFIT(
        LoanOpeningErrors.TERMS_INVALID,
        "The rate is 0 to 200 percent a year with up to 6 decimals, and the count of " +
            "restructures is 0 to 99.",
    ),
    NUMBER_TAKEN(LoanOpeningErrors.NUMBER_TAKEN, "Another loan has this number."),
    MEMBER_INELIGIBLE(
        LoanOpeningErrors.MEMBER_NOT_ELIGIBLE,
        "Only an admitted member who is not leaving has a loan to open.",
    ),
    TERMS_MISSING(
        LoanOpeningErrors.TERMS_MISSING,
        "The product has no approved terms to hold the loan under.",
    ),
    TOO_LITTLE_LEFT(
        LoanOpeningErrors.INSTALMENTS_INVALID,
        "Too little is owed for so many instalments.",
    ),
}

/** The first [fault] of the line at [index]. */
data class OpeningLineProblem(
    val index: Int,
    val fault: OpeningFault,
)

/** What the lines of a statement come to: each at fault, and the rest ready to store. */
data class JudgedOpening(
    val problems: List<OpeningLineProblem>,
    /** Without the lines that take a loan out. */
    val lines: List<NewLoanOpeningLine>,
) {
    override fun toString(): String = "JudgedOpening(problems=$problems)"
}

/**
 * Holds what is stated for an opening batch to the rules of #618, whether it came as lines or as a
 * file. The caller has authorised the act and holds the batch; this locks the members.
 */
@Component
class LoanOpeningJudge(
    private val members: AdmittedMembers,
    private val products: LoanProductStores,
    private val ledger: LoanOpeningLedger,
) {
    /** Judges every line for a batch dated [openingDate]. */
    fun judge(
        organisationId: UUID,
        lines: List<OldLoan>,
        openingDate: LocalDate,
    ): JudgedOpening {
        val books = booksOf(organisationId, lines, openingDate)
        val problems = ArrayList<OpeningLineProblem>()
        val stored = ArrayList<NewLoanOpeningLine>(lines.size)
        lines.forEachIndexed { index, line ->
            val fault = books.faultOf(line)
            when {
                fault != null -> {
                    problems += OpeningLineProblem(index, fault)
                }

                !line.removes -> {
                    stored += NewLoanOpeningLine(line, books.homeBranchOf(line))
                }
            }
        }
        return JudgedOpening(problems, stored)
    }

    /** The terms [productId] has on [openingDate] or, failing them, its approved ones. */
    fun termsOf(
        organisationId: UUID,
        productId: UUID,
        openingDate: LocalDate,
    ): LoanProductVersion? =
        products.versions.inForce(organisationId, productId, openingDate)
            ?: products.versions.approved(organisationId, productId, forUpdate = false)

    private fun booksOf(
        organisationId: UUID,
        lines: List<OldLoan>,
        openingDate: LocalDate,
    ): Books {
        val stated = lines.map { it.loanProductId }.toSet()
        return Books(
            openingDate = openingDate,
            products =
                stated
                    .mapNotNull { products.products.find(organisationId, it) }
                    .associateBy { it.id },
            versions =
                stated
                    .mapNotNull { termsOf(organisationId, it, openingDate) }
                    .associateBy { it.productId },
            homeBranches =
                members
                    .lock(organisationId, lines.map { it.memberId }.toSet())
                    .associate { it.memberId to it.homeBranchId },
            taken = ledger.taken(organisationId, lines.map { it.number }.toSet()),
        )
    }

    /** What the lines are held against. */
    private class Books(
        private val openingDate: LocalDate,
        private val products: Map<UUID, LoanProduct>,
        private val versions: Map<UUID, LoanProductVersion>,
        private val homeBranches: Map<UUID, UUID>,
        private val taken: Set<String>,
    ) {
        private val seen = HashSet<String>()

        fun homeBranchOf(line: OldLoan): UUID = homeBranches.getValue(line.memberId)

        /** The first thing wrong with [line]; one taken out only has to be named. */
        fun faultOf(line: OldLoan): OpeningFault? =
            faultOfName(line) ?: if (line.removes) null else faultOfLoan(line)

        private fun faultOfName(line: OldLoan): OpeningFault? =
            when {
                line.loanProductId !in products -> OpeningFault.PRODUCT_UNKNOWN
                !NUMBER.matches(line.number) -> OpeningFault.NUMBER_UNFIT
                !seen.add(line.number) -> OpeningFault.REPEATED
                else -> null
            }

        private fun faultOfLoan(line: OldLoan): OpeningFault? =
            when {
                !amountsFit(line) -> OpeningFault.AMOUNT_UNFIT
                !datesFit(line) -> OpeningFault.DATE_UNFIT
                !instalmentsFit(line) -> OpeningFault.INSTALMENTS_UNFIT
                !termsFit(line) -> OpeningFault.TERMS_UNFIT
                line.number in taken -> OpeningFault.NUMBER_TAKEN
                line.memberId !in homeBranches -> OpeningFault.MEMBER_INELIGIBLE
                else -> faultOfSchedule(line)
            }

        private fun faultOfSchedule(line: OldLoan): OpeningFault? {
            val version = versions[line.loanProductId] ?: return OpeningFault.TERMS_MISSING
            val schedule =
                OpeningSchedules.of(line, version.terms, version.currencyCode, openingDate)
            return if (schedule == null) OpeningFault.TOO_LITTLE_LEFT else null
        }

        private fun amountsFit(line: OldLoan): Boolean {
            val currency = products.getValue(line.loanProductId).currencyCode
            val owed = line.owed
            val amounts =
                listOf(
                    line.originalPrincipal,
                    owed.principal,
                    owed.interest,
                    owed.fees,
                    owed.penalty,
                    line.overdue.principal,
                    line.overdue.interest,
                    line.pledged,
                )
            return amounts.all { LoanAmounts.fits(it, currency) } &&
                owed.principal <= line.originalPrincipal &&
                line.overdue.principal <= owed.principal &&
                line.overdue.interest <= owed.interest
        }

        private fun datesFit(line: OldLoan): Boolean {
            val since = line.overdue.since
            return line.disbursedOn < openingDate &&
                (since != null) == (line.overdue.total.signum() > 0) &&
                (since == null || (since > line.disbursedOn && since <= openingDate))
        }

        private fun instalmentsFit(line: OldLoan): Boolean {
            val (count, next) = line.remaining
            if (count == 0) {
                return next == null &&
                    line.overdue.principal.compareTo(line.owed.principal) == 0 &&
                    line.overdue.interest.compareTo(line.owed.interest) == 0
            }
            return count in 1..MAX_INSTALMENTS &&
                next?.isAfter(openingDate) == true &&
                line.overdue.principal < line.owed.principal
        }

        private fun termsFit(line: OldLoan): Boolean =
            line.annualRate in BigDecimal.ZERO..MAX_RATE &&
                line.annualRate.stripTrailingZeros().scale() <= RATE_DECIMALS &&
                line.timesRestructured in 0..MAX_RESTRUCTURES
    }

    private companion object {
        val NUMBER = Regex("^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$")
        val MAX_RATE = BigDecimal(200)
        const val RATE_DECIMALS = 6
        const val MAX_INSTALMENTS = 600
        const val MAX_RESTRUCTURES = 99
    }
}

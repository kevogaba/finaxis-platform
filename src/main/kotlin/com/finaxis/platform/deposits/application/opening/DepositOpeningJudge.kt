package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.member.RegisteredMember
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What can be wrong with a stated opening balance. */
enum class OpeningFault(
    val code: String,
    val detail: String,
) {
    PRODUCT_UNKNOWN(
        DepositAccountErrors.PRODUCT_UNKNOWN,
        "No product of this family has this id.",
    ),
    TERM_UNFIT(
        DepositAccountErrors.OPENING_TERM_INVALID,
        "A fixed deposit states its rate, the days it was placed and ends, around the opening " +
            "date, and that it is placed again; a call deposit its rate and the day it was " +
            "placed; any other account no term.",
    ),
    LINE_UNFIT(
        DepositAccountErrors.OPENING_LINE_INVALID,
        "Savings name the account's old number; member deposits have no old number, last use or " +
            "earned interest, and alone may have a monthly amount.",
    ),
    REPEATED(DepositAccountErrors.OPENING_LINE_REPEATED, "The account already has a line."),
    AMOUNT_UNFIT(
        DepositAccountErrors.AMOUNT_INVALID,
        "An amount must not be negative and must fit the currency.",
    ),
    LAST_USE_LATE(
        DepositAccountErrors.OPENING_LAST_USE_INVALID,
        "The last use is not after the opening date.",
    ),
    MEMBER_INELIGIBLE(
        DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
        "Only an admitted member who is not leaving has an account to open.",
    ),
    ACCOUNT_CLOSED(
        DepositAccountErrors.ACCOUNT_CLOSED,
        "The member's account of this product is closed.",
    ),
    TERMS_MISSING(
        DepositAccountErrors.OPENING_TERM_INVALID,
        "The product has no approved terms to hold the deposit under.",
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
    /** Without the lines that take an account out. */
    val lines: List<NewOpeningLine>,
) {
    override fun toString(): String = "JudgedOpening(problems=$problems)"
}

/**
 * Holds what is stated for an opening batch to the rules of #591, whether it came as lines or as a
 * file (#601). The caller has authorised the act and holds the batch; this locks the members.
 */
@Component
class DepositOpeningJudge(
    private val members: DepositMembers,
    private val products: DepositProductStore,
    private val versions: DepositProductVersionStore,
    private val openings: DepositOpeningStore,
) {
    /** Judges every line for a batch dated [openingDate]. */
    fun judge(
        organisationId: UUID,
        policy: FamilyPolicy,
        lines: List<AccountOpeningBalance>,
        openingDate: LocalDate,
    ): JudgedOpening {
        val books = booksOf(FamilyScope(organisationId, policy.family), policy, lines, openingDate)
        val problems = ArrayList<OpeningLineProblem>()
        val stored = ArrayList<NewOpeningLine>(lines.size)
        lines.forEachIndexed { index, line ->
            val fault = books.faultOf(line) ?: books.faultOfAccount(line)
            when {
                fault != null -> problems += OpeningLineProblem(index, fault)
                !line.removes -> stored += books.toStore(line)
            }
        }
        return JudgedOpening(problems, stored)
    }

    private fun booksOf(
        scope: FamilyScope,
        policy: FamilyPolicy,
        lines: List<AccountOpeningBalance>,
        openingDate: LocalDate,
    ): Books {
        val memberIds = lines.map { it.memberId }.toSet()
        return Books(
            policy = policy,
            openingDate = openingDate,
            products =
                lines
                    .map { it.depositProductId }
                    .distinct()
                    .mapNotNull { products.find(scope, it) }
                    .associateBy { it.id },
            // The terms of a product may start later than the opening, so none need be in force,
            // but for a fixed or call deposit.
            termVersions =
                lines
                    .filter { it.term != null }
                    .map { it.depositProductId }
                    .distinct()
                    .mapNotNull {
                        versions.inForce(scope, it, openingDate)
                            ?: versions.approved(scope, it, forUpdate = false)
                    }.associate { it.depositProductId to it.id },
            staying = members.lockStaying(scope.organisationId, memberIds),
            existing =
                if (policy.oneAccountEach) {
                    openings.accountsOf(scope, memberIds).associateBy {
                        it.memberId to it.depositProductId
                    }
                } else {
                    emptyMap()
                },
        )
    }

    /** What the lines are held against. */
    private class Books(
        private val policy: FamilyPolicy,
        private val openingDate: LocalDate,
        private val products: Map<UUID, DepositProduct>,
        private val termVersions: Map<UUID, UUID>,
        private val staying: Map<UUID, RegisteredMember>,
        private val existing: Map<Pair<UUID, UUID>, AccountToOpen>,
    ) {
        private val seen = HashSet<Any>()

        /** The first thing wrong with what [line] states. */
        fun faultOf(line: AccountOpeningBalance): OpeningFault? {
            val product = products[line.depositProductId] ?: return OpeningFault.PRODUCT_UNKNOWN
            return when {
                !line.removes && !termFits(line.term, product.type) -> {
                    OpeningFault.TERM_UNFIT
                }

                !fits(line, product) -> {
                    OpeningFault.LINE_UNFIT
                }

                !seen.add(product.id to (line.lineReference ?: line.memberId)) -> {
                    OpeningFault.REPEATED
                }

                !amountsFit(line, product.currencyCode) -> {
                    OpeningFault.AMOUNT_UNFIT
                }

                line.lastActivityOn?.isAfter(openingDate) == true -> {
                    OpeningFault.LAST_USE_LATE
                }

                else -> {
                    null
                }
            }
        }

        /** The first thing that keeps [line] from being an account; one taken out needs none. */
        fun faultOfAccount(line: AccountOpeningBalance): OpeningFault? =
            when {
                line.removes -> {
                    null
                }

                line.memberId !in staying -> {
                    OpeningFault.MEMBER_INELIGIBLE
                }

                accountOf(line)?.status == DepositAccountStatus.CLOSED -> {
                    OpeningFault.ACCOUNT_CLOSED
                }

                line.term != null && line.depositProductId !in termVersions -> {
                    OpeningFault.TERMS_MISSING
                }

                else -> {
                    null
                }
            }

        fun toStore(line: AccountOpeningBalance): NewOpeningLine {
            val member = staying.getValue(line.memberId)
            val product = products.getValue(line.depositProductId)
            return NewOpeningLine(
                memberId = line.memberId,
                depositProductId = line.depositProductId,
                // An account stays in the branch it was opened in.
                branchId = accountOf(line)?.branchId ?: member.homeBranchId,
                numberStem = "${policy.numberPrefix}${member.memberNumber}-${product.code}",
                lineReference = line.lineReference,
                amount = line.amount,
                monthlyAmount = line.monthlyAmount,
                lastActivityOn = line.lastActivityOn,
                accruedInterest = line.accruedInterest?.takeIf { it.signum() > 0 },
                term = line.term,
                termVersionId = line.term?.let { termVersions[line.depositProductId] },
            )
        }

        private fun accountOf(line: AccountOpeningBalance): AccountToOpen? =
            existing[line.memberId to line.depositProductId]

        private fun amountsFit(
            line: AccountOpeningBalance,
            currencyCode: String,
        ): Boolean =
            listOfNotNull(line.amount, line.monthlyAmount, line.accruedInterest)
                .all { DepositAmounts.fits(it, currencyCode) }

        private fun fits(
            line: AccountOpeningBalance,
            product: DepositProduct,
        ): Boolean =
            (line.lineReference == null) == policy.oneAccountEach &&
                (line.monthlyAmount == null || policy.askedMonthly) &&
                (line.accruedInterest == null || product.type in policy.accruingTypes) &&
                (line.lastActivityOn == null || !policy.oneAccountEach)

        private fun termFits(
            term: OpeningTerm?,
            type: DepositProductType,
        ): Boolean {
            if (term == null) return type !in TERM_TYPES
            val fixed = type == DepositProductType.FIXED
            return type in TERM_TYPES &&
                (term.maturesOn != null) == fixed &&
                (term.instruction?.rolls == true) == fixed &&
                term.ratePercent in BigDecimal.ZERO..HUNDRED &&
                !term.placedOn.isAfter(openingDate) &&
                term.maturesOn?.isAfter(openingDate) != false
        }
    }

    private companion object {
        val HUNDRED = BigDecimal(100)
    }
}

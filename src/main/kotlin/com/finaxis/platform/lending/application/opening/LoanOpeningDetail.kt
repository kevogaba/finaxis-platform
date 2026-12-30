package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.LedgerAccountActivity
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.member.AdmittedMembers
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The terms that the old loans of a batch are held under, each product's read once. */
internal class OpeningTerms(
    private val judge: LoanOpeningJudge,
    private val posting: OpeningDetailPosting,
) {
    private val versions = HashMap<UUID, LoanProductVersion>()

    /** Those of [productId]; refuses one that has none any more. */
    fun of(productId: UUID): LoanProductVersion =
        versions.getOrPut(productId) {
            judge.termsOf(posting.organisationId, productId, posting.openingDate)
                ?: conflict(OpeningFault.TERMS_MISSING.code, OpeningFault.TERMS_MISSING.detail)
        }

    /** [line] as a loan. */
    fun loanOf(line: StatedLoanOpening): LoanToOpen {
        val version = of(line.loan.loanProductId)
        val schedule =
            OpeningSchedules.of(line.loan, version.terms, line.currencyCode, posting.openingDate)
                ?: conflict(
                    LoanOpeningErrors.LINE_STALE,
                    "A loan of the batch no longer fits its product; state it again.",
                )
        return LoanToOpen(line, version.id, schedule)
    }
}

/**
 * Holds old loans to the accounts of their products (ADR 0069 N17): what they owe besides the
 * control accounts, and that the interest they will earn has an account to go to.
 */
@Component
class OpeningAccountsCheck(
    private val mappingSets: AccountMappingSets,
    private val activity: LedgerAccountActivity,
) {
    /**
     * A loan keeps its own rate, so it may earn interest under a product that earns none and whose
     * approval asked for no accounts of it. Refuses unless [lines] can post their first day.
     */
    internal fun requireInterest(
        posting: OpeningDetailPosting,
        lines: List<StatedLoanOpening>,
        terms: OpeningTerms,
    ) = lines
        .filter { it.loan.annualRate.signum() > 0 }
        .map { terms.of(it.loan.loanProductId).terms.mappingSetId }
        .distinct()
        .forEach {
            mappingSets.requireCovers(
                organisationId = posting.organisationId,
                mappingSetId = it,
                eventCodes = setOf(LoanPostingEvent.LOAN_INTEREST_ACCRUED.name),
                productClass = null,
                date = posting.openingDate.plusDays(1),
            )
        }

    /**
     * Refuses unless the journals of [posting] put [fees] on the accounts of their products. No
     * control account holds them, so accounting has nothing to compare: each product's account for
     * them has to get in each branch what its loans say.
     */
    internal fun requireFees(
        posting: OpeningDetailPosting,
        fees: List<OpeningFees>,
        terms: OpeningTerms,
    ) {
        val stated =
            fees
                .groupBy { it.branchId to accountOf(posting, terms.of(it.loanProductId)) }
                .mapValues { (_, of) -> of.sumOf { it.amount } }
        // A line in a branch without such a loan is as wrong as a missing one.
        val branches = posting.journalByBranch.keys.filterNotNull() + stated.keys.map { it.first }
        val differs =
            stated.keys.map { it.second }.distinct().any { accountId ->
                branches.distinct().any { branchId ->
                    val owed = stated[branchId to accountId] ?: BigDecimal.ZERO
                    owed.compareTo(posted(posting, branchId, accountId)) != 0
                }
            }
        if (differs) {
            conflict(
                LoanOpeningErrors.FEES_DIFFER,
                "The batch's lines for loan charges and penalties differ from what its loans owe.",
            )
        }
    }

    private fun accountOf(
        posting: OpeningDetailPosting,
        version: LoanProductVersion,
    ): UUID? =
        mappingSets.accountOf(
            posting.organisationId,
            version.terms.mappingSetId,
            AccountRole.FEES_RECEIVABLE,
        )

    private fun posted(
        posting: OpeningDetailPosting,
        branchId: UUID,
        accountId: UUID?,
    ): BigDecimal {
        val journalId = posting.journalByBranch[branchId]
        if (journalId == null || accountId == null) return BigDecimal.ZERO
        return activity.movementOf(posting.organisationId, journalId, accountId)?.amount
            ?: BigDecimal.ZERO
    }
}

/**
 * Answers accounting for the principal of the loans in an opening batch (#618, ADR 0069 N17): what
 * the lines total before it posts, then the loans they become, in the batch's own transaction.
 * Accounting has authorised the act.
 */
@Service
class LoanOpeningDetail(
    private val openings: LoanOpeningStore,
    private val ledger: LoanOpeningLedger,
    private val judge: LoanOpeningJudge,
    private val accounts: OpeningAccountsCheck,
    private val around: OpeningSurroundings,
    private val auditService: AuditService,
) : OpeningSubledgerDetail {
    override val kind = ControlSubledgerKind.LOAN_PRINCIPAL

    /** What secures a loan is in deposits that the same batch may open. */
    override val opensLast = true

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings.totals(LoanOpeningBatch(organisationId, batchId)).map {
            // A loan is in the functional currency (ADR 0069 N9).
            OpeningDetailTotal(
                branchId = it.branchId,
                currencyCode = it.currencyCode,
                signedAmount = it.principal,
                signedFunctionalAmount = it.principal,
                itemCount = it.loans,
            )
        }

    /** The date of the batch may have moved since the loans were stated. */
    override fun requireDatedBy(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ) {
        if (openings.contradicts(LoanOpeningBatch(organisationId, batchId), openingDate)) {
            invalid(
                LoanOpeningErrors.DATE_INVALID,
                "The dates of a loan do not fit the opening date; state it again.",
            )
        }
    }

    /**
     * A member may have asked to leave since their loan was stated. A loan opened for them then
     * would hold back their exit, so the batch is refused.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun posted(posting: OpeningDetailPosting) {
        val batch = LoanOpeningBatch.of(posting)
        val terms = OpeningTerms(judge, posting)
        val members = openings.membersOf(batch)
        if (members.isEmpty()) return
        around.requireStaying(posting.organisationId, members)
        accounts.requireFees(posting, openings.fees(batch), terms)
        val loans =
            forEachPage(batch) { lines ->
                requireFree(posting.organisationId, lines)
                accounts.requireInterest(posting, lines, terms)
                ledger.open(posting, lines.map(terms::loanOf))
                lines.forEach { around.pledge(posting, it) }
            }
        record(LendingAuditActions.LOAN_OPENING_POST, posting, loans)
    }

    /** Refused once anything happened to a loan since. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun reversed(posting: OpeningDetailPosting) {
        val loans =
            forEachPage(LoanOpeningBatch.of(posting)) { lines ->
                if (!ledger.untouched(posting, lines)) {
                    conflict(
                        LoanOpeningErrors.LOAN_MOVED,
                        "Something happened to a loan of this opening since.",
                    )
                }
                lines.forEach { around.free(posting, it) }
                ledger.reverse(posting, lines)
            }
        if (loans > 0) record(LendingAuditActions.LOAN_OPENING_REVERSE, posting, loans)
    }

    private fun requireFree(
        organisationId: UUID,
        lines: List<StatedLoanOpening>,
    ) {
        if (ledger.taken(organisationId, lines.map { it.loan.number }.toSet()).isNotEmpty()) {
            conflict(OpeningFault.NUMBER_TAKEN.code, OpeningFault.NUMBER_TAKEN.detail)
        }
    }

    private fun forEachPage(
        batch: LoanOpeningBatch,
        act: (List<StatedLoanOpening>) -> Unit,
    ): Int {
        val pages =
            generateSequence(openings.next(batch, null, PAGE)) { page ->
                openings.next(batch, page.lastOrNull()?.id, PAGE)
            }.takeWhile { it.isNotEmpty() }
        return pages.sumOf {
            act(it)
            it.size
        }
    }

    private fun record(
        action: String,
        posting: OpeningDetailPosting,
        loans: Int,
    ) = auditService.record(
        LendingAuditCommands.created(
            action,
            posting.actorId,
            LoanOpeningBatch.of(posting),
            mapOf("loans" to loans, "valueDate" to posting.openingDate.toString()),
        ),
    )

    private companion object {
        const val PAGE = 500
    }
}

/** What old loans need of the members and their deposits. It checks no permission. */
@Component
class OpeningSurroundings(
    private val members: AdmittedMembers,
    private val pledges: LoanPledges,
) {
    /** Locks [memberIds] and refuses when one of them left or is leaving. */
    fun requireStaying(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ) {
        if (members.lock(organisationId, memberIds).size != memberIds.size) {
            conflict(
                LoanOpeningErrors.MEMBER_NOT_ELIGIBLE,
                "A member of the batch is leaving or has left; take their loan out.",
            )
        }
    }

    /** Pledges the member's deposits for the loan of [line] as it was in the old books. */
    fun pledge(
        posting: OpeningDetailPosting,
        line: StatedLoanOpening,
    ) {
        if (line.loan.pledged.signum() == 0) return
        val missing = pledges.raiseTo(line.toPledged(posting), line.loan.pledged, posting.actorId)
        if (missing.signum() > 0) {
            conflict(
                LoanOpeningErrors.PLEDGE_TOO_HIGH,
                "A member's deposits do not cover what secures their loan.",
            )
        }
    }

    /** Frees what [pledge] pledged. */
    fun free(
        posting: OpeningDetailPosting,
        line: StatedLoanOpening,
    ) {
        if (line.loan.pledged.signum() == 0) return
        pledges.lowerTo(line.toPledged(posting), BigDecimal.ZERO, posting.actorId)
    }

    private fun StatedLoanOpening.toPledged(posting: OpeningDetailPosting) =
        PledgedLoan(posting.organisationId, loan.memberId, id, currencyCode)
}

/**
 * The interest that old loans had earned, against the line of the control account for interest
 * receivable. The same lines state it, and [LoanOpeningDetail] moves it with them.
 */
@Service
class LoanInterestOpeningDetail(
    private val openings: LoanOpeningStore,
) : OpeningSubledgerDetail {
    override val kind = ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings
            .totals(LoanOpeningBatch(organisationId, batchId))
            .filter { it.owingInterest > 0 }
            .map {
                OpeningDetailTotal(
                    branchId = it.branchId,
                    currencyCode = it.currencyCode,
                    signedAmount = it.accruedInterest,
                    signedFunctionalAmount = it.accruedInterest,
                    itemCount = it.owingInterest,
                )
            }

    override fun posted(posting: OpeningDetailPosting) = Unit

    override fun reversed(posting: OpeningDetailPosting) = Unit
}

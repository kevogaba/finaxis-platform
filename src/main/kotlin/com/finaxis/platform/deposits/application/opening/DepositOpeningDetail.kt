package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Answers accounting for the control line of [policy]'s family in an opening batch (#591, ADR 0068
 * N14): what the family's lines total before it posts, then the accounts and movements they
 * become, in the batch's own transaction. Accounting has authorised the act; one audit row for
 * each family says how many accounts it moved.
 */
open class DepositOpeningDetail(
    private val policy: FamilyPolicy,
    private val openings: DepositOpeningStore,
    private val members: DepositMembers,
    private val auditService: AuditService,
) : OpeningSubledgerDetail {
    override val kind = policy.controlKind

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings.totals(scope(organisationId), batchId).map {
            // An account is in the functional currency (ADR 0068 D4), and deposits are a credit.
            OpeningDetailTotal(
                branchId = it.branchId,
                currencyCode = it.currencyCode,
                signedAmount = it.amount.negate(),
                signedFunctionalAmount = it.amount.negate(),
                itemCount = it.accounts,
            )
        }

    /** The date of the batch may have moved since the lines were stated. */
    override fun requireDatedBy(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ) {
        if (openings.contradicts(scope(organisationId), batchId, openingDate)) {
            invalid(
                DepositAccountErrors.OPENING_LAST_USE_INVALID,
                "An account was last used after the opening date, or its term does not run on it.",
            )
        }
    }

    /**
     * An agreed monthly amount starts in the first month that is still ahead, or has just begun, on
     * the opening date: books opened at a month's end ask for nothing more of that month.
     *
     * A member may have asked to leave since their line was stated; an account opened for them
     * then would hold back their exit, so the batch is refused.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun posted(posting: OpeningDetailPosting) =
        move(posting, DepositAuditActions.OPENING_POST) {
            val stated = openings.membersOf(it, posting.batchId)
            if (members.lockStaying(posting.organisationId, stated).size != stated.size) {
                conflict(
                    DepositAccountErrors.MEMBER_NOT_ELIGIBLE,
                    "A member of the batch is leaving or has left; take their line out.",
                )
            }
            openings.open(it, posting, posting.openingDate.plusDays(1).withDayOfMonth(1))
        }

    /** Refused once an account no longer holds what the opening gave it. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun reversed(posting: OpeningDetailPosting) =
        move(posting, DepositAuditActions.OPENING_REVERSE) {
            if (!openings.stillHeld(it, posting.batchId)) {
                conflict(
                    DepositAccountErrors.REVERSAL_EXCEEDS_BALANCE,
                    "An account no longer has the money this opening gave it, or it is pledged.",
                )
            }
            openings.reverse(it, posting)
        }

    private fun move(
        posting: OpeningDetailPosting,
        action: String,
        movements: (FamilyScope) -> Int,
    ) {
        val scope = scope(posting.organisationId)
        val accounts = openings.totals(scope, posting.batchId).sumOf { it.accounts }
        if (accounts == 0L) return
        val moved = movements(scope)
        if (moved.toLong() != accounts) {
            conflict(
                DepositAccountErrors.OPENING_LINE_STALE,
                "An account of the batch was closed or opened elsewhere since; state it again.",
            )
        }
        auditService.record(DepositAuditCommands.opening(action, policy.family, posting, moved))
    }

    private fun scope(organisationId: UUID) = FamilyScope(organisationId, policy.family)
}

/** The opening of the non-withdrawable deposits. */
@Service
class BosaOpeningDetail(
    openings: DepositOpeningStore,
    members: DepositMembers,
    auditService: AuditService,
) : DepositOpeningDetail(BosaPolicy, openings, members, auditService)

/** The opening of the withdrawable savings. */
@Service
class SavingsOpeningDetail(
    openings: DepositOpeningStore,
    members: DepositMembers,
    auditService: AuditService,
) : DepositOpeningDetail(SavingsPolicy, openings, members, auditService)

/**
 * The interest the old books owed savings accounts, against the line of the control account for
 * interest payable (#592). The savings lines state it, and [SavingsOpeningDetail] moves it with
 * them.
 */
@Service
class SavingsInterestOpeningDetail(
    private val openings: DepositOpeningStore,
) : OpeningSubledgerDetail {
    override val kind = ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings
            .totals(FamilyScope(organisationId, SavingsPolicy.family), batchId)
            .filter { it.owedInterest > 0 }
            .map {
                OpeningDetailTotal(
                    branchId = it.branchId,
                    currencyCode = it.currencyCode,
                    signedAmount = it.accruedInterest.negate(),
                    signedFunctionalAmount = it.accruedInterest.negate(),
                    itemCount = it.owedInterest,
                )
            }

    override fun posted(posting: OpeningDetailPosting) = Unit

    override fun reversed(posting: OpeningDetailPosting) = Unit
}

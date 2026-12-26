package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.domain.ShareAuditActions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Answers accounting for the `SHARE_CAPITAL` line of an opening batch (#557, ADR 0064 S7): what the
 * members' lines total before it posts, then the movements they become, in the batch's own
 * transaction. Accounting has authorised the act; one audit row says how many movements it made.
 */
@Service
class ShareOpeningDetail(
    private val openings: ShareOpeningStore,
    private val positions: SharePositionStore,
    private val auditService: AuditService,
) : OpeningSubledgerDetail {
    override val kind = ControlSubledgerKind.SHARE_CAPITAL

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> =
        openings.totals(organisationId, batchId).map {
            // A share account is in the functional currency (S2), and capital is a credit.
            OpeningDetailTotal(
                branchId = it.branchId,
                currencyCode = it.currencyCode,
                signedAmount = it.amount.negate(),
                signedFunctionalAmount = it.amount.negate(),
                itemCount = it.accounts,
            )
        }

    /** The date of the batch may have moved since the first payments were stated. */
    override fun requireDatedBy(
        organisationId: UUID,
        batchId: UUID,
        openingDate: LocalDate,
    ) {
        if (openings.paidAfter(organisationId, batchId, openingDate)) {
            throw InvalidOperationException(
                ShareAccountErrors.OPENING_FIRST_PAYMENT_INVALID,
                "A member's first payment is after the opening date.",
            )
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun posted(posting: OpeningDetailPosting) =
        move(posting, ShareAuditActions.OPENING_POST, openings::open)

    /** Refused once any of the members has moved shares the opening gave them. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun reversed(posting: OpeningDetailPosting) =
        move(posting, ShareAuditActions.OPENING_REVERSE) {
            if (!openings.stillHeld(it.organisationId, it.batchId)) {
                throw ConflictException(
                    ShareAccountErrors.REVERSAL_EXCEEDS_BALANCE,
                    "A member no longer holds the shares this opening gave them.",
                )
            }
            openings.reverse(it)
        }

    private fun move(
        posting: OpeningDetailPosting,
        action: String,
        movements: (OpeningDetailPosting) -> Int,
    ) {
        val totals = openings.totals(posting.organisationId, posting.batchId)
        if (totals.isEmpty()) return
        totals.map { it.currencyCode }.toSortedSet().forEach {
            positions.lockTotal(posting.organisationId, it, posting.actorId)
        }
        val moved = movements(posting)
        check(moved.toLong() == totals.sumOf { it.accounts }) {
            "An opening moves every account it lists."
        }
        auditService.record(ShareAuditCommands.opening(action, posting, moved))
    }
}

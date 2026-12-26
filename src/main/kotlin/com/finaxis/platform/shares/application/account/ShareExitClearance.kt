package com.finaxis.platform.shares.application.account

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.ShareAuditCommands
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What shares say of a member who is leaving (#561, ADR 0064 S1). Shares are never paid back, so
 * the exit waits until every share is transferred or set off against a loan; then the empty
 * accounts close with it. A dividend not yet paid out does not hold the member: it stays payable.
 *
 * The exit holds the member's row, which every movement of shares takes first (S12), so nothing
 * moves between the last question and the closing.
 */
@Service
class ShareExitClearance(
    private val shares: ShareExitStore,
    private val openings: OpeningBatchDrafts,
    private val tenants: ShareTenantLookup,
    private val auditService: AuditService,
) : MemberExitClearance {
    override val product: String = "shares"

    override fun blockers(exit: MemberExitFacts): Set<String> {
        val batchId = openings.unposted(exit.organisationId)
        val left = shares.unfinished(exit.organisationId, exit.memberId, batchId)
        return setOfNotNull(
            NOT_TRANSFERRED.takeIf { left.held },
            REQUEST_PENDING.takeIf { left.requested },
            OPENING_PENDING.takeIf { left.opening },
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) {
        val today =
            checkNotNull(tenants.lockCurrentBusinessDate(exit.organisationId)) {
                "A tenant whose member leaves has a business date."
            }
        shares
            .closeEmpty(exit.organisationId, exit.memberId, today, actorId)
            .forEach {
                auditService.record(ShareAuditCommands.accountClosed(actorId, it, exit.exitId))
            }
    }

    /** Why an exit waits for the shares. */
    companion object {
        /** The member still holds shares: transfer them or set them off. */
        const val NOT_TRANSFERRED = "shares_not_transferred"

        /** A transfer, an offset or a reversal waits for a decision. */
        const val REQUEST_PENDING = "share_request_pending"

        /** The opening balances that wait to be posted state shares for the member. */
        const val OPENING_PENDING = "share_opening_pending"
    }
}

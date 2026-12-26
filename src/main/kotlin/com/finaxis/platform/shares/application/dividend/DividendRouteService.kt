package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareAccountErrors
import com.finaxis.platform.shares.application.account.ShareAccountReader
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.unseen
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Records where a member wants the dividends of a share account (#564, ADR 0064 S9). */
@Service
@Transactional
class DividendRouteService(
    private val guard: SharePermissionGuard,
    private val accounts: ShareAccountReader,
    private val routes: DividendRouteStore,
    private val auditService: AuditService,
) {
    /**
     * Sends the dividends of [accountId] by [route] from the next payout on, null for the by-laws'
     * default. It needs `share_movement.post` at the account's branch. A route no module serves yet
     * may be chosen: until one does, the money stays payable to the member.
     */
    fun choose(
        actor: ShareActor,
        accountId: UUID,
        route: DividendPayoutRoute?,
    ): ShareAccount {
        val organisationId = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                organisationId,
                SharePermissions.MOVEMENT_POST,
            )
        val account =
            accounts.account(organisationId, accountId, visibility.restriction)
                ?: throw unseen(visibility)
        if (!routes.choose(organisationId, accountId, route, actor.actorId)) {
            conflict(ShareAccountErrors.ACCOUNT_CLOSED, "The share account is closed.")
        }
        auditService.record(ShareAuditCommands.payoutRoute(actor.actorId, account, route))
        return account.copy(dividendPayoutRoute = route)
    }
}

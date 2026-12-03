package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountAggregate
import com.finaxis.platform.accounting.domain.GlAccountLifecycle
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.GlAccountTransition
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The chart-of-accounts lifecycle, under the reusable FSM and its maker-checker control.
 *
 * [ChartOfAccountsService] owns what an account *is* — its code, class, placement and the rules
 * that keep the chart structurally valid. This owns how it *moves*: submit, approve, reject and
 * deactivate, each a declared transition that writes a `gl_account_transition_log` row and an
 * audit record. Splitting them that way is why neither can quietly become the other's back door:
 * the create path always lands in `DRAFT` and the update path never changes status.
 *
 * **Approval requires a checker who wrote none of it** (#364). The account's author, its creator,
 * is the only actor who may amend it while it is a `DRAFT` or submit it, as for manual journals and
 * posting rules, so whoever submits is whoever wrote the content; the approver is then refused when
 * they are the author or the latest submitter, and the approval fails closed when the log records
 * no submission at all. Not a different *role*: a role holding both `gl_account.submit` and
 * `gl_account.approve` is legitimate and `TENANT_ADMIN` deliberately holds both, because separation
 * of duties is a property of who acts on a given record, not of how permissions are partitioned.
 *
 * Every entry point first reconciles the command's actor and organisation with the ambient request
 * ([AccountingControls.reconcile]); approval and deactivation refuse the system-actor sentinel; a
 * refused approval or deactivation and a deactivation without a reason are audited `DENIED`.
 */
@Service
class GlAccountLifecycleService(
    private val accounts: GlAccountStore,
    private val writes: GlAccountWriteStore,
    private val makers: GlAccountMakerResolver,
    private val permissions: AccountingPermissionGuard,
    private val transitions: TransitionExecutor,
    private val auditService: AuditService,
    private val controls: AccountingControls,
) {
    /** Submits a draft account for approval: the author's act alone. */
    @Transactional
    fun submit(command: GlAccountTransitionCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        return move(
            command,
            GlAccountTransition.SUBMIT,
            AccountingPermissions.GL_ACCOUNT_SUBMIT,
            underLock = {
                requireAuthor(
                    makers,
                    command.organisationId,
                    command.accountId,
                    command.actorId,
                )
            },
        )
    }

    /**
     * Approves a submitted account, refusing its author, its latest submitter and the system actor.
     *
     * The submitter is read from `gl_account_transition_log` and the author from
     * `gl_account.created_by`, both under the account's row lock. Reading only the latest
     * submitter, as an earlier revision did, let the author of an account approve it whenever
     * someone else had submitted it (COA-03).
     */
    @Transactional
    fun approve(command: GlAccountTransitionCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_APPROVE,
        )
        val attempt = attempt(command, AccountingAuditActions.GL_ACCOUNT_APPROVE)
        controls.requireAccountableActor(attempt)
        // Under the lock, not before it. See `requireDifferentActorFrom`.
        return move(
            command,
            GlAccountTransition.APPROVE,
            permissionAlreadyChecked = true,
            underLock = { requireNeitherAuthorNorSubmitter(command, attempt) },
        )
    }

    /** Rejects a submitted account back to `DRAFT`, with a mandatory reason. */
    @Transactional
    fun reject(command: GlAccountTransitionCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        // Permission first, then the reason. An earlier revision checked the reason first, so an
        // actor holding no accounting permission at all learned from the reason_required response
        // that the operation exists and what it needs. Every other entry point here and in the
        // fiscal-period service gates on the permission first.
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_APPROVE,
        )
        requireReason(command)
        return move(command, GlAccountTransition.REJECT, permissionAlreadyChecked = true)
    }

    /**
     * Withdraws an active account from use.
     *
     * There is no delete anywhere in this design: an account that has ever been referenced must
     * stay resolvable, so `INACTIVE` is the only withdrawal. Before this it was a status write on
     * [ChartOfAccountsService]; it is a transition now, so it leaves history like every other move.
     */
    @Transactional
    fun deactivate(command: GlAccountTransitionCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_DEACTIVATE,
        )
        val attempt = attempt(command, AccountingAuditActions.GL_ACCOUNT_DEACTIVATE)
        controls.requireAccountableActor(attempt)
        controls.requireReason(attempt, command.reason, ::reasonRequired)
        // Two actors, against the account's most recent approver. `INV-10` names GL-account
        // deactivation as privileged, and an earlier revision made it the one privileged transition
        // here that a single actor could complete alone: permission plus a reason and the account
        // was out of the chart. Deactivation changes the shape of every future report, so the actor
        // who put the account into service must not also be the one who withdraws it.
        //
        // Against APPROVE rather than SUBMIT, because approval is the act that made the account
        // usable and the approver is therefore this transition's maker. There is no
        // `gl_account.deactivate_request` code to build a submit/approve pair from, and the
        // catalogue is frozen; actor identity from the transition log is how the fiscal-period
        // service satisfies the same invariant with the codes `V5` seeded.
        return move(
            command,
            GlAccountTransition.DEACTIVATE,
            permissionAlreadyChecked = true,
            underLock = {
                requireDifferentActorFrom(command, attempt, GlAccountTransition.APPROVE)
                requireNotReferencedByActiveRule(command)
            },
        )
    }

    /**
     * Locks the account, validates against the snapshot read under it, and runs the transition.
     *
     * The order is the same every time and each step is where it is for a reason: check the
     * permission, validate the request's own shape, **take the lock**, re-read under it, validate
     * every state- or history-dependent control against that snapshot, then write. [underLock] is
     * how a caller adds one of those controls — the maker-checker checks are exactly that, and
     * running them before the lock is what made them bypassable.
     */
    private fun move(
        command: GlAccountTransitionCommand,
        transition: GlAccountTransition,
        permissionCode: String? = null,
        permissionAlreadyChecked: Boolean = false,
        underLock: () -> Unit = {},
    ): GlAccount {
        if (!permissionAlreadyChecked) {
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                requireNotNull(permissionCode),
            )
        }
        val current =
            accounts.lockForStateChange(command.organisationId, command.accountId)
                ?: throw ResourceNotFoundException(
                    code = NOT_FOUND,
                    safeDetail = "The general-ledger account does not exist.",
                )
        val definition = requireLegal(current, transition)
        underLock()

        // updateStatus, not update: the edit path cannot write a status at all, which is what
        // stops it being a way around this approval. The compare-and-set on the status this
        // transaction observed also makes two concurrent approvals of one account fail rather than
        // both succeeding - an earlier revision read, copied and wrote the whole row, so the later
        // write simply overwrote the earlier one.
        val moved = current.copy(status = definition.to, statusReason = command.reason)
        if (!writes.updateStatus(
                organisationId = command.organisationId,
                accountId = command.accountId,
                from = current.status,
                to = definition.to,
                reason = command.reason,
                actorId = command.actorId,
            )
        ) {
            throw ConflictException(
                code = CONCURRENT_CHANGE,
                safeDetail =
                    "The general-ledger account changed while this transition was in " +
                        "progress.",
            )
        }

        transitions.execute(
            TransitionExecution(
                aggregate =
                    GlAccountAggregate(command.accountId, current.status),
                graph = GlAccountLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = ACTOR_TYPE_USER, id = command.actorId.toString()),
                command =
                    TransitionCommand(
                        reason = command.reason,
                        metadata = mapOf(ORGANISATION_ID to command.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        recordAudit(command, transition, moved)
        return moved
    }

    /**
     * Resolves the transition, reporting an illegal one through the published error contract.
     *
     * The graph raises `TransitionNotAllowedException`, which is reusable-infrastructure vocabulary
     * rather than part of accounting's RFC 9457 contract, so a caller would otherwise see a
     * framework type carrying no stable code.
     */
    private fun requireLegal(
        current: GlAccount,
        transition: GlAccountTransition,
    ) = try {
        GlAccountLifecycle.GRAPH.requireDefinition(current.status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = TRANSITION_NOT_ALLOWED,
            safeDetail = "A ${current.status} account cannot undergo ${transition.name}.",
            cause = ex,
        )
    }

    /**
     * Rejects an actor who also performed the account's most recent [maker] transition, or a
     * system actor, recording the refusal as `DENIED`.
     *
     * **Must run while the account's exclusive row lock is held**, which is why `move` invokes it
     * after `lockForStateChange` rather than each entry point calling it first. The check reads
     * `gl_account_transition_log`, so it looks independent of the account row - the trap.
     * Run before the lock, an approval whose lookup happens while the submission is still
     * uncommitted resolves **no** submitter at all; the submission then commits, `move` reads
     * `PENDING_APPROVAL`, and the same actor approves their own work. Holding the lock removes the
     * window: every transition writes that log under this same lock, so while it is held the most
     * recent [maker] row cannot change.
     */
    private fun requireDifferentActorFrom(
        command: GlAccountTransitionCommand,
        attempt: ControlAttempt,
        maker: GlAccountTransition,
    ) {
        controls.requireNotMaker(
            attempt,
            listOf(makers.lastActorFor(command.organisationId, command.accountId, maker)),
        ) { selfApproval(maker) }
    }

    /**
     * The approval's maker-checker rule, under the lock: the latest submission must be recorded
     * and by someone else, and the account's author is never its approver (#364).
     */
    private fun requireNeitherAuthorNorSubmitter(
        command: GlAccountTransitionCommand,
        attempt: ControlAttempt,
    ) {
        controls.requireRecordedMakerOtherThan(
            attempt,
            makers.lastActorFor(
                command.organisationId,
                command.accountId,
                GlAccountTransition.SUBMIT,
            ),
        ) { selfApproval(GlAccountTransition.SUBMIT) }
        controls.requireNotMaker(
            attempt,
            listOf(makers.authorOf(command.organisationId, command.accountId)),
        ) {
            ForbiddenOperationException(
                code = SELF_APPROVAL,
                safeDetail = "The author of an account cannot approve it.",
            )
        }
    }

    private fun selfApproval(maker: GlAccountTransition) =
        ForbiddenOperationException(code = SELF_APPROVAL, safeDetail = MAKER_DETAIL.getValue(maker))

    private fun attempt(
        command: GlAccountTransitionCommand,
        action: String,
    ) = ControlAttempt(
        actorId = command.actorId,
        organisationId = command.organisationId,
        action = action,
        resourceType = RESOURCE_TYPE_GL_ACCOUNT,
        resourceId = command.accountId,
    )

    /**
     * Refuses deactivation while the account is named by a leg of an approved (`ACTIVE`,
     * `SUPERSEDED` or `RETIRED`) posting-rule version.
     *
     * Run under the account's exclusive [GlAccountStore.lockForStateChange] lock, the same lock
     * [com.finaxis.platform.accounting.application.ledger.PostingEngine] takes in shared mode
     * before it validates a posting's accounts, and posting-rule approval also takes before it
     * validates a version's accounts. That serialises this check against both: a version cannot be
     * approved to reference this account while it is being deactivated, and this account cannot be
     * deactivated out from under a version that just became `ACTIVE`, because whichever transaction
     * gets there first is the one the other waits for.
     *
     * Without the guard the resolver would keep selecting the version for any posting date its
     * effective window still covers - including a `SUPERSEDED` or `RETIRED` one resolving a
     * backdated posting - and every posting through it would fail at the engine's account
     * eligibility check instead, far from the change that caused it.
     */
    private fun requireNotReferencedByActiveRule(command: GlAccountTransitionCommand) {
        if (accounts.hasActivePostingRuleLegs(command.organisationId, command.accountId)) {
            throw ConflictException(
                code = REFERENCED_BY_ACTIVE_RULE,
                safeDetail =
                    "The account is used by an in-force posting rule and cannot be deactivated " +
                        "until that rule is retired or amended.",
            )
        }
    }

    private fun requireReason(command: GlAccountTransitionCommand) {
        if (command.reason.isNullOrBlank()) {
            throw reasonRequired()
        }
    }

    private fun reasonRequired() =
        InvalidOperationException(
            code = REASON_REQUIRED,
            safeDetail = "This chart-of-accounts operation requires a reason.",
        )

    private fun recordAudit(
        command: GlAccountTransitionCommand,
        transition: GlAccountTransition,
        moved: GlAccount,
    ) {
        val (action, severity) = AUDIT_ACTIONS.getValue(transition)
        // The reason is on the account row and its transition log, which accounting permissions
        // gate; the audit row is read by every audit.view holder and kept for seven years, so it
        // carries the reason's length and not its text (#366).
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = action,
                resourceType = RESOURCE_TYPE_GL_ACCOUNT,
                resourceId = command.accountId,
                severity = severity,
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.ACCOUNT_CODE to moved.code.value,
                            AccountingAuditCommands.STATUS to moved.status.name,
                        ),
            ),
        )
    }

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
        const val RESOURCE_TYPE_GL_ACCOUNT = "GL_ACCOUNT"
        const val ORGANISATION_ID = "organisationId"
        const val NOT_FOUND = "accounting.gl_account_not_found"
        const val SELF_APPROVAL = "accounting.gl_account_self_approval"
        const val REASON_REQUIRED = "accounting.gl_account_reason_required"
        const val TRANSITION_NOT_ALLOWED = "accounting.gl_account_transition_not_allowed"
        const val CONCURRENT_CHANGE = "accounting.gl_account_concurrent_change"
        const val REFERENCED_BY_ACTIVE_RULE = "accounting.gl_account_referenced_by_active_rule"

        /**
         * The audit action a rejection records.
         *
         * Not a permission code: rejection is authorised by `gl_account.approve`, because the
         * checker who can approve is exactly who can refuse. It still needs an action of its own.
         * An earlier revision recorded a rejection as `gl_account.update`, and the audit query API
         * filters on an exact action, so a rejection was unsearchable and indistinguishable from an
         * ordinary amendment — while the only thing in its metadata that hinted otherwise was the
         * resulting status.
         */
        const val REJECT_ACTION = "gl_account.reject"

        /** Which act the different-actor rule is protecting, phrased for the caller. */
        val MAKER_DETAIL =
            mapOf(
                GlAccountTransition.SUBMIT to
                    "The actor who submitted an account change cannot approve it, and an " +
                    "approval needs a recorded submission.",
                GlAccountTransition.APPROVE to
                    "The actor who approved an account cannot also deactivate it.",
            )

        /**
         * The audit action each transition records, and the severity it carries.
         *
         * `APPROVE` and `DEACTIVATE` come from [AccountingAuditActions], which is the registry of
         * **high-risk** actions the audit-coverage ratchet tracks; these two are what it was
         * waiting on. `SUBMIT` and `REJECT` are not high-risk operations — a submission changes
         * nothing a report can see and a rejection returns an account to `DRAFT` — so they take
         * their names from the permission codes instead and are recorded at `MEDIUM`. Putting
         * them in the high-risk registry would say something about them that is not true.
         */
        val AUDIT_ACTIONS =
            mapOf(
                GlAccountTransition.SUBMIT to
                    (AccountingPermissions.GL_ACCOUNT_SUBMIT to AuditSeverity.MEDIUM),
                GlAccountTransition.APPROVE to
                    (AccountingAuditActions.GL_ACCOUNT_APPROVE to AuditSeverity.HIGH),
                GlAccountTransition.REJECT to (REJECT_ACTION to AuditSeverity.MEDIUM),
                GlAccountTransition.DEACTIVATE to
                    (AccountingAuditActions.GL_ACCOUNT_DEACTIVATE to AuditSeverity.HIGH),
            )
    }
}

/** A request to move one GL account to its next lifecycle state. */
data class GlAccountTransitionCommand(
    val organisationId: UUID,
    val accountId: UUID,
    val actorId: UUID,
    val reason: String? = null,
)

/**
 * Refuses [actorId] unless it is the account's author (#364): a `DRAFT` is amended and submitted by
 * whoever created it and nobody else, so the content an approver reviews was written by one person,
 * and that person cannot be the approver. Shared by [ChartOfAccountsService.update] and
 * [GlAccountLifecycleService.submit], each calling it under the account's row lock.
 */
internal fun requireAuthor(
    makers: GlAccountMakerResolver,
    organisationId: UUID,
    accountId: UUID,
    actorId: UUID,
) {
    if (makers.authorOf(organisationId, accountId) != actorId) {
        throw ForbiddenOperationException(
            code = PostingErrorCodes.GL_ACCOUNT_NOT_THE_MAKER,
            safeDetail = "Only the author of a draft account may amend or submit it.",
        )
    }
}

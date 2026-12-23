package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ChartHierarchyLock
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rates.recordSuccess
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionAggregate
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionLifecycle
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionTransition
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A tenant's adoption of its pack's chart of accounts (#523, ADR 0061 D8, B8): one person
 * requests a template and another approves it, and the approval creates, classifies, submits and
 * approves every account in one transaction, parents first.
 *
 * The approval is the authority for the accounts it creates: the maker's acts run while the
 * checker is the caller, so they use the unchecked entry points of the chart services and neither
 * `gl_account.create` nor `.approve` is needed. Every person rule of those services still holds.
 */
@Service
@Suppress("LongParameterList")
class ChartTemplateAdoptionService(
    private val adoptions: ChartTemplateAdoptionStore,
    private val templates: ChartTemplateStore,
    private val gate: ChartTemplateGate,
    private val classifier: ChartTemplateClassifier,
    private val chart: ChartOfAccountsService,
    private val lifecycle: GlAccountLifecycleService,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val hierarchyLock: ChartHierarchyLock,
    private val transitions: TransitionExecutor,
    private val auditService: AuditService,
    private val snapshots: SnapshotIsolationGuard,
) {
    /** Requests [templateId] in [languageCode]; the accounts are created only on approval. */
    @Transactional
    fun request(
        organisationId: UUID,
        actorId: UUID,
        templateId: UUID,
        languageCode: String,
    ): ChartTemplateAdoption {
        controls.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.CHART_TEMPLATE_ADOPT,
        )
        val attempt =
            attempt(organisationId, actorId, AccountingAuditActions.CHART_TEMPLATE_ADOPT, null)
        controls.requireAccountableActor(attempt)
        val template = requireTemplate(templateId)
        gate.requireAdoptable(organisationId, template, languageCode)
        val created =
            try {
                adoptions.create(
                    NewChartTemplateAdoption(organisationId, templateId, languageCode, actorId),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_EXISTS,
                    safeDetail = "The organisation already has an open or approved adoption.",
                    cause = ex,
                )
            }
        record(attempt.copy(resourceId = created.id), created)
        return created
    }

    /**
     * Approves a pending request as a second person and creates the whole chart. It runs inside
     * the caller's `SERIALIZABLE` transaction, so any refusal leaves nothing behind.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun approve(
        organisationId: UUID,
        actorId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption {
        controls.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.CHART_TEMPLATE_APPROVE,
        )
        val attempt =
            attempt(
                organisationId,
                actorId,
                AccountingAuditActions.CHART_TEMPLATE_APPROVE,
                adoptionId,
            )
        controls.requireAccountableActor(attempt)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.SERIALIZABLE,
            "A chart template approval",
        )
        val pending = lockPending(organisationId, adoptionId)
        controls.requireNotMaker(attempt, listOf(pending.createdBy), ::selfApproval)
        val template = requireTemplate(pending.chartTemplateId)
        // Before the gate, so that the emptiness it checks cannot move under this transaction.
        hierarchyLock.lockChartOfAccounts(organisationId)
        val pack = gate.requireAdoptable(organisationId, template, pending.languageCode)
        val plan = ChartTemplatePlan.of(templates.accountsOf(template.id))
        createAccounts(pending, actorId, pack, plan)
        val approved =
            decide(
                pending,
                ChartTemplateAdoptionTransition.APPROVE,
                ChartTemplateAdoptionDecision(
                    ChartTemplateAdoptionStatus.APPROVED,
                    actorId,
                    accountCount = plan.size,
                ),
            )
        record(
            attempt,
            approved,
            mapOf(AccountingAuditCommands.ACCOUNT_COUNT to plan.size),
            AuditSeverity.HIGH,
        )
        return approved
    }

    /** Refuses a pending request as a second person, with a reason kept on the row. */
    @Transactional
    fun reject(
        organisationId: UUID,
        actorId: UUID,
        adoptionId: UUID,
        reason: String?,
    ): ChartTemplateAdoption {
        controls.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.CHART_TEMPLATE_APPROVE,
        )
        val attempt =
            attempt(
                organisationId,
                actorId,
                AccountingAuditActions.CHART_TEMPLATE_REJECT,
                adoptionId,
            )
        controls.requireAccountableActor(attempt)
        controls.requireReason(
            attempt,
            reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_REASON_REQUIRED,
                    safeDetail = "Rejecting an adoption requires a reason.",
                )
            },
        )
        val pending = lockPending(organisationId, adoptionId)
        controls.requireNotMaker(attempt, listOf(pending.createdBy), ::selfApproval)
        val rejected =
            decide(
                pending,
                ChartTemplateAdoptionTransition.REJECT,
                ChartTemplateAdoptionDecision(
                    ChartTemplateAdoptionStatus.REJECTED,
                    actorId,
                    reason = reason,
                ),
            )
        record(attempt, rejected, AccountingAuditCommands.reasonLength(reason))
        return rejected
    }

    /** Withdraws a pending request. Only its maker may. */
    @Transactional
    fun withdraw(
        organisationId: UUID,
        actorId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption {
        controls.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.CHART_TEMPLATE_ADOPT,
        )
        val attempt =
            attempt(
                organisationId,
                actorId,
                AccountingAuditActions.CHART_TEMPLATE_WITHDRAW,
                adoptionId,
            )
        controls.requireAccountableActor(attempt)
        val pending = lockPending(organisationId, adoptionId)
        if (pending.createdBy != actorId) {
            controls.refuse(
                attempt,
                ForbiddenOperationException(
                    code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_THE_MAKER,
                    safeDetail = "Only the person who requested the adoption may withdraw it.",
                ),
            )
        }
        val withdrawn =
            decide(
                pending,
                ChartTemplateAdoptionTransition.WITHDRAW,
                ChartTemplateAdoptionDecision(ChartTemplateAdoptionStatus.WITHDRAWN, actorId),
            )
        record(attempt, withdrawn)
        return withdrawn
    }

    private fun createAccounts(
        adoption: ChartTemplateAdoption,
        checkerId: UUID,
        pack: ClassificationRequirements.ActivePack,
        plan: List<ChartTemplateAccount>,
    ) {
        val available = classifier.linesOf(pack)
        val ids = HashMap<String, UUID>(plan.size)
        plan.forEach { account ->
            val draft = chart.createForAdoption(command(adoption, account, ids))
            ids[account.accountCode] = draft.id
            classifier.classify(draft, account, available, pack, adoption.createdBy)
            lifecycle.submitForAdoption(
                GlAccountTransitionCommand(adoption.organisationId, draft.id, adoption.createdBy),
            )
            lifecycle.approveForAdoption(
                GlAccountTransitionCommand(adoption.organisationId, draft.id, checkerId),
            )
        }
    }

    private fun command(
        adoption: ChartTemplateAdoption,
        account: ChartTemplateAccount,
        ids: Map<String, UUID>,
    ) = CreateGlAccountCommand(
        organisationId = adoption.organisationId,
        actorId = adoption.createdBy,
        code = AccountCode(account.accountCode),
        name = account.names.getValue(adoption.languageCode),
        accountClass = account.accountClass,
        usage = account.usage,
        parentAccountId = account.parentCode?.let(ids::getValue),
        isContraAccount = account.isContraAccount,
        manualPostingAllowed = account.manualPostingAllowed,
        isControlAccount = account.controlSubledgerKind != null,
        controlSubledgerKind = account.controlSubledgerKind,
        currencyCode = null,
        designation = account.designation,
        isMonetary = account.isMonetary,
        balanceWatch = account.balanceWatch,
    )

    private fun requireTemplate(templateId: UUID): ChartTemplate =
        templates.find(templateId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.CHART_TEMPLATE_NOT_FOUND,
                safeDetail = "The chart template does not exist.",
            )

    private fun lockPending(
        organisationId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption {
        val adoption =
            adoptions.lock(organisationId, adoptionId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_FOUND,
                    safeDetail = "The adoption does not exist.",
                )
        if (adoption.status != ChartTemplateAdoptionStatus.PENDING_APPROVAL) {
            throw notPending()
        }
        return adoption
    }

    private fun decide(
        pending: ChartTemplateAdoption,
        transition: ChartTemplateAdoptionTransition,
        decision: ChartTemplateAdoptionDecision,
    ): ChartTemplateAdoption {
        val decided = adoptions.decide(pending, decision) ?: throw notPending()
        transitions.execute(
            TransitionExecution(
                aggregate = ChartTemplateAdoptionAggregate(pending.id, pending.status),
                graph = ChartTemplateAdoptionLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = "USER", id = decision.decidedBy.toString()),
                command =
                    TransitionCommand(
                        reason = decision.reason,
                        metadata = mapOf("organisationId" to pending.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        return decided
    }

    private fun notPending() =
        ConflictException(
            code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_PENDING,
            safeDetail = "The adoption is no longer awaiting approval.",
        )

    private fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_SELF_APPROVAL,
            safeDetail = "The person who requested the adoption cannot decide it.",
        )

    private fun attempt(
        organisationId: UUID,
        actorId: UUID,
        action: String,
        adoptionId: UUID?,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = adoptionId,
    )

    private fun record(
        attempt: ControlAttempt,
        adoption: ChartTemplateAdoption,
        facts: Map<String, Any?> = emptyMap(),
        severity: AuditSeverity = AuditSeverity.MEDIUM,
    ) {
        auditService.recordSuccess(
            attempt,
            severity,
            mapOf<String, Any?>(AccountingAuditCommands.STATUS to adoption.status.name) + facts,
        )
    }

    private companion object {
        const val RESOURCE_TYPE = "CHART_TEMPLATE_ADOPTION"
    }
}

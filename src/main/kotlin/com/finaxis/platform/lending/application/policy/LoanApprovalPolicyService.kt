package com.finaxis.platform.lending.application.policy

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingApprovalAct
import com.finaxis.platform.lending.application.LendingChangeRecorder
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.routeOf
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * The policies that say who approves which loans (#606, ADR 0069 N2). A version is proposed whole
 * and never edited, a second person approves or rejects it, and the next one supersedes it. Every
 * act checks its permission first, tenant-wide, and writes its audit and change-log rows in its
 * transaction.
 */
@Service
class LoanApprovalPolicyService(
    private val guard: LendingPermissionGuard,
    private val policies: LoanApprovalPolicyStore,
    private val checks: LoanPolicyChecks,
    private val decisions: LendingDecisions,
    private val changes: LendingChangeRecorder,
) {
    /** Proposes the next version of the policy [terms] names, or the first of a new one. */
    @Transactional
    fun propose(
        actor: LendingActor,
        terms: LoanPolicyTerms,
    ): LoanApprovalPolicy {
        require(actor, LendingPermissions.POLICY_PROPOSE)
        val organisation = actor.organisationId
        val predecessor = policies.approved(organisation, terms.code, forUpdate = false)
        checks.requireAdmissible(organisation, terms, predecessor, lock = false)
        val policy =
            try {
                policies.insert(organisation, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LendingErrors.PENDING_EXISTS,
                    "A version of this policy already waits for a decision.",
                    ex,
                )
            }
        changes.proposed(
            LendingAuditActions.POLICY_PROPOSE,
            actor.actorId,
            policy,
            TABLE,
            mapOf(
                "code" to terms.code,
                "name" to terms.name,
                "effective_from" to terms.effectiveFrom,
                "stages" to terms.stages.map(::stated),
            ),
        )
        return policy
    }

    /**
     * Approves a version another person proposed, closing the approved one the day before it
     * starts. The lock order is the pending row, the organisation `FOR SHARE` (only when the
     * proposer approves), the approved version, then the business date `FOR SHARE`.
     */
    @Transactional
    fun approve(
        actor: LendingActor,
        policyId: UUID,
    ): LoanApprovalPolicy {
        require(actor, LendingPermissions.POLICY_APPROVE)
        val organisation = actor.organisationId
        val pending = lockPending(actor, policyId)
        val action = LendingAuditActions.POLICY_APPROVE
        decisions.requireApprover(actor, pending, LendingApprovalAct.POLICY, action)
        val predecessor = policies.approved(organisation, pending.terms.code, forUpdate = true)
        checks.requireAdmissible(organisation, pending.terms, predecessor, lock = true)
        predecessor?.let { supersede(actor, it, pending) }
        return decide(actor, pending, DecisionStatus.APPROVED, action)
    }

    /** Rejects a version another person proposed, with a reason. */
    @Transactional
    fun reject(
        actor: LendingActor,
        policyId: UUID,
        reason: String?,
    ): LoanApprovalPolicy {
        require(actor, LendingPermissions.POLICY_APPROVE)
        val stated = requireReason(reason)
        val pending = lockPending(actor, policyId)
        val action = LendingAuditActions.POLICY_REJECT
        decisions.requireRejecter(actor, pending, action)
        return decide(actor, pending, DecisionStatus.REJECTED, action, stated)
    }

    /** Withdraws a version; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        policyId: UUID,
    ): LoanApprovalPolicy {
        require(actor, LendingPermissions.POLICY_PROPOSE)
        val pending = lockPending(actor, policyId)
        val action = LendingAuditActions.POLICY_WITHDRAW
        decisions.requireProposer(actor, pending, action)
        return decide(actor, pending, DecisionStatus.WITHDRAWN, action)
    }

    /** One version of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: LendingActor,
        policyId: UUID,
    ): LoanApprovalPolicy {
        require(actor, LendingPermissions.POLICY_VIEW)
        return policies.find(actor.organisationId, policyId) ?: throw ResourceNotFoundException()
    }

    /** A page of versions, by code and then the newest first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: LendingActor,
        filter: LoanPolicyFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanApprovalPolicy> {
        require(actor, LendingPermissions.POLICY_VIEW)
        requireValidPage(page, size)
        return policies.list(actor.organisationId, filter, page, size)
    }

    /** The stages a loan of [amount] with [flags] would go through under one version, in order. */
    @GatedRead
    @Transactional(readOnly = true)
    fun route(
        actor: LendingActor,
        policyId: UUID,
        amount: BigDecimal,
        flags: Set<LoanFlag>,
    ): LoanRoute {
        val policy = get(actor, policyId)
        if (amount.signum() == 0 || !LoanAmounts.fits(amount, policy.currencyCode)) {
            invalid(LendingErrors.FIELD_INVALID, "The amount is not one of a loan.", "amount")
        }
        return LoanRoute(policy.currencyCode, routeOf(policy.terms.stages, amount, flags))
    }

    private fun lockPending(
        actor: LendingActor,
        policyId: UUID,
    ): LoanApprovalPolicy {
        val policy =
            policies.find(actor.organisationId, policyId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        decisions.requirePending(policy)
        return policy
    }

    /** Closes [predecessor] the day before [successor] starts; the row is already locked. */
    private fun supersede(
        actor: LendingActor,
        predecessor: LoanApprovalPolicy,
        successor: LoanApprovalPolicy,
    ) {
        val ends = successor.terms.effectiveFrom.minusDays(1)
        check(policies.supersede(predecessor, ends, actor.actorId)) {
            "The locked approved version was not superseded."
        }
        changes.superseded(
            actor.actorId,
            readBack(predecessor),
            TABLE,
            listOf(ColumnChange.modified("effective_to", null, ends)),
        )
    }

    private fun decide(
        actor: LendingActor,
        policy: LoanApprovalPolicy,
        to: DecisionStatus,
        action: String,
        reason: String? = null,
    ): LoanApprovalPolicy {
        check(policies.decide(policy, to, actor.actorId, reason)) {
            "The locked pending version was not decided."
        }
        val after = readBack(policy)
        changes.decided(action, actor.actorId, after, TABLE)
        return after
    }

    private fun readBack(policy: LoanApprovalPolicy): LoanApprovalPolicy =
        checkNotNull(policies.find(policy.organisationId, policy.id))

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private fun stated(stage: PolicyStage): Map<String, Any?> =
        mapOf(
            "sequence" to stage.sequence,
            "stage_type" to stage.type,
            "band_from" to stage.band.above,
            "band_to" to stage.band.upTo,
            "flags" to stage.flags.sorted().map { it.name },
            "scope" to stage.scope,
            "quorum" to stage.quorum,
            "rejection_rule" to stage.rejectionRule,
            "may_override_appraisal" to stage.mayOverrideAppraisal,
        )

    private companion object {
        const val TABLE = "approval_policy"
    }
}

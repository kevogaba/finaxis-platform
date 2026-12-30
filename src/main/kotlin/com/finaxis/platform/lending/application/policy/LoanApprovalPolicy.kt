package com.finaxis.platform.lending.application.policy

import com.finaxis.platform.lending.application.DecidedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.PolicyStage
import java.time.LocalDate
import java.util.UUID

/** What a proposer states about a policy; [code] is what its versions share. */
data class LoanPolicyTerms(
    val code: String,
    val name: String,
    val effectiveFrom: LocalDate,
    val stages: List<PolicyStage>,
)

/** One version of a policy that says who approves which loans (`approval_policy`). */
data class LoanApprovalPolicy(
    override val id: UUID,
    override val organisationId: UUID,
    val versionNumber: Int,
    val currencyCode: String,
    val terms: LoanPolicyTerms,
    val effectiveTo: LocalDate?,
    override val decision: Decision,
    val rowVersion: Long,
) : DecidedRecord {
    override val resourceType = "LOAN_APPROVAL_POLICY"

    override fun auditFacts(): Map<String, Any> =
        mapOf(
            "policyCode" to terms.code,
            "versionNumber" to versionNumber,
            "effectiveFrom" to terms.effectiveFrom.toString(),
            "stageCount" to terms.stages.size,
        )
}

/** The stages one loan goes through, in order; their amounts are in [currencyCode]. */
data class LoanRoute(
    val currencyCode: String,
    val stages: List<PolicyStage>,
)

/** Which versions a list shows; a null leaves the choice open. */
data class LoanPolicyFilter(
    val code: String? = null,
    val status: DecisionStatus? = null,
)

/** `approval_policy` and its stages (`V138`), always within one tenant. */
interface LoanApprovalPolicyStore {
    /**
     * Inserts the next version of the policy as `PENDING`. A second pending version of one code
     * fails with a `DuplicateKeyException`.
     */
    fun insert(
        organisationId: UUID,
        terms: LoanPolicyTerms,
        proposedBy: UUID,
    ): LoanApprovalPolicy

    /** One version of any status, locked `FOR UPDATE` when asked. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): LoanApprovalPolicy?

    /** The open approved version of [code], which the next one supersedes. */
    fun approved(
        organisationId: UUID,
        code: String,
        forUpdate: Boolean,
    ): LoanApprovalPolicy?

    /** The version of [code] that applies on [date], open or already superseded. */
    fun inForce(
        organisationId: UUID,
        code: String,
        date: LocalDate,
    ): LoanApprovalPolicy?

    /** The row of each stage of a version, which an application's route names. */
    fun stageIds(
        organisationId: UUID,
        policyId: UUID,
    ): Map<PolicyStage, UUID>

    /** Moves a `PENDING` version to [to]; false when it was not pending. */
    fun decide(
        policy: LoanApprovalPolicy,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Closes an approved version on [effectiveTo]; false when it was not approved. */
    fun supersede(
        policy: LoanApprovalPolicy,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean

    /** A page of versions, by code and then the newest first. */
    fun list(
        organisationId: UUID,
        filter: LoanPolicyFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanApprovalPolicy>
}

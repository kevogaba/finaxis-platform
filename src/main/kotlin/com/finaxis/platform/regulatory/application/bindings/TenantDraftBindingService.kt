package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The tenant draft's regulatory binding (#512, ADR 0060 W2; the lifecycle-facing port
 * [TenantRegulatoryBindings]). A tenant's draft names a pack; the binding is pending until the
 * tenant's own checker approves the tenant, and then it is in force from the tenant's opening
 * business date. A rejected tenant's pending binding is rejected with it.
 *
 * Every write runs in the caller's transaction (`MANDATORY`), so a binding commits or rolls back
 * with the tenant. Each act takes its locks in the plan's order: the organisation `FOR SHARE`
 * first ([BindingTenantFacts.lockShared]), then the tenant's bindings, then the pack `FOR SHARE`.
 * A draft act does not read `business_date`, because the opening date is passed in by the approval
 * that already holds it.
 *
 * The organisation `FOR SHARE` lock does not serialise two binding acts against each other: two
 * proposals for one tenant both take it, and both may read no pending binding. Their serialisation
 * comes from the lifecycle's `FOR NO KEY UPDATE` on the organisation row, which conflicts with
 * `FOR SHARE`, and, for two requests that race past the pending check, from the partial unique
 * index `uq_organisation_regulatory_binding_pending`: the store maps that violation to
 * `regulatory.binding_pending_exists`, and the second request is refused with it.
 *
 * A refusal of an identity rule (a system actor, a requester who is also the checker, an amend by
 * someone other than the requester) is recorded `DENIED` through [RegulatoryBindingAudit] before
 * it is thrown. A tenant whose status does not allow the act is refused `tenantNotOperating` and
 * recorded the same way, for the acts that have one (propose, approve, reject); a submission has no
 * act of its own, so its refusal is thrown without a row. Other refusals (a market, a pack, a
 * missing binding) are thrown without a row. The store's own refusals (a pending or overlapping
 * binding a concurrent act wrote) are rethrown as they are.
 */
@Service
class TenantDraftBindingService(
    private val store: OrganisationRegulatoryBindingStore,
    private val facts: BindingTenantFacts,
    private val rules: RegulatoryBindingRules,
    private val audit: RegulatoryBindingAudit,
    private val changes: RegulatoryBindingChangeRows,
    private val clock: Clock,
) : TenantRegulatoryBindings {
    override fun requireDeployedMarket(countryCode: String) {
        rules.requireDeployed(countryCode)
    }

    /**
     * Proposes [packCode] as the draft's pending binding (null names none). The lifecycle's draft
     * create refuses the system actor before it calls this, so the system-actor refusal here, which
     * is recorded `DENIED` for a tenant that exists, is reached only by another caller.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun proposeForDraft(
        organisationId: UUID,
        countryCode: String,
        packCode: String?,
        actorId: UUID,
    ) {
        val tenant = lockTenant(organisationId)
        requireTenantStatus(
            tenant,
            TenantStatus.DRAFT_STATUSES,
            RegulatoryBindingAct.REQUEST,
            actorId,
        )
        requirePerson(organisationId, actorId, RegulatoryBindingAct.REQUEST)
        rules.requireDeployed(countryCode)
        val pending = store.lockPending(organisationId)
        if (packCode == null) {
            if (pending != null) rules.requirePackById(countryCode, pending.packId)
            return
        }
        val pack = rules.requirePackByCode(countryCode, packCode)
        when {
            pending == null -> {
                request(organisationId, pack.id, pack.packCode, actorId)
            }

            pending.packId == pack.id -> {
                return
            }

            pending.requestedBy != actorId -> {
                refuse(
                    RegulatoryBindingAct.REQUEST,
                    actorId,
                    organisationId,
                    RegulatoryBindingErrors.bindingPackChangeNotRequester,
                    pending.id,
                )
            }

            else -> {
                withdraw(pending, actorId)
                request(organisationId, pack.id, pack.packCode, actorId)
            }
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun requireForSubmission(
        organisationId: UUID,
        countryCode: String,
    ) {
        requireSubmittableTenant(organisationId)
        val pending =
            store.lockPending(organisationId) ?: throw RegulatoryBindingErrors.bindingRequired
        rules.requirePackById(countryCode, pending.packId)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun activateForApproval(
        organisationId: UUID,
        countryCode: String,
        openingBusinessDate: LocalDate,
        approverId: UUID,
    ) {
        val tenant = lockTenant(organisationId)
        requireTenantStatus(
            tenant,
            TenantStatus.APPROVAL_STATUSES,
            RegulatoryBindingAct.APPROVE,
            approverId,
        )
        requirePerson(organisationId, approverId, RegulatoryBindingAct.APPROVE)
        val pending =
            store.lockPending(organisationId) ?: throw RegulatoryBindingErrors.bindingRequired
        val pack = rules.requirePackById(countryCode, pending.packId)
        if (approverId == pending.requestedBy) {
            refuse(
                RegulatoryBindingAct.APPROVE,
                approverId,
                organisationId,
                RegulatoryBindingErrors.checkerIsRequester,
                pending.id,
            )
        }
        if (!store.activate(pending, openingBusinessDate, approverId, now())) {
            throw RegulatoryBindingErrors.bindingStale
        }
        val after = reread(organisationId, pending.id)
        audit.approved(approverId, after, pack.packCode, BindingOrigin.TENANT_DRAFT, null)
        changes.transitioned(approverId, pending, after, approverId)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun rejectWithDraft(
        organisationId: UUID,
        rejecterId: UUID,
        reason: String,
    ) {
        val tenant = lockTenant(organisationId)
        requireTenantStatus(
            tenant,
            TenantStatus.REJECTION_STATUSES,
            RegulatoryBindingAct.REJECT,
            rejecterId,
        )
        requirePerson(organisationId, rejecterId, RegulatoryBindingAct.REJECT)
        val pending = store.lockPending(organisationId) ?: return
        val reasonLength = reason.codePointCount(0, reason.length)
        if (reason.isBlank() || reasonLength > MAX_REASON) {
            throw RegulatoryBindingErrors.reasonInvalid
        }
        if (rejecterId == pending.requestedBy) {
            refuse(
                RegulatoryBindingAct.REJECT,
                rejecterId,
                organisationId,
                RegulatoryBindingErrors.checkerIsRequester,
                pending.id,
            )
        }
        if (!store.reject(pending, rejecterId, reason, now())) {
            throw RegulatoryBindingErrors.bindingStale
        }
        val after = reread(organisationId, pending.id)
        audit.rejected(rejecterId, after, codeOf(pending), BindingOrigin.TENANT_DRAFT, reasonLength)
        changes.transitioned(rejecterId, pending, after, rejecterId)
    }

    /** The market of the pack bound on [date], read through [RegulatoryBindingRules]. Unlocked. */
    @Transactional(readOnly = true)
    override fun marketOf(
        organisationId: UUID,
        date: LocalDate,
    ): String? = rules.marketInForceOn(organisationId, date)

    /**
     * The pack the tenant shows: the pack in force on [date] when a binding is, else, for a tenant
     * still in [TenantStatus.PENDING_PACK_STATUSES] (`DRAFT`, `PENDING_APPROVAL` or
     * `PROVISIONING`), its pending pack, else null. The status decides the fallback, never whether
     * [date] is null: a draft may carry a stated business date (#271). A pending change of a bound
     * tenant never shows ahead of the pack in force (#512), and an `ACTIVE` or `SUSPENDED` tenant
     * with a pending initial binding shows null until that binding is approved. Unlocked, so it
     * runs read-only.
     */
    @Transactional(readOnly = true)
    override fun packCodeOf(
        organisationId: UUID,
        date: LocalDate?,
    ): String? {
        val inForce = date?.let { rules.packCodeInForceOn(organisationId, it) }
        return inForce ?: pendingPackCodeOf(organisationId)
    }

    /**
     * The code of the pending binding's pack, shown only while the tenant is in
     * [TenantStatus.PENDING_PACK_STATUSES]; null for any other status (#512).
     */
    private fun pendingPackCodeOf(organisationId: UUID): String? {
        val pending = store.findPending(organisationId) ?: return null
        val status = facts.find(organisationId)?.status
        val shown = status != null && status in TenantStatus.PENDING_PACK_STATUSES
        return if (shown) rules.packCodeOf(pending.packId) else null
    }

    /**
     * Inserts a pending binding of [packId] requested by [actorId] and records it. A draft's
     * request names no effective date; the approval sets it.
     */
    private fun request(
        organisationId: UUID,
        packId: UUID,
        packCode: String,
        actorId: UUID,
    ) {
        val binding = store.insertPending(organisationId, packId, actorId, null, now())
        audit.requested(actorId, binding, packCode, BindingOrigin.TENANT_DRAFT)
        changes.added(actorId, binding)
    }

    /** Withdraws the pending [pending] on the draft path, without a checker, and records it. */
    private fun withdraw(
        pending: OrganisationRegulatoryBinding,
        actorId: UUID,
    ) {
        if (!store.withdraw(pending, actorId, now())) throw RegulatoryBindingErrors.bindingStale
        val after = reread(pending.organisationId, pending.id)
        audit.withdrawn(actorId, after, codeOf(pending))
        changes.transitioned(actorId, pending, after, null)
    }

    /**
     * Locks the organisation `FOR SHARE`, the first step of every act, and refuses the platform
     * organisation and an unknown id. Neither writes an audit row: an audit row needs an existing
     * tenant, and the platform organisation is never bound.
     */
    private fun lockTenant(organisationId: UUID): BindingTenant {
        if (organisationId == PlatformOrganisation.ID) {
            throw RegulatoryBindingErrors.platformOrganisation
        }
        return facts.lockShared(organisationId) ?: throw RegulatoryBindingErrors.tenantNotFound
    }

    /**
     * Refuses a tenant whose status is not in [allowed], recorded `DENIED` for [act] by [actorId]
     * (code only), so an act refused on status leaves the same trace as one refused on identity.
     */
    private fun requireTenantStatus(
        tenant: BindingTenant,
        allowed: Set<String>,
        act: RegulatoryBindingAct,
        actorId: UUID,
    ) {
        if (tenant.status !in allowed) {
            refuse(act, actorId, tenant.organisationId, RegulatoryBindingErrors.tenantNotOperating)
        }
    }

    /**
     * Locks the tenant and refuses it unless its draft is still in preparation: a binding is
     * submitted only while the tenant is `DRAFT` or `PENDING_APPROVAL` (plan assumption 5). A
     * submission has no act of its own, so this refusal writes no row.
     */
    private fun requireSubmittableTenant(organisationId: UUID) {
        val tenant = lockTenant(organisationId)
        if (tenant.status !in TenantStatus.DRAFT_STATUSES) {
            throw RegulatoryBindingErrors.tenantNotOperating
        }
    }

    /**
     * Refuses a system actor (a person makes and checks a binding, decision L), recorded `DENIED`
     * for a tenant that exists.
     */
    private fun requirePerson(
        organisationId: UUID,
        actorId: UUID,
        act: RegulatoryBindingAct,
    ) {
        if (SystemActor.isSystemActor(actorId)) {
            refuse(act, actorId, organisationId, RegulatoryBindingErrors.systemActor)
        }
    }

    /**
     * Records [failure] as a `DENIED` row of [act] through the independent audit write, then throws
     * it. [bindingId] names the binding the refusal is about, when there is one.
     */
    private fun refuse(
        act: RegulatoryBindingAct,
        actorId: UUID,
        organisationId: UUID,
        failure: ApplicationException,
        bindingId: UUID? = null,
    ): Nothing {
        audit.refused(act, actorId, organisationId, failure.code, bindingId)
        throw failure
    }

    /** The binding [id] as it stands after a write of this transaction. */
    private fun reread(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding =
        store.findById(organisationId, id) ?: throw RegulatoryBindingErrors.bindingNotFound

    /** The code of [binding]'s pack, which every binding names. */
    private fun codeOf(binding: OrganisationRegulatoryBinding): String =
        rules.packCodeOf(binding.packId) ?: throw RegulatoryBindingErrors.bindingPackNotFound

    private fun now(): Instant = Instant.now(clock)

    /** The tenant statuses each binding act accepts, as the organisation table stores them. */
    private object TenantStatus {
        const val DRAFT = "DRAFT"
        const val PENDING_APPROVAL = "PENDING_APPROVAL"
        const val PROVISIONING = "PROVISIONING"
        const val REJECTED = "REJECTED"

        /** A draft binding is made or changed while the tenant is still in preparation. */
        val DRAFT_STATUSES = setOf(DRAFT, PENDING_APPROVAL)

        /** The tenant's approval activates its binding while the tenant is being approved. */
        val APPROVAL_STATUSES = setOf(PENDING_APPROVAL, PROVISIONING)

        /**
         * The statuses whose pending pack the tenant shows (the draft's own statuses and
         * provisioning, which the draft service still owns). Reuses the two sets above.
         */
        val PENDING_PACK_STATUSES = DRAFT_STATUSES + APPROVAL_STATUSES

        /** The tenant's rejection rejects its pending binding while the tenant is awaiting one. */
        val REJECTION_STATUSES = setOf(PENDING_APPROVAL, REJECTED)
    }

    private companion object {
        /** The longest rejection reason, in code points (ADR 0060 decision N, #509's bound). */
        const val MAX_REASON = 500
    }
}

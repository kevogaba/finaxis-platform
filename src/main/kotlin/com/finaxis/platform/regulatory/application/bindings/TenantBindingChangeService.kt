package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The person and the tenant of a binding act (#512): what every change command names. */
interface BindingActCommand {
    /** The person acting: a platform user, never the system actor (decision L). */
    val actorId: UUID

    /** The tenant whose binding the act concerns. */
    val organisationId: UUID
}

/**
 * A request to bind a bound or operating tenant to the pack [packCode] (#512, ADR 0060 W2 and Q5).
 * [effectiveFrom] is null for an initial binding of a tenant with none, and required for a change.
 */
data class RequestBindingChangeCommand(
    override val actorId: UUID,
    override val organisationId: UUID,
    val packCode: String,
    val effectiveFrom: LocalDate? = null,
) : BindingActCommand

/**
 * A decision on the pending binding [bindingId] of [organisationId] (#512). [reason] is required
 * for a rejection and ignored by an approval.
 */
data class BindingDecisionCommand(
    override val actorId: UUID,
    override val organisationId: UUID,
    val bindingId: UUID,
    val reason: String? = null,
) : BindingActCommand

/**
 * The pack-change service of a bound or operating tenant (#512, ADR 0060 W2 and Q5; decisions F,
 * K, L and N of the plan): a request, its approval and its rejection. There is no route yet
 * (#513) and no withdrawal here: a pending change is rejected, never withdrawn (decision K).
 *
 * A request is made by a person holding `regulatory_binding.request` and decided by a second
 * person holding `regulatory_binding.approve`. A tenant that is already bound takes a change
 * dated strictly after the tenant's current business date and after the start of the binding it
 * ends; an approval ends that predecessor the day before the successor starts, predecessor first,
 * so exactly one binding is in force on every date. A tenant with no binding takes an initial
 * binding that starts on its current business date at approval.
 *
 * Every write joins the caller's transaction, and each entry point is `@Transactional`. The lock
 * order is the plan's: the organisation `FOR SHARE` first, then the bindings (pending, then the
 * open `ACTIVE` one), then the pack `FOR SHARE`, then `business_date` `FOR SHARE` last. A decision
 * takes its pending row before the open one, the same order as a request, so the two cannot
 * deadlock.
 *
 * A refusal of an identity rule (a system actor, a requester who is also the checker) is recorded
 * `DENIED` through [RegulatoryBindingAudit] before it is thrown. A tenant whose status does not
 * allow the act is refused the same way. The platform organisation and an unknown tenant are
 * refused without a row, because an audit row needs an existing tenant. Other refusals (dates,
 * packs, a pending binding) are thrown without a row.
 *
 * The permission port is a direct dependency, so the web adapter may call this service (#513,
 * decision E; `ReadGateRules`), which puts the constructor over the detekt limit of six.
 */
@Service
@Suppress("LongParameterList")
class TenantBindingChangeService(
    private val permissions: RegulatoryPermissionGuard,
    private val controls: RegulatoryBindingControls,
    private val store: OrganisationRegulatoryBindingStore,
    private val facts: BindingTenantFacts,
    private val rules: RegulatoryBindingRules,
    private val audit: RegulatoryBindingAudit,
    private val changes: RegulatoryBindingChangeRows,
) {
    /**
     * Requests a pack change, or an initial binding, for the tenant of [command] (decision L:
     * `regulatory_binding.request`). Returns the pending binding as written.
     */
    @Transactional
    fun request(command: RequestBindingChangeCommand): OrganisationRegulatoryBinding {
        permissions.requirePlatformPermission(
            command.actorId,
            RegulatoryPermissions.BINDING_REQUEST,
        )
        val tenant = lockOperating(command.organisationId, RegulatoryBindingAct.REQUEST, command)
        if (store.lockPending(tenant.organisationId) != null) {
            throw RegulatoryBindingErrors.pendingExists
        }
        val open = store.lockOpenActive(tenant.organisationId)
        val pack = rules.requirePackByCode(tenant.countryCode, command.packCode)
        if (open == null) {
            if (command.effectiveFrom != null) throw RegulatoryBindingErrors.effectiveFromNotAllowed
        } else {
            requireChangeOf(open, pack.id, command.effectiveFrom, tenant.organisationId)
        }
        val binding =
            store.insertPending(
                tenant.organisationId,
                pack.id,
                command.actorId,
                command.effectiveFrom,
                controls.now(),
            )
        audit.requested(command.actorId, binding, pack.packCode, BindingOrigin.CHANGE_REQUEST)
        changes.added(command.actorId, binding)
        return binding
    }

    /**
     * Approves the pending binding of [command] (decision L: `regulatory_binding.approve`, by a
     * person other than its requester). Returns the binding as it stands in force.
     */
    @Transactional
    fun approve(command: BindingDecisionCommand): OrganisationRegulatoryBinding {
        permissions.requirePlatformPermission(
            command.actorId,
            RegulatoryPermissions.BINDING_APPROVE,
        )
        val tenant = lockOperating(command.organisationId, RegulatoryBindingAct.APPROVE, command)
        val pending = lockPendingOf(command)
        requireNotRequester(pending, command, RegulatoryBindingAct.APPROVE)
        val open = store.lockOpenActive(tenant.organisationId)
        val pack = rules.requirePackById(tenant.countryCode, pending.packId)
        val today = currentDate(tenant.organisationId)
        val start: LocalDate
        if (open == null) {
            start = initialStart(pending, today)
        } else {
            start = requireChangeStart(open, pending, today)
            if (!store.end(open, start.minusDays(1), command.actorId, controls.now())) {
                throw RegulatoryBindingErrors.bindingStale
            }
        }
        if (!store.activate(pending, start, command.actorId, controls.now())) {
            throw RegulatoryBindingErrors.bindingStale
        }
        val after = reread(tenant.organisationId, pending.id)
        audit.approved(
            command.actorId,
            after,
            pack.packCode,
            BindingOrigin.CHANGE_REQUEST,
            open?.id,
        )
        if (open != null) {
            val predecessor = reread(open.organisationId, open.id)
            changes.transitioned(command.actorId, open, predecessor, command.actorId)
        }
        changes.transitioned(command.actorId, pending, after, command.actorId)
        return after
    }

    /**
     * Rejects the pending binding of [command] with its reason (decision K; a change is rejected,
     * never withdrawn). The reason is 1 to 500 code points and not blank; the audit row holds only
     * its length.
     */
    @Transactional
    fun reject(command: BindingDecisionCommand): OrganisationRegulatoryBinding {
        permissions.requirePlatformPermission(
            command.actorId,
            RegulatoryPermissions.BINDING_APPROVE,
        )
        val tenant = lockOperating(command.organisationId, RegulatoryBindingAct.REJECT, command)
        val pending = lockPendingOf(command)
        requireNotRequester(pending, command, RegulatoryBindingAct.REJECT)
        val reason = command.reason
        if (reason == null || reason.isBlank() || codePoints(reason) > MAX_REASON) {
            throw RegulatoryBindingErrors.reasonInvalid
        }
        if (!store.reject(pending, command.actorId, reason, controls.now())) {
            throw RegulatoryBindingErrors.bindingStale
        }
        val after = reread(tenant.organisationId, pending.id)
        audit.rejected(
            command.actorId,
            after,
            codeOf(pending),
            BindingOrigin.CHANGE_REQUEST,
            codePoints(reason),
        )
        changes.transitioned(command.actorId, pending, after, command.actorId)
        return after
    }

    /**
     * Locks the tenant `FOR SHARE` and refuses the platform organisation, an unknown tenant, a
     * system actor and a status other than `ACTIVE` or `SUSPENDED`. The first two are refused
     * without a row; the last two are recorded `DENIED` for [act].
     */
    private fun lockOperating(
        organisationId: UUID,
        act: RegulatoryBindingAct,
        command: BindingActCommand,
    ): BindingTenant {
        if (organisationId == PlatformOrganisation.ID) {
            throw RegulatoryBindingErrors.platformOrganisation
        }
        val tenant =
            facts.lockShared(organisationId) ?: throw RegulatoryBindingErrors.tenantNotFound
        if (SystemActor.isSystemActor(command.actorId)) {
            controls.refuse(
                act,
                command.actorId,
                organisationId,
                RegulatoryBindingErrors.systemActor,
            )
        }
        if (tenant.status !in OPERATING_STATUSES) {
            controls.refuse(
                act,
                command.actorId,
                organisationId,
                RegulatoryBindingErrors.tenantNotOperating,
            )
        }
        return tenant
    }

    /** Locks the pending binding named by [command] `FOR UPDATE`, which must still be pending. */
    private fun lockPendingOf(command: BindingDecisionCommand): OrganisationRegulatoryBinding {
        val binding =
            store.lockById(command.organisationId, command.bindingId)
                ?: throw RegulatoryBindingErrors.bindingNotFound
        if (binding.status != RegulatoryBindingStatus.PENDING_APPROVAL) {
            throw RegulatoryBindingErrors.bindingTransitionNotAllowed
        }
        return binding
    }

    /** Refuses the requester as the decider of [pending], recorded `DENIED` for [act]. */
    private fun requireNotRequester(
        pending: OrganisationRegulatoryBinding,
        command: BindingDecisionCommand,
        act: RegulatoryBindingAct,
    ) {
        if (command.actorId == pending.requestedBy) {
            controls.refuse(
                act,
                command.actorId,
                command.organisationId,
                RegulatoryBindingErrors.checkerIsRequester,
                pending.id,
            )
        }
    }

    /**
     * Refuses a change request whose pack is the one bound already, whose date is not after the
     * tenant's current business date, or not after the start of the binding it ends.
     */
    private fun requireChangeOf(
        open: OrganisationRegulatoryBinding,
        packId: UUID,
        effectiveFrom: LocalDate?,
        organisationId: UUID,
    ) {
        if (packId == open.packId) throw RegulatoryBindingErrors.packUnchanged
        val from = effectiveFrom ?: throw RegulatoryBindingErrors.effectiveFromRequired
        requireStartWindow(open, from, currentDate(organisationId))
    }

    /**
     * The start of an approved change of [pending] over [open], re-checked against [today]: the
     * date must still be after the business date and after the predecessor's start.
     */
    private fun requireChangeStart(
        open: OrganisationRegulatoryBinding,
        pending: OrganisationRegulatoryBinding,
        today: LocalDate,
    ): LocalDate {
        val from = pending.effectiveFrom ?: throw RegulatoryBindingErrors.effectiveFromRequired
        requireStartWindow(open, from, today)
        return from
    }

    /**
     * The start of an initial binding [pending] of a tenant with none: the business date [today].
     * A request refuses a dated initial binding, so a stored start here is a broken invariant, and
     * it is refused rather than overwritten.
     */
    private fun initialStart(
        pending: OrganisationRegulatoryBinding,
        today: LocalDate,
    ): LocalDate {
        if (pending.effectiveFrom != null) throw RegulatoryBindingErrors.effectiveFromNotAllowed
        return today
    }

    /**
     * Refuses a start [from] that is not after [today] (the business date), or not after the start
     * of [open], the binding it would end.
     */
    private fun requireStartWindow(
        open: OrganisationRegulatoryBinding,
        from: LocalDate,
        today: LocalDate,
    ) {
        if (!from.isAfter(today)) throw RegulatoryBindingErrors.effectiveFromNotFuture
        if (!from.isAfter(startOf(open))) throw RegulatoryBindingErrors.startsBeforePredecessor
    }

    /** The start of [binding], which an `ACTIVE` binding always has. */
    private fun startOf(binding: OrganisationRegulatoryBinding): LocalDate =
        checkNotNull(binding.effectiveFrom) { "an ACTIVE regulatory binding has a start" }

    /**
     * The tenant's current business date, locked `FOR SHARE` last (the plan's lock order). A
     * tenant with no business date is not operating.
     */
    private fun currentDate(organisationId: UUID): LocalDate =
        facts.lockBusinessDate(organisationId)
            ?: throw RegulatoryBindingErrors.tenantNotOperating

    /** The binding [id] as it stands after a write of this transaction. */
    private fun reread(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding =
        store.findById(organisationId, id) ?: throw RegulatoryBindingErrors.bindingNotFound

    /** The code of [binding]'s pack, which every binding names. */
    private fun codeOf(binding: OrganisationRegulatoryBinding): String =
        rules.packCodeOf(binding.packId) ?: throw RegulatoryBindingErrors.bindingPackNotFound

    private fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    private companion object {
        /** The tenant statuses a pack change or a decision on it is made in. */
        val OPERATING_STATUSES = setOf("ACTIVE", "SUSPENDED")

        /** The longest rejection reason, in code points (ADR 0060 decision N). */
        const val MAX_REASON = 500
    }
}

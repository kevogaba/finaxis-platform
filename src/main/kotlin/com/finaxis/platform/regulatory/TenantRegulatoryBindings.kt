package com.finaxis.platform.regulatory

import java.time.LocalDate
import java.util.UUID

/**
 * The regulatory binding of a tenant's draft, as the tenant lifecycle sees it (#512, ADR 0060 W2).
 * It is the only port of the `regulatory` module that `lifecycle` calls for bindings, and it lives
 * in the module's base package, beside [RegulatoryPermissionGuard].
 *
 * Lifecycle calls it inside the tenant's own transaction, after lifecycle's permission and state
 * checks, so a binding commits or rolls back with the tenant: create and amend call
 * [proposeForDraft], submit calls [requireForSubmission], approval calls [activateForApproval]
 * and rejection calls [rejectWithDraft]. The tenant approval is the checker of the binding too
 * (W2): a binding inherits the tenant checker's rules, and an implementation refuses a checker who
 * requested the binding.
 *
 * Every write joins the caller's transaction. Refusals are named `ApplicationException`s, and the
 * refusal of an identity rule is also recorded in the audit log.
 */
interface TenantRegulatoryBindings {
    /**
     * Refuses `regulatory.market_not_deployed` when [countryCode] is not a market this deployment
     * serves (ADR 0060 D8). Reads no row, so it needs no transaction.
     */
    fun requireDeployedMarket(countryCode: String)

    /**
     * Applies the draft's pack at create or amend. A null [packCode] keeps the pending binding, if
     * any, and re-checks its pack against [countryCode]. A new code inserts a pending binding
     * requested by [actorId] when none is pending, leaves the pending one alone when it names the
     * same pack, and otherwise replaces it when [actorId] requested it (ADR 0060 open item A). A
     * different requester is refused `regulatory.binding_pack_change_not_requester`.
     *
     * Call it before any write that changes a unique column of the organisation row: the
     * independent audit write of a refusal would otherwise wait on the caller's lock. At create the
     * organisation row is not yet committed, so a refusal's `DENIED` row cannot be written there;
     * the lifecycle's create refuses the system actor before it calls this, so none fires there.
     */
    fun proposeForDraft(
        organisationId: UUID,
        countryCode: String,
        packCode: String?,
        actorId: UUID,
    )

    /**
     * Refuses `regulatory.binding_required` unless the tenant has a pending binding, and re-checks
     * that binding's pack against [countryCode] (the market and pack checks of decision I).
     */
    fun requireForSubmission(
        organisationId: UUID,
        countryCode: String,
    )

    /**
     * Activates the pending binding from [openingBusinessDate], approved by [approverId]. The
     * approver must not be the person who requested the binding. Refuses
     * `regulatory.binding_required` when no binding is pending.
     */
    fun activateForApproval(
        organisationId: UUID,
        countryCode: String,
        openingBusinessDate: LocalDate,
        approverId: UUID,
    )

    /**
     * Rejects the pending binding with the tenant, decided by [rejecterId] with [reason]. A tenant
     * with no pending binding is left alone, and [reason] is then not read.
     *
     * Return-for-changes leaves the pending binding pending; never call this there.
     */
    fun rejectWithDraft(
        organisationId: UUID,
        rejecterId: UUID,
        reason: String,
    )

    /**
     * The market of the pack bound to [organisationId] on [date] (an `ACTIVE` or `ENDED` binding in
     * its window), or null when none is. The calendar reads it as a holiday key (ADR 0060 D6, Q16):
     * the policy snapshot carries no market, so this is the one place a consumer learns it. A read
     * that takes no lock.
     */
    fun marketOf(
        organisationId: UUID,
        date: LocalDate,
    ): String?

    /**
     * The code of the pack the tenant shows: the pack in force on [date] when one is, else, only
     * while the tenant is still in `DRAFT`, `PENDING_APPROVAL` or `PROVISIONING`, its pending
     * binding's pack, else null. A tenant in any other status (`ACTIVE`, `SUSPENDED`, `REJECTED`)
     * shows null until a binding is in force, so an unapproved pack never shows for a tenant past
     * its draft. [date] is null when the tenant has no business date yet, and a draft may still
     * carry one. A read that takes no lock, for the tenant detail.
     */
    fun packCodeOf(
        organisationId: UUID,
        date: LocalDate?,
    ): String?
}

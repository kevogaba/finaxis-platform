package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.audit.toAuditFailureReason
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.web.api.InvalidPageRequestException
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.BranchLifecycleTransition
import com.finaxis.platform.lifecycle.domain.BusinessDateCalendar
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleTransition
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleTransition
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import com.finaxis.platform.lifecycle.domain.TimeZoneRule
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Organisation-first provisioning and metadata-only deprovisioning use cases. The shared FSM
 * service remains responsible for every lifecycle mutation, transition log, and outbox event.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class OrganisationProvisioningService(
    private val lifecycleService: FoundationLifecycleService,
    private val lifecycleStore: OrganisationLifecycleProvisioningStore,
    private val bootstrapStore: OrganisationBootstrapStore,
    private val accessStore: OrganisationAccessStore,
    private val queryStore: OrganisationQueryStore,
    private val auditService: AuditService,
    private val adminBootstrapStore: InitialAdministratorBootstrapStore,
    private val bootstrapService: InitialAdministratorBootstrapService,
    private val permissionGuard: PermissionGuard,
    private val clock: Clock,
    private val tenantDataKeys: TenantDataKeyProvisioning,
    private val bindings: TenantRegulatoryBindings,
) {
    private val checkerRule = TenantCheckerRule(lifecycleStore, auditService)
    private val initialAdministratorRule =
        InitialAdministratorRule(adminBootstrapStore, auditService)

    /** Creates a non-operational organisation draft with its initial local configuration. */
    @Transactional
    fun createDraft(command: CreateOrganisationDraftCommand): OrganisationDraftResult {
        permissionGuard.requirePlatformPermission(command.requestedBy, "tenant.create")
        validateCreate(command)
        bindings.requireDeployedMarket(command.countryCode)
        validateAdmin(command.admin)
        errorUnless(command.requestedBy != SYSTEM_ACTOR, SafeError.INVALID_OPERATION)
        // Initial settings answer to the catalogue, as the `/settings` endpoint does, so each one
        // is validated and typed by it before the first write: an unknown key, or a value its type
        // rule refuses, rejects the whole draft. `base_currency` is the exception to storage: it
        // is checked against the draft's own currency in `validateCreate` and then not stored,
        // because the organisation's `base_currency_code` is the one copy the ledger reads.
        val settings =
            command.initialSettings
                .map { (key, rawValue) -> StoredSetting.fromCatalog(key, rawValue) }
                .filterNot { it.key == TenantSettingCatalog.BASE_CURRENCY_KEY }
        queryStore.requireTenantCodeFree(command.tenantCode, except = null)
        val organisationId = translatingDuplicateTenantCode { lifecycleStore.createDraft(command) }
        // The draft's pack binding is pending until the tenant's checker approves it (ADR 0060 W2).
        bindings.proposeForDraft(
            organisationId,
            command.countryCode,
            command.packCode,
            command.requestedBy,
        )
        // The organisation row is uncommitted here, so a REQUIRES_NEW audit insert would wait on
        // its foreign key and hang: no refusal on this path may write an independent audit row.
        adminBootstrapStore.createDraft(organisationId, command.admin, command.requestedBy)
        lifecycleStore.saveSettings(organisationId, settings, command.requestedBy)
        // A date is stored only when the caller names one. Otherwise it is derived at approval,
        // from the timezone the tenant then has, so a timezone amended on the draft is honoured.
        command.businessDate?.let {
            bootstrapStore.ensureBusinessDate(organisationId, it, overwrite = true)
        }
        audit(
            organisationId = organisationId,
            action = "organisation.create_draft",
            actorId = command.requestedBy,
            metadata = mapOf("tenantCode" to command.tenantCode),
        )
        return OrganisationDraftResult(organisationId, OrganisationLifecycleState.DRAFT)
    }

    /** Amends an existing organisation draft before it is submitted. */
    @Transactional
    fun amendDraft(command: AmendOrganisationDraftCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.update_draft")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "organisation.amend_draft",
            command.actorId,
        )
        // Lock before reading the state: an amendment writes the draft's own columns and, when
        // `admin` is sent, the administrator block, so it must not be judged a draft by a read that
        // a concurrent submission has since made untrue.
        lifecycleStore.lockOrganisation(command.organisationId)
        val state =
            lifecycleStore
                .lifecycleState(command.organisationId)
                .orResourceNotFound()
        errorUnless(state == OrganisationLifecycleState.DRAFT, SafeError.CONFLICT)
        validateAmend(command)
        command.admin?.let(::validateAdmin)
        errorUnless(command.actorId != SYSTEM_ACTOR, SafeError.INVALID_OPERATION)
        bindings.requireDeployedMarket(command.countryCode)

        queryStore.requireTenantCodeFree(command.tenantCode, except = command.organisationId)
        // Before the amend: an amend that changes the unique tenant code takes a key-update lock,
        // and the binding's independent audit write of a refusal would wait on it (ADR 0060 W2).
        bindings.proposeForDraft(
            command.organisationId,
            command.countryCode,
            command.packCode,
            command.actorId,
        )
        translatingDuplicateTenantCode { lifecycleStore.amendDraft(command) }
        command.admin?.let { adminBootstrapStore.amendDraft(command.organisationId, it) }
        command.businessDate?.let {
            bootstrapStore.ensureBusinessDate(command.organisationId, it, overwrite = true)
        }

        audit(
            organisationId = command.organisationId,
            action = "organisation.amend_draft",
            actorId = command.actorId,
            metadata = mapOf("tenantCode" to command.tenantCode),
        )
    }

    /** Validates metadata and moves a draft into the approval workflow. */
    @Transactional
    fun submitForApproval(command: SubmitOrganisationForApprovalCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.submit_for_approval")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "organisation.submit_for_approval",
            command.actorId,
        )
        // Lock first (see [approveProvisioning]): the metadata and administrator validated below
        // are the ones that get submitted, not ones an amendment is about to replace.
        lifecycleStore.lockOrganisation(command.organisationId)
        errorUnless(lifecycleStore.hasRequiredMetadata(command.organisationId), SafeError.CONFLICT)
        val record =
            adminBootstrapStore
                .find(command.organisationId)
                .orResourceNotFound()
        validateAdmin(
            InitialAdministratorDraft(
                email = record.adminEmail,
                username = record.adminUsername,
                displayName = record.adminDisplayName,
                phoneE164 = record.adminPhoneE164,
                sendApplicationInvite = record.sendApplicationInvite,
            ),
        )
        errorUnless(command.actorId != SYSTEM_ACTOR, SafeError.INVALID_OPERATION)
        // No tenant is submitted without a pending binding to a pack of a deployed market.
        bindings.requireForSubmission(
            command.organisationId,
            accessStore.countryCode(command.organisationId),
        )

        adminBootstrapStore.submit(command.organisationId, command.actorId)

        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.SUBMIT,
                TransitionCommand(reason = command.reason?.value),
            ),
        )
    }

    /**
     * Creates mandatory durable setup and activates an approved organisation atomically.
     *
     * The organisation row is locked **before** the bootstrap record is read, and the lock is held
     * through the transition in this transaction (ADR 0029). The maker-checker rule and the
     * initial-administrator refusal are judged against the submitter and the named administrator,
     * and since the return edge exists a request can commit return, amend and resubmit and so
     * replace both; an approval that read them first and locked second would approve the new
     * submission on the old submitter's say-so. Locked first, it waits for such a request and
     * reads what it left. The amender rule (see [TenantCheckerRule]) is judged after the
     * lock for the same reason.
     *
     * Version 1 of the tenant's data key is created in this transaction (ADR 0060 W6), so a key
     * that cannot be created, for want of a key-encryption key, rolls the approval back with it:
     * no tenant is approved without a key to encrypt its sensitive settings under.
     */
    @Transactional
    fun approveProvisioning(command: ApproveOrganisationProvisioningCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.approve")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            APPROVE_ACTION,
            command.actorId,
        )
        lifecycleStore.lockOrganisation(command.organisationId)
        val record =
            adminBootstrapStore
                .find(command.organisationId)
                .orResourceNotFound()
        checkerRule.require(
            command.organisationId,
            record,
            command.actorId,
            APPROVE_ACTION,
            refuseAmender = true,
        )
        errorUnless(command.actorId != SYSTEM_ACTOR, SafeError.INVALID_OPERATION)
        initialAdministratorRule.requireApproverIsNotAdministrator(command)

        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.START_PROVISIONING,
                TransitionCommand(reason = command.reason?.value),
            ),
        )
        lifecycleStore.saveSettings(command.organisationId, DEFAULT_SETTINGS, SYSTEM_ACTOR)
        // The date the draft named wins; otherwise the tenant opens on its timezone's today.
        val openingBusinessDate =
            bootstrapStore.ensureBusinessDate(
                command.organisationId,
                businessDate(bootstrapStore.timezone(command.organisationId)),
            )
        activateHeadOffice(
            lifecycleService,
            bootstrapStore,
            auditService,
            command.organisationId,
            command.reason?.value,
        )
        bootstrapStore.createDefaultReferenceSequences(command.organisationId)
        bootstrapStore.createDefaultRoles(command.organisationId)
        // The Boolean is intentionally ignored: false means version 1 already exists;
        // a failure throws and rolls the approval back.
        tenantDataKeys.createInitialKey(command.organisationId, command.actorId)
        activateBinding(bindings, accessStore, command, openingBusinessDate)

        adminBootstrapStore.approve(command.organisationId, command.actorId)

        accessStore.requireCompleteSetup(command.organisationId)
        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.ACTIVATE,
                TransitionCommand(reason = command.reason?.value),
            ),
        )
    }

    /**
     * Rejects a pending organisation request and preserves its draft data for auditability.
     * Checker only, as [approveProvisioning] is (#221): the actor may be neither the requester,
     * the submitter of the current submission, nor anyone who amended the draft (see
     * [TenantCheckerRule]). A tenant with no bootstrap record has no maker to compare, and
     * is refused or not found by the transition exactly as before.
     */
    @Transactional
    fun rejectProvisioning(command: RejectOrganisationProvisioningCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.reject")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            REJECT_ACTION,
            command.actorId,
        )
        errorUnless(command.actorId != SYSTEM_ACTOR, SafeError.INVALID_OPERATION)
        // Lock first (see [approveProvisioning]); it also gives this path the same lock order as
        // the others, organisation then bootstrap record, where it used to take them the other
        // way round.
        lifecycleStore.lockOrganisation(command.organisationId)
        checkerRule.require(
            command.organisationId,
            adminBootstrapStore.find(command.organisationId),
            command.actorId,
            REJECT_ACTION,
            refuseAmender = true,
        )
        adminBootstrapStore.reject(command.organisationId)

        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.REJECT,
                TransitionCommand(reason = command.reason.value),
            ),
        )
        bindings.rejectWithDraft(command.organisationId, command.actorId, command.reason.value)
    }

    /**
     * Returns a pending organisation to draft with a reason (ADR 0029, 3c). Checker only: the
     * actor needs `tenant.reject` and, as for [approveProvisioning], may be neither the requester
     * nor the submitter, so a maker cannot pull their own submission back through this route.
     *
     * Permission first, so an unauthorised caller learns nothing; then the refusal of the
     * platform organisation (409, `requireNotPlatformOrganisation`); then the organisation lock,
     * before the record is read and held through the transition, for the reason given on
     * [approveProvisioning]; then the bootstrap record, whose absence (an unknown tenant) is a
     * 404; then the maker-checker rule (the maker only: an amender may return, as a branch
     * amender may, since returning approves nothing); then the FSM's own state
     * conflict. The transition runs before the record is reset, so a tenant that is not pending
     * is refused without touching the record. The record then becomes a draft again, exactly as
     * [rejectProvisioning] leaves it, and the amend and resubmit that follow re-establish what
     * depends on it.
     */
    @Transactional
    fun returnForChanges(command: ReturnOrganisationForChangesCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.reject")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            RETURN_ACTION,
            command.actorId,
        )
        lifecycleStore.lockOrganisation(command.organisationId)
        val record =
            adminBootstrapStore
                .find(command.organisationId)
                .orResourceNotFound()
        checkerRule.require(
            command.organisationId,
            record,
            command.actorId,
            RETURN_ACTION,
            refuseAmender = false,
        )
        errorUnless(!SystemActor.isSystemActor(command.actorId), SafeError.INVALID_OPERATION)

        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.RETURN_FOR_CHANGES,
                TransitionCommand(reason = command.reason.value),
            ),
        )
        adminBootstrapStore.reject(command.organisationId)
    }

    /** Retries a failed initial administrator bootstrap process. */
    @Transactional
    @Suppress("TooGenericExceptionCaught")
    fun retryBootstrap(command: RetryInitialAdministratorBootstrapCommand) {
        // The caller's permission first, then the platform refusal, then the first read: an
        // unauthorised caller learns neither whether the tenant exists nor that this one is
        // special.
        permissionGuard.requirePlatformPermission(command.caller.actorId, "tenant.bootstrap_retry")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "tenant.bootstrap_retry",
            command.caller.actorId,
        )
        val record =
            adminBootstrapStore
                .find(command.organisationId)
                .orResourceNotFound()
        errorUnless(record.status == InitialAdministratorBootstrapStatus.FAILED, SafeError.CONFLICT)
        try {
            bootstrapService.bootstrap(command.organisationId)
        } catch (ex: Exception) {
            // Recorded in a new transaction (recordIndependently) because this method's caller
            // rethrows ex, which rolls back this @Transactional retryBootstrap call - without that
            // isolation this HIGH-risk audit row would be rolled back along with it.
            auditService.recordIndependently(
                AuditCommand(
                    actorType =
                        if (SystemActor.isSystemActor(command.caller.actorId)) SYSTEM else USER,
                    actorId = command.caller.actorId.toString(),
                    tenantId = command.organisationId.toString(),
                    action = "tenant.bootstrap_retry",
                    resourceType = ORGANISATION,
                    resourceId = command.organisationId.toString(),
                    outcome = AuditOutcome.FAILURE,
                    reason = ex.toAuditFailureReason(),
                    metadata =
                        mapOf(
                            "previousBootstrapStatus" to record.status.name,
                            "bootstrapFailureCode" to
                                InitialAdministratorBootstrapFailureCode.from(ex).name,
                        ),
                ),
            )
            throw ex
        }
        // Re-read after bootstrapping: `record` was loaded before the retry and the precondition
        // above guarantees it was FAILED, so reporting it here would describe the retry's input
        // rather than its outcome.
        val resultingStatus =
            adminBootstrapStore
                .find(command.organisationId)
                ?.status
                ?.name
                ?: "UNKNOWN"
        audit(
            organisationId = command.organisationId,
            action = "tenant.bootstrap_retry",
            actorId = command.caller.actorId,
            metadata =
                mapOf(
                    "previousBootstrapStatus" to record.status.name,
                    "bootstrapStatus" to resultingStatus,
                ),
        )
    }

    /** Suspends an active organisation without deleting data. */
    @Transactional
    fun suspend(command: SuspendOrganisationCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.suspend")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "organisation.suspend",
            command.actorId,
        )
        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.SUSPEND,
                TransitionCommand(reason = command.reason.value),
            ),
        )
    }

    /** Reactivates an organisation only when its local operating prerequisites still exist. */
    @Transactional
    fun reactivate(command: ReactivateOrganisationCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.reactivate")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "organisation.reactivate",
            command.actorId,
        )
        lifecycleStore.lifecycleState(command.organisationId).orResourceNotFound()
        accessStore.requireCompleteSetup(command.organisationId)
        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.REACTIVATE,
                TransitionCommand(reason = command.reason?.value),
            ),
        )
    }

    /** Performs controlled metadata-only deprovisioning and intentionally retains tenant data. */
    @Transactional
    fun deprovision(command: DeprovisionOrganisationCommand) {
        permissionGuard.requirePlatformPermission(command.actorId, "tenant.deprovision")
        auditService.requireNotPlatformOrganisation(
            command.organisationId,
            "organisation.deprovision",
            command.actorId,
        )
        startDeprovisioning(command)
        deprovisionBranches(command)
        revokeMemberships(command)
        revokeAssignments(command)
        completeDeprovisioning(command)
    }

    private fun startDeprovisioning(command: DeprovisionOrganisationCommand) {
        val transition =
            when (lifecycleStore.lifecycleState(command.organisationId).orResourceNotFound()) {
                OrganisationLifecycleState.ACTIVE -> {
                    OrganisationLifecycleTransition.START_DEPROVISIONING
                }

                OrganisationLifecycleState.SUSPENDED -> {
                    OrganisationLifecycleTransition.START_SUSPENDED_DEPROVISIONING
                }

                else -> {
                    throw ConflictException()
                }
            }
        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                transition,
                TransitionCommand(reason = command.reason.value),
            ),
        )
    }

    private fun deprovisionBranches(command: DeprovisionOrganisationCommand) {
        accessStore.branchesForDeprovisioning(command.organisationId).forEach { branch ->
            lifecycleService.transition(
                BranchTransitionCommand(
                    command.organisationId,
                    branch.branchId,
                    branchSuspensionTransition(branch.status),
                    TransitionCommand(reason = command.reason.value),
                ),
            )
        }
    }

    private fun revokeMemberships(command: DeprovisionOrganisationCommand) {
        accessStore.membershipsForDeprovisioning(command.organisationId).forEach { membership ->
            lifecycleService.transition(
                MembershipTransitionCommand(
                    command.organisationId,
                    membership.membershipId,
                    transition = membershipDeprovisioningTransition(membership.status),
                    command = TransitionCommand(reason = command.reason.value),
                ),
            )
        }
    }

    private fun revokeAssignments(command: DeprovisionOrganisationCommand) {
        accessStore.revokeActiveAssignments(command.organisationId).forEach { assignment ->
            audit(
                organisationId = command.organisationId,
                action = "organisation.deprovision_assignment_revoked",
                actorId = command.actorId,
                metadata =
                    mapOf(
                        "assignmentId" to assignment.assignmentId.toString(),
                        "assignmentType" to assignment.assignmentType,
                    ),
                extras =
                    OrganisationAuditExtras(
                        reason = command.reason.value,
                        // A branch assignment, or a branch-scoped role, is about its branch (#186).
                        branchId = assignment.branchId,
                        // The user whose assignment the deprovisioning ends, not the administrator
                        // (#186).
                        subjectUserId = assignment.userId,
                    ),
            )
        }
    }

    private fun completeDeprovisioning(command: DeprovisionOrganisationCommand) {
        lifecycleService.transition(
            OrganisationTransitionCommand(
                command.organisationId,
                OrganisationLifecycleTransition.COMPLETE_DEPROVISIONING,
                TransitionCommand(reason = command.reason.value),
            ),
        )
    }

    /** Finds an organisation by its stable external tenant code. */
    fun getByCode(tenantCode: String): OrganisationSummary? = queryStore.findByCode(tenantCode)

    /** Returns only the current lifecycle status for an organisation code. */
    fun statusByCode(tenantCode: String): OrganisationLifecycleState? =
        queryStore.findByCode(tenantCode)?.status

    /** Lists organisations using a bounded, pagination-aware application filter. */
    fun list(filter: OrganisationListFilter): OrganisationPage {
        errorUnless(filter.page >= 0, SafeError.INVALID_PAGE_REQUEST)
        errorUnless(filter.size in 1..MAXIMUM_PAGE_SIZE, SafeError.INVALID_PAGE_REQUEST)
        return queryStore.list(filter)
    }

    private fun businessDate(timezone: String): LocalDate =
        BusinessDateCalendar.localToday(clock, timezone)

    private fun audit(
        organisationId: UUID,
        action: String,
        actorId: UUID,
        metadata: Map<String, String>,
        extras: OrganisationAuditExtras = OrganisationAuditExtras(),
    ) {
        val (reason, branchId, subjectUserId) = extras
        auditService.record(
            AuditCommand(
                actorType = if (SystemActor.isSystemActor(actorId)) SYSTEM else USER,
                actorId = actorId.toString(),
                tenantId = organisationId.toString(),
                action = action,
                resourceType = ORGANISATION,
                resourceId = organisationId.toString(),
                branchId = branchId?.toString(),
                subjectUserId = subjectUserId?.toString(),
                outcome = AuditOutcome.SUCCESS,
                reason = reason,
                metadata = metadata,
            ),
        )
    }

    private companion object {
        // Not a tenant setting and deliberately not in TenantSettingCatalog: this is the internal
        // marker row OrganisationSetupRequirement.DEFAULT_SETTINGS looks for, written by the
        // platform rather than supplied by a caller, so it is constructed here already typed.
        val DEFAULT_SETTINGS =
            listOf(
                StoredSetting(
                    key = "settings.operational",
                    value = "true",
                    valueType = TenantSettingValueType.STRING.name,
                    sensitive = false,
                ),
            )

        const val APPROVE_ACTION = "organisation.approve"
        const val REJECT_ACTION = "organisation.reject"
        const val RETURN_ACTION = "organisation.return_for_changes"
        const val USER = "USER"
        const val SYSTEM = "SYSTEM"
        const val ORGANISATION = ORGANISATION_AUDIT_ENTITY_TYPE
        const val MAXIMUM_PAGE_SIZE = 100
        val SYSTEM_ACTOR = UUID(0L, 0L)
    }
}

private val COUNTRY_CODE = Regex("[A-Z]{2}")
private val EMAIL_REGEX = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
private val PHONE_E164_REGEX = Regex("^\\+[1-9]\\d{1,14}$")

// The base currency is validated by asking the ledger, at both of the two places a draft can
// supply one. `organisation.base_currency_code` is the functional currency of every journal line
// the tenant will ever write, so accounting's question is the only useful one here. A local
// `[A-Z]{3}` regex answered a different question and let `ZZZ` through: the draft validated, the
// tenant activated, and posting was then impossible in both directions - a leg in a real currency
// mismatched `ZZZ`, and a `ZZZ` leg was refused as unknown. MoneyPolicy is the single currency
// authority, so provisioning and the ledger cannot disagree about what a currency is.
//
// The error contract is deliberately accounting's `accounting.currency_invalid`, not the generic
// `invalid_operation` the surrounding errorUnless raises: a caller that sends `ZZZ` to
// provisioning and to a posting should be told the same thing by both, and the generic code names
// nothing. The HTTP status is unchanged - both are InvalidOperationException, mapped to 422.
private fun validateCreate(command: CreateOrganisationDraftCommand) {
    errorUnless(command.tenantCode.isNotBlank(), SafeError.INVALID_OPERATION)
    errorUnless(command.displayName.isNotBlank(), SafeError.INVALID_OPERATION)
    errorUnless(COUNTRY_CODE.matches(command.countryCode), SafeError.INVALID_OPERATION)
    val draftCurrency = MoneyPolicy.requireSettlementCurrency(command.baseCurrencyCode).currencyCode
    TimeZoneRule.require(command.timezone)
    // The draft's own base_currency_code is the column the ledger reads, and a setting naming
    // another currency could only disagree with it. The supplied value is canonicalised first, so
    // an unpostable code still answers with accounting's own currency error, as before.
    command.initialSettings[TenantSettingCatalog.BASE_CURRENCY_KEY]?.let { supplied ->
        val canonical =
            TenantSettingCatalog.canonicalize(TenantSettingCatalog.BASE_CURRENCY_KEY, supplied)
        if (canonical != draftCurrency) {
            throw InvalidOperationException(
                safeDetail =
                    "initial_settings.base_currency must equal base_currency: " +
                        "the base currency is set once, on the draft.",
            )
        }
    }
}

/**
 * Validates an amend, and refuses input it would discard (#164): `initial_settings` is a
 * creation input an amend does not apply, so a non-empty settings map is refused with 422 before
 * any write. An empty map is harmless and accepted. A `business_date` is applied (#271).
 */
private fun validateAmend(command: AmendOrganisationDraftCommand) {
    errorUnless(command.tenantCode.isNotBlank(), SafeError.INVALID_OPERATION)
    errorUnless(command.displayName.isNotBlank(), SafeError.INVALID_OPERATION)
    errorUnless(COUNTRY_CODE.matches(command.countryCode), SafeError.INVALID_OPERATION)
    MoneyPolicy.requireSettlementCurrency(command.baseCurrencyCode)
    TimeZoneRule.require(command.timezone)
    if (command.initialSettings.isNotEmpty()) {
        throw InvalidOperationException(
            safeDetail = "initial_settings cannot be changed by an amend.",
        )
    }
}

/**
 * Activates the tenant's pending binding from [openingBusinessDate] (ADR 0060 W2). No tenant is
 * approved without a binding: this runs in the approval's transaction, so a refusal rolls the
 * whole approval back.
 */
private fun activateBinding(
    bindings: TenantRegulatoryBindings,
    accessStore: OrganisationAccessStore,
    command: ApproveOrganisationProvisioningCommand,
    openingBusinessDate: LocalDate,
) {
    bindings.activateForApproval(
        command.organisationId,
        accessStore.countryCode(command.organisationId),
        openingBusinessDate,
        command.actorId,
    )
}

private fun validateAdmin(admin: InitialAdministratorDraft) {
    errorUnless(
        admin.email.isNotBlank() && EMAIL_REGEX.matches(admin.email),
        SafeError.INVALID_OPERATION,
    )
    errorUnless(admin.username.isNotBlank(), SafeError.INVALID_OPERATION)
    errorUnless(admin.displayName.isNotBlank(), SafeError.INVALID_OPERATION)
    admin.phoneE164?.let { phone ->
        errorUnless(PHONE_E164_REGEX.matches(phone), SafeError.INVALID_OPERATION)
    }
}

private fun branchSuspensionTransition(status: BranchLifecycleState): BranchLifecycleTransition =
    when (status) {
        BranchLifecycleState.DRAFT -> {
            BranchLifecycleTransition.SUSPEND_DRAFT
        }

        BranchLifecycleState.PENDING_APPROVAL -> {
            BranchLifecycleTransition.SUSPEND_PENDING_APPROVAL
        }

        BranchLifecycleState.ACTIVE -> {
            BranchLifecycleTransition.SUSPEND
        }

        BranchLifecycleState.SUSPENDED -> {
            BranchLifecycleTransition.CONFIRM_SUSPENDED
        }

        BranchLifecycleState.CLOSED,
        BranchLifecycleState.ARCHIVED,
        -> {
            throw ConflictException()
        }
    }

private fun membershipDeprovisioningTransition(
    status: MembershipLifecycleState,
): MembershipLifecycleTransition =
    when (status) {
        MembershipLifecycleState.PENDING_APPROVAL -> {
            MembershipLifecycleTransition.REVOKE_PENDING
        }

        MembershipLifecycleState.ACTIVE -> {
            MembershipLifecycleTransition.REVOKE
        }

        MembershipLifecycleState.SUSPENDED -> {
            MembershipLifecycleTransition.REVOKE_SUSPENDED
        }

        MembershipLifecycleState.REVOKED -> {
            throw ConflictException()
        }
    }

private fun activateHeadOffice(
    lifecycleService: FoundationLifecycleService,
    bootstrapStore: OrganisationBootstrapStore,
    auditService: AuditService,
    organisationId: UUID,
    reason: String?,
) {
    val headOffice = bootstrapStore.ensureHeadOfficeDraft(organisationId)
    val branchId = headOffice.branchId
    if (headOffice.created) {
        auditService.record(
            AuditCommand(
                actorType = SYSTEM_ACTOR_TYPE,
                actorId = BOOTSTRAP_SYSTEM_ACTOR.toString(),
                tenantId = organisationId.toString(),
                action = "branch.create_draft",
                resourceType = BRANCH_RESOURCE,
                resourceId = branchId.toString(),
                branchId = branchId.toString(),
                outcome = AuditOutcome.SUCCESS,
                metadata =
                    mapOf(
                        BOOTSTRAP_METADATA_KEY to "true",
                        BOOTSTRAP_SOURCE_METADATA_KEY to ORGANISATION_PROVISIONING_SOURCE,
                    ),
            ),
        )
    }
    var state = bootstrapStore.headOfficeState(organisationId)
    if (state == BranchLifecycleState.DRAFT) {
        state =
            lifecycleService
                .transition(
                    BranchTransitionCommand(
                        organisationId,
                        branchId,
                        BranchLifecycleTransition.SUBMIT,
                        TransitionCommand(reason = reason),
                    ),
                ).toState
    }
    errorUnless(
        state in setOf(BranchLifecycleState.PENDING_APPROVAL, BranchLifecycleState.ACTIVE),
        SafeError.CONFLICT,
    )
    if (state == BranchLifecycleState.PENDING_APPROVAL) {
        lifecycleService.transition(
            BranchTransitionCommand(
                organisationId,
                branchId,
                BranchLifecycleTransition.ACTIVATE,
                TransitionCommand(reason = reason),
            ),
        )
    }
}

private val BOOTSTRAP_SYSTEM_ACTOR: UUID = UUID(0L, 0L)
private const val SYSTEM_ACTOR_TYPE = "SYSTEM"
private const val BRANCH_RESOURCE = "BRANCH"
private const val BOOTSTRAP_METADATA_KEY = "bootstrap"
private const val BOOTSTRAP_SOURCE_METADATA_KEY = "bootstrapSource"
private const val ORGANISATION_PROVISIONING_SOURCE = "organisation_provisioning"

private fun OrganisationAccessStore.requireCompleteSetup(organisationId: UUID) {
    val missing = missingRequiredSetup(organisationId)
    errorUnless(missing.isEmpty(), SafeError.CONFLICT)
}

private enum class SafeError(
    val exception: () -> RuntimeException,
) {
    INVALID_OPERATION({ InvalidOperationException() }),
    CONFLICT({ ConflictException() }),
    INVALID_PAGE_REQUEST({ InvalidPageRequestException() }),
}

private fun errorUnless(
    condition: Boolean,
    error: SafeError,
) {
    if (!condition) throw error.exception()
}

private fun <T : Any> T?.orResourceNotFound(): T = this ?: throw ResourceNotFoundException()

/** The optional parts of an organisation audit row. */
private data class OrganisationAuditExtras(
    val reason: String? = null,
    val branchId: UUID? = null,
    val subjectUserId: UUID? = null,
)

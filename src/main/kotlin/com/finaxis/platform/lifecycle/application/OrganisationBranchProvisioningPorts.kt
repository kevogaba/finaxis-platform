package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.domain.TenantSettingDefinition
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Organisation lifecycle and local-setup persistence port. */
interface OrganisationLifecycleProvisioningStore {
    /** Resolves the current lifecycle state by the internal organisation identifier. */
    fun lifecycleState(organisationId: UUID): OrganisationLifecycleState?

    /**
     * Takes the organisation row's `FOR NO KEY UPDATE` lock and holds it to the end of the
     * calling transaction, so everything the caller reads afterwards - the state, the bootstrap
     * record - is the committed truth and cannot be replaced before the caller's own write. It is
     * the lock the lifecycle transition's `UPDATE` takes anyway, taken early; it does not block
     * the foreign-key checks of rows inserted for the organisation. Does nothing for an unknown
     * organisation, whose absence the caller's next read reports.
     *
     * Requires an active transaction. Every provisioning decision locks the organisation
     * **first**, before it touches the bootstrap record, which is the only order that is the same
     * in all of them.
     */
    fun lockOrganisation(organisationId: UUID)

    /**
     * Takes the organisation row `FOR SHARE` to the end of the calling transaction (#379, ADR 0048
     * decision 2): what a reader of a maker-checker switch holds, so a change to the switch, which
     * takes [lockOrganisation], waits for the reader to commit and the reader never acts on a value
     * a committed change replaced. Shared, so readers do not queue behind each other. Requires an
     * active transaction; does nothing for an unknown organisation.
     */
    fun lockOrganisationShared(organisationId: UUID)

    /** Persists an organisation draft and returns its identifier. */
    fun createDraft(command: CreateOrganisationDraftCommand): UUID

    /** Amends the organisation draft details. */
    fun amendDraft(command: AmendOrganisationDraftCommand) {}

    /**
     * Stores already-canonicalized initial organisation settings.
     *
     * Each entry carries its own `valueType` and `sensitive` metadata rather than letting the
     * adapter guess: the caller has resolved them from `TenantSettingCatalog`, which is the same
     * source `OrganisationSettingsStore.upsertSetting` writes from, so a row created at
     * provisioning is indistinguishable from one written later through the settings endpoint.
     */
    fun saveSettings(
        organisationId: UUID,
        settings: List<StoredSetting>,
        actorId: UUID,
    )

    /** Returns whether submit-required organisation metadata is complete. */
    fun hasRequiredMetadata(organisationId: UUID): Boolean

    /**
     * Whether [actorId] has a successful `organisation.amend_draft` audit event on the
     * organisation, that is whether they ever amended its draft. A tenant is amendable only in
     * `DRAFT` and decided only in `PENDING_APPROVAL`, so "ever" is every amender of the version
     * being decided, as for a branch's `branch.update` (`BranchLifecycleStore.hasAmended`).
     */
    fun hasAmendedOrganisation(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean
}

/**
 * The audit action recorded for every successful tenant draft amendment, read by the tenant
 * checker rule to learn who ever amended a tenant. `OrganisationProvisioningService.amendDraft`
 * writes it as the literal `"organisation.amend_draft"`, deliberately: the high-risk audit
 * coverage ratchet finds a call site by that literal (or a `*AuditActions` constant), and the
 * amender integration tests fail if the two ever differ.
 */
const val ORGANISATION_AMEND_AUDIT_ACTION = "organisation.amend_draft"

/** The audit `entity_type` of every organisation event, shared by the audit writer and reader. */
const val ORGANISATION_AUDIT_ENTITY_TYPE = "ORGANISATION"

/** Persistence operations for the local setup created within organisation provisioning. */
interface OrganisationBootstrapStore {
    /**
     * Creates the organisation's current business date, and keeps an existing one unless
     * [overwrite] is set, which replaces it: the date a draft names for its opening. Returns the
     * date left stored: the existing one when it is kept, else [date] (#512: approval opens the
     * tenant on that date, so a date the draft named wins over the timezone's).
     */
    fun ensureBusinessDate(
        organisationId: UUID,
        date: LocalDate,
        overwrite: Boolean = false,
    ): LocalDate

    /** Returns the configured IANA timezone used to derive the default business date. */
    fun timezone(organisationId: UUID): String

    /** Returns the organisation's base currency code, or null when it does not exist. */
    fun baseCurrencyCode(organisationId: UUID): String?

    /**
     * The same code, read under a shared lock on the organisation row, for a caller that is about
     * to write something denominated in it.
     *
     * Accounting asks this - through `AccountingTenantLookup.functionalCurrencyForPosting` - once
     * its posting holds the tenant-currency lock, because [baseCurrencyCode] cannot answer the
     * question it is actually asking. A posting runs at `SERIALIZABLE`, so every plain read in it
     * comes from one snapshot: a base-currency change that commits after that snapshot is simply
     * invisible, and the journal is written in the superseded code. A read that locks the row
     * either answers from a row this transaction holds or fails outright, and failing is the
     * correct outcome - the caller's retry then reads at a fresh snapshot.
     *
     * Requires an active transaction; the lock is held to its end. Lifecycle's own provisioning
     * does not need it: the column is written only while the organisation is a draft, before
     * anything can be denominated in it.
     */
    fun lockBaseCurrencyCode(organisationId: UUID): String?

    /** Creates (or finds) the head-office branch in [BranchLifecycleState.DRAFT]. */
    fun ensureHeadOfficeDraft(organisationId: UUID): HeadOfficeDraftResult

    /** Creates the organisation's mandatory reference sequences. */
    fun createDefaultReferenceSequences(organisationId: UUID)

    /** Delegates default tenant-administration role setup to the IAM boundary. */
    fun createDefaultRoles(organisationId: UUID)

    /** Returns the current lifecycle state of the mandatory head-office branch. */
    fun headOfficeState(organisationId: UUID): BranchLifecycleState?
}

/** Result of ensuring the mandatory head-office branch during organisation provisioning. */
data class HeadOfficeDraftResult(
    val branchId: UUID,
    val created: Boolean,
)

/** Durable prerequisites required before an organisation can operate or be reactivated. */
enum class OrganisationSetupRequirement {
    DEFAULT_SETTINGS,
    BUSINESS_DATE,
    ACTIVE_HEAD_OFFICE,
    REFERENCE_SEQUENCES,
    DEFAULT_ROLES_AND_PERMISSIONS,
}

/** Access-control cleanup port for controlled organisation deprovisioning. */
interface OrganisationAccessStore {
    /** Lists every non-terminal branch that must be handled during deprovisioning. */
    fun branchesForDeprovisioning(organisationId: UUID): List<BranchLifecycleSnapshot>

    /** Lists every non-revoked membership that must be handled during deprovisioning. */
    fun membershipsForDeprovisioning(organisationId: UUID): List<MembershipLifecycleSnapshot>

    /** Returns each required durable setup prerequisite which is currently missing. */
    fun missingRequiredSetup(organisationId: UUID): Set<OrganisationSetupRequirement>

    /** Revokes each active assignment and returns its durable audit identity. */
    fun revokeActiveAssignments(organisationId: UUID): List<DeprovisionedAssignment>

    /** Returns the organisation's ISO 3166-1 alpha-2 country code (#512, the regulatory market). */
    fun countryCode(organisationId: UUID): String
}

/** Lifecycle state read for a branch before controlled organisation deprovisioning. */
data class BranchLifecycleSnapshot(
    val branchId: UUID,
    val status: BranchLifecycleState,
)

/** Lifecycle state read for a membership before controlled organisation deprovisioning. */
data class MembershipLifecycleSnapshot(
    val membershipId: UUID,
    val status: MembershipLifecycleState,
)

/**
 * Assignment revoked as part of a deprovisioning cascade and retained for audit reporting.
 * [branchId] is the branch the assignment is on: a branch assignment's branch, or a branch-scoped
 * role assignment's, and null for a tenant-scoped role assignment.
 */
data class DeprovisionedAssignment(
    val assignmentId: UUID,
    val assignmentType: String,
    val branchId: UUID?,
    val userId: UUID,
)

/** Organisation settings persistence port for post-provisioning configuration changes. */
interface OrganisationSettingsStore {
    /** Returns the currently effective values for the requested setting keys. */
    fun currentSettings(
        organisationId: UUID,
        keys: Set<String>,
    ): Map<String, String>

    /** Closes each currently effective row and inserts a new effective-dated row per key. */
    fun updateSettings(
        organisationId: UUID,
        updates: Map<String, String>,
        actorId: UUID,
    )

    /** Returns the currently effective stored setting for [key], or null when unset. */
    fun currentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting?

    /**
     * The value currently stored for [key], or null when unset, read `FOR SHARE` in the caller's
     * transaction: the row cannot change until it ends (ADR 0066). For non-sensitive keys.
     */
    fun sharedSettingValue(
        organisationId: UUID,
        key: String,
    ): String?

    /** Returns every currently effective stored setting for the organisation. */
    fun currentSettingsList(organisationId: UUID): List<StoredSetting>

    /**
     * Takes the per-key lock every writer of [key] takes, then returns the setting current under
     * it, or null when unset (#277). It runs in the caller's transaction, which holds the lock
     * until it ends: a write of [key] waits for the caller to commit, so what was read stays
     * current for the caller's whole transaction.
     */
    fun lockedCurrentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting?

    // Port signature shared by adapters and fakes; a parameter object is a separate change.

    /**
     * Closes the open row for [key], inserts a typed replacement, and returns the row closed while
     * holding the per-key lock; null means no row was currently effective.
     */
    @Suppress("LongParameterList")
    fun upsertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        valueType: String,
        sensitive: Boolean,
        actorId: UUID,
    ): StoredSetting?

    /** Closes the open row for [key] with no replacement; false when no open row existed. */
    fun deactivateSetting(
        organisationId: UUID,
        key: String,
        actorId: UUID,
    ): Boolean
}

/** An organisation setting row with its type and sensitivity metadata, as read back or written. */
data class StoredSetting(
    val key: String,
    val value: String,
    val valueType: String,
    val sensitive: Boolean,
) {
    /** Builders for setting rows the platform is about to write. */
    companion object {
        /**
         * Validates [rawValue] against [TenantSettingCatalog] and builds the row [key] must be
         * stored as, so a caller supplying settings cannot choose their own storage metadata.
         *
         * Throws [com.finaxis.platform.common.application.InvalidOperationException] for a key the
         * catalog does not define, for a sensitive key (its value is sealed under the tenant's data
         * key, which a draft does not have until approval creates it, #505 ADR 0060 W6), and
         * whatever the key's own type rule throws for a bad value -
         * `accounting.currency_invalid` for `base_currency`, for instance. That is the same
         * treatment `TenantSettingsService.createOrUpdate` gives a key, which is the point: an
         * uncatalogued key accepted here would be a setting the `/settings` endpoint refuses to
         * create and can only ever report as unmanaged.
         */
        fun fromCatalog(
            key: String,
            rawValue: String,
        ): StoredSetting {
            val definition = TenantSettingCatalog.require(key)
            requireNotSensitive(definition)
            val value = TenantSettingCatalog.canonicalize(key, rawValue)
            requireNotSwitchedOff(definition, value)
            return StoredSetting(
                key = definition.key,
                value = value,
                valueType = definition.valueType.name,
                sensitive = definition.sensitive,
            )
        }

        /**
         * Refuses a sensitive key at draft time (#505). A sensitive value needs the tenant's
         * data key, which exists only from approval, so the draft cannot store one; the setting
         * is set after approval through the settings route. Refused before any write, as a clean
         * 4xx.
         */
        internal fun requireNotSensitive(definition: TenantSettingDefinition) {
            if (definition.sensitive) {
                throw InvalidOperationException(safeDetail = SENSITIVE_AT_DRAFT_DETAIL)
            }
        }

        /**
         * A draft has one author, so it cannot turn off a switch that is on by default: that
         * needs a second person (ADR 0066), after approval.
         */
        private fun requireNotSwitchedOff(
            definition: TenantSettingDefinition,
            value: String,
        ) {
            if (definition.guardedSwitch && definition.isOn(null) && !definition.isOn(value)) {
                throw ConflictException(
                    code = LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL,
                    safeDetail =
                        "A draft cannot turn a maker-checker switch off; after approval, a " +
                            "switch request that a second person approves does.",
                )
            }
        }

        private const val SENSITIVE_AT_DRAFT_DETAIL =
            "A sensitive setting is set after approval, not on the draft."
    }
}

/** Business date persistence port for the controlled, optimistically-locked business date. */
interface BusinessDateStore {
    /** Returns the current business date snapshot used for optimistic-lock validation. */
    fun current(organisationId: UUID): BusinessDateSnapshot?

    /**
     * The same snapshot read under a shared row lock, for accounting's post-claim posting gate.
     *
     * A second method rather than a flag on [current], and deliberately so: the two have different
     * preconditions - this one requires an active transaction and leaves a lock behind that is held
     * until commit - and a boolean parameter would let a read-side caller acquire that lock by
     * accident. It is the lifecycle half of
     * [com.finaxis.platform.accounting.AccountingBusinessDateLookup.currentBusinessDateForPosting],
     * whose KDoc carries the full account of the window it closes.
     *
     * Shared, not exclusive: postings must not block each other on the tenant's business date.
     * What the lock does is make a concurrent [startCob] wait for the postings already in flight,
     * or - when the close committed first - make this read raise `40001` instead of answering from
     * the caller's pre-close snapshot.
     */
    fun lockCurrentForPosting(organisationId: UUID): BusinessDateSnapshot?

    /**
     * The same snapshot, locked for a change of the day (#582): it waits for every act that holds
     * the day `FOR SHARE`, and keeps a later one out until commit, so what is read after it still
     * holds when the day ends. It needs an active transaction.
     */
    fun lockForChange(organisationId: UUID): BusinessDateSnapshot?

    /** Advances the business date; returns `false` when [expectedRowVersion] is stale. */
    fun advance(
        organisationId: UUID,
        newDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean

    /** Inserts the singleton business-date row as OPEN; false when one already exists. */
    fun initialize(
        organisationId: UUID,
        initialDate: LocalDate,
        actorId: UUID,
    ): Boolean

    /** Sets status under optimistic lock without touching the COB date; false when stale. */
    fun changeStatus(
        organisationId: UUID,
        newStatus: String,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean

    /** Starts COB: sets status CLOSING and the COB date under optimistic lock; false when stale. */
    fun startCob(
        organisationId: UUID,
        cobDate: LocalDate,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean
}

/** Current business date read for optimistic-lock validation before advancing it. */
data class BusinessDateSnapshot(
    val currentBusinessDate: LocalDate,
    val status: String,
    val rowVersion: Long,
)

/** Append-only persistence port for business-date / COB status change history. */
interface BusinessDateHistoryStore {
    /** Appends one history entry. */
    fun append(entry: BusinessDateHistoryEntry)

    /** Returns a page of history entries newest-first for the organisation. */
    fun list(
        organisationId: UUID,
        page: Int,
        size: Int,
    ): BusinessDateHistoryPage
}

/** A business-date / COB status change to append to history. */
data class BusinessDateHistoryEntry(
    val organisationId: UUID,
    val eventType: String,
    val fromStatus: String?,
    val toStatus: String,
    val fromBusinessDate: LocalDate?,
    val toBusinessDate: LocalDate,
    val actorId: UUID?,
    val reason: String?,
    val occurredAt: Instant,
    /** The override the step was taken under, when a check failed (#582). */
    val overrideId: UUID? = null,
)

/** A history entry read back for the history query. */
data class BusinessDateHistoryRecord(
    val eventType: String,
    val fromStatus: String?,
    val toStatus: String,
    val fromBusinessDate: LocalDate?,
    val toBusinessDate: LocalDate,
    val actorId: UUID?,
    val reason: String?,
    val occurredAt: Instant,
    /** The override the step was taken under, when a check failed (#582). */
    val overrideId: UUID? = null,
)

/** A page of business-date history entries. */
data class BusinessDateHistoryPage(
    val items: List<BusinessDateHistoryRecord>,
    val totalItems: Long,
)

/** Read port for pagination-safe organisation administration queries. */
interface OrganisationQueryStore {
    /** Retrieves an organisation by the externally stable tenant code. */
    fun findByCode(tenantCode: String): OrganisationSummary?

    /** Lists organisations using the bounded filter supplied by the application layer. */
    fun list(filter: OrganisationListFilter): OrganisationPage
}

/**
 * The audit action recorded for every successful branch amendment. The approval rule reads these
 * events to learn who ever amended a branch, so the writer and the reader share this one constant.
 */
const val BRANCH_UPDATE_AUDIT_ACTION = "branch.update"

/** The audit `entity_type` of every branch event, shared by the audit writer and the reader. */
const val BRANCH_AUDIT_ENTITY_TYPE = "BRANCH"

/**
 * The two zones a new branch can default to (#276): the tenant's current `default_timezone`
 * setting, null when unset, and the organisation's own zone, null only when the organisation does
 * not exist.
 */
data class BranchTimezoneDefaults(
    val setting: String?,
    val organisation: String?,
)

/** Branch lifecycle persistence port, always scoped to its owning organisation. */
@Suppress("TooManyFunctions") // One cohesive branch-lookup port; splitting it buys nothing.
interface BranchLifecycleStore {
    /** Resolves the lifecycle state of an owning organisation. */
    fun organisationState(organisationId: UUID): OrganisationLifecycleState?

    /**
     * Persists a branch draft and returns its identifier. [CreateBranchCommand.timezone] is
     * already resolved: the service never passes a null zone.
     */
    fun createDraft(command: CreateBranchCommand): UUID

    /** The zones a branch created in [organisationId] without a zone of its own defaults to. */
    fun branchTimezoneDefaults(organisationId: UUID): BranchTimezoneDefaults

    /** Checks uniqueness of a branch code within the selected organisation. */
    fun branchCodeExists(
        organisationId: UUID,
        branchCode: String,
        excludingBranchId: UUID? = null,
    ): Boolean

    /** Resolves a branch code only within the selected organisation. */
    fun branchCode(
        organisationId: UUID,
        branchId: UUID,
    ): String?

    /** Checks that a parent branch is scoped to the selected organisation. */
    fun parentBelongsToOrganisation(
        organisationId: UUID,
        parentBranchId: UUID,
    ): Boolean

    /** Resolves a branch lifecycle state only within the selected organisation. */
    fun branchState(
        organisationId: UUID,
        branchId: UUID,
    ): BranchLifecycleState?

    /**
     * Whether [branchId] is the organisation's head office: the branch the bootstrap seeds under
     * the reserved head-office code, which tenant approval and the initial administrator rely on.
     * False for any other branch and for one outside [organisationId].
     */
    fun isHeadOffice(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /** Resolves an existing branch parent only inside its organisation. */
    fun parentBranchId(
        organisationId: UUID,
        branchId: UUID,
    ): UUID?

    /** Resolves the creator (maker) user ID of a branch. */
    fun createdBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID?

    /**
     * Takes the organisation row's `FOR NO KEY UPDATE` lock to the end of the calling
     * transaction, so a platform checker's window count ([hasActiveBranchBeyondBootstrap]) read
     * after it sees whatever a rival platform checker or tenant activation committed first
     * (ADR 0028 point 8). The same lock as
     * [OrganisationLifecycleProvisioningStore.lockOrganisation]; requires an active transaction
     * and does nothing for an unknown organisation.
     */
    fun lockOrganisation(organisationId: UUID)

    /**
     * Returns whether the organisation has an ACTIVE branch that the bootstrap did not create,
     * that is one whose creator is not the system actor (the bootstrap seeds the head office).
     */
    fun hasActiveBranchBeyondBootstrap(organisationId: UUID): Boolean

    /**
     * Applies the changes in [command] to a branch that is still `DRAFT` or `ACTIVE`, bumping its
     * row version; false when no such branch row matched, that is its status changed meanwhile.
     */
    fun updateBranch(command: UpdateBranchCommand): Boolean

    /**
     * Claims [parentBranchId] as a parent for a branch being moved under it: false when it is
     * `CLOSED` or `ARCHIVED` (or absent). On success the parent row is written (its version is
     * bumped, nothing else), so a close that read the parent before this transaction commits fails
     * its optimistic-lock check instead of closing a branch that now has an active child, and a
     * close that committed first is seen here. A read lock would not do: the close's own update
     * has already passed its child check by the time it would wait.
     */
    fun claimOpenParent(
        organisationId: UUID,
        parentBranchId: UUID,
    ): Boolean

    /**
     * Serialises parent changes inside one organisation until the transaction ends, so two moves
     * that are each acyclic alone cannot together close a cycle. Requires a transaction.
     */
    fun lockBranchHierarchy(organisationId: UUID)

    /** Resolves the user who performed the latest SUBMIT transition of a branch, if any. */
    fun submittedBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID?

    /**
     * Whether [actorId] has a successful `branch.update` audit event on the branch, that is
     * whether they ever amended it. Amends happen only in `DRAFT` or `ACTIVE` and an approval is
     * only reachable from `PENDING_APPROVAL`, so "ever" is every amender of the version being
     * approved. The row's own `updated_by` cannot answer this: every status transition (a
     * checker's return, a submit) stamps it too, so at approval time it is always the submitter.
     */
    fun hasAmended(
        organisationId: UUID,
        branchId: UUID,
        actorId: UUID,
    ): Boolean
}

/** Organisation-scoped persistence port for user-to-branch assignments. */
interface BranchAssignmentStore {
    /** Returns whether the global application user exists. */
    fun userExists(userId: UUID): Boolean

    /** Resolves a user membership only within the selected organisation. */
    fun membership(
        organisationId: UUID,
        userId: UUID,
    ): MembershipSnapshot?

    /**
     * Creates or reactivates a user-to-branch assignment, or finds the ACTIVE one already there,
     * and returns its id with whether state changed.
     */
    fun assign(command: AssignUserToBranchCommand): BranchAssignmentWrite

    /**
     * The tuple of the assignment [assignmentId] of [organisationId], whatever its status. For
     * the service's own authorised lookup: it is never returned to a caller.
     */
    fun findAssignment(
        organisationId: UUID,
        assignmentId: UUID,
    ): BranchAssignmentTarget?

    /** Returns whether the exact assignment is currently active. */
    fun isActive(command: RevokeUserBranchAssignmentCommand): Boolean

    /** Counts active assignments for membership-revocation safety validation. */
    fun activeAssignments(
        organisationId: UUID,
        userId: UUID,
    ): Int

    /** Marks a user-to-branch assignment revoked; returns true only if state changed. */
    fun revoke(command: RevokeUserBranchAssignmentCommand): Boolean
}

/**
 * The branch's lifecycle state, read under a shared lock on its row, for accounting's posting path.
 *
 * Accounting asks this - through `AccountingTenantLookup.isBranchPostableForPosting` - before it
 * commits a journal into the branch, for the reason
 * [OrganisationBootstrapStore.lockBaseCurrencyCode] exists: at `SERIALIZABLE` a plain read cannot
 * see a suspension committed after the posting's snapshot (#357). Shared, so postings do not wait
 * on each other; any write to the row - a status transition or an edit - waits for the postings
 * that hold it, or aborts one whose snapshot predates it. A port of its own rather than one more
 * method on a provisioning store: nothing in lifecycle needs it, and the lock is accounting's
 * precondition, not provisioning's.
 */
fun interface BranchPostingLock {
    /**
     * Returns the state of [branchId] in [organisationId] under `FOR SHARE`, or null when it is not
     * a branch of that organisation. Requires an active transaction; the lock is held to its end.
     */
    fun lockBranchState(
        organisationId: UUID,
        branchId: UUID,
    ): BranchLifecycleState?
}

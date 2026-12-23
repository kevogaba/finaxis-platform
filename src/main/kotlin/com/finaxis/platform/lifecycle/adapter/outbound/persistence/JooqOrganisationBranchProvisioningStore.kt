package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.boundedPageOffset
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BRANCH_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_INITIAL_ADMINISTRATOR_BOOTSTRAP
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.ROLE_PERMISSION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_BRANCH_ASSIGNMENT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.application.AmendOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.AssignUserToBranchCommand
import com.finaxis.platform.lifecycle.application.BRANCH_AUDIT_ENTITY_TYPE
import com.finaxis.platform.lifecycle.application.BRANCH_UPDATE_AUDIT_ACTION
import com.finaxis.platform.lifecycle.application.BranchAssignmentStore
import com.finaxis.platform.lifecycle.application.BranchAssignmentTarget
import com.finaxis.platform.lifecycle.application.BranchAssignmentType
import com.finaxis.platform.lifecycle.application.BranchAssignmentWrite
import com.finaxis.platform.lifecycle.application.BranchLifecycleSnapshot
import com.finaxis.platform.lifecycle.application.BranchLifecycleStore
import com.finaxis.platform.lifecycle.application.BranchPostingLock
import com.finaxis.platform.lifecycle.application.BranchTimezoneDefaults
import com.finaxis.platform.lifecycle.application.CreateBranchCommand
import com.finaxis.platform.lifecycle.application.CreateOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.DeprovisionedAssignment
import com.finaxis.platform.lifecycle.application.HeadOfficeDraftResult
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapFailureCode
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapStatus
import com.finaxis.platform.lifecycle.application.MembershipLifecycleSnapshot
import com.finaxis.platform.lifecycle.application.MembershipSnapshot
import com.finaxis.platform.lifecycle.application.MembershipType
import com.finaxis.platform.lifecycle.application.ORGANISATION_AMEND_AUDIT_ACTION
import com.finaxis.platform.lifecycle.application.ORGANISATION_AUDIT_ENTITY_TYPE
import com.finaxis.platform.lifecycle.application.OrganisationAccessStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.lifecycle.application.OrganisationListFilter
import com.finaxis.platform.lifecycle.application.OrganisationPage
import com.finaxis.platform.lifecycle.application.OrganisationQueryStore
import com.finaxis.platform.lifecycle.application.OrganisationSetupRequirement
import com.finaxis.platform.lifecycle.application.OrganisationSummary
import com.finaxis.platform.lifecycle.application.RevokeUserBranchAssignmentCommand
import com.finaxis.platform.lifecycle.application.StoredSetting
import com.finaxis.platform.lifecycle.application.UpdateBranchCommand
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.BranchLifecycleTransition
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * jOOQ adapter for organisation provisioning, branch lifecycle facts, and organisation-bounded
 * branch assignments. It intentionally performs no physical deletes during deprovisioning.
 */
@Component
@Suppress("TooManyFunctions") // Implements the cohesive BranchLifecycleStore port.
class JooqOrganisationBranchProvisioningStore(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : OrganisationLifecycleProvisioningStore,
    BranchLifecycleStore {
    override fun lifecycleState(organisationId: UUID): OrganisationLifecycleState? =
        dsl
            .select(ORGANISATION.STATUS)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.STATUS)
            ?.let(OrganisationLifecycleState::valueOf)

    override fun createDraft(command: CreateOrganisationDraftCommand): UUID {
        val now = now()
        return dsl
            .insertInto(ORGANISATION)
            .set(ORGANISATION.TENANT_CODE, command.tenantCode)
            .set(ORGANISATION.DISPLAY_NAME, command.displayName)
            .set(ORGANISATION.LEGAL_NAME, command.legalName)
            .set(ORGANISATION.REGISTRATION_NUMBER, command.registrationNumber)
            .set(ORGANISATION.COUNTRY_CODE, command.countryCode)
            .set(ORGANISATION.BASE_CURRENCY_CODE, command.baseCurrencyCode)
            .set(ORGANISATION.TIMEZONE, command.timezone)
            .set(ORGANISATION.STATUS, OrganisationLifecycleState.DRAFT.name)
            .set(ORGANISATION.CREATED_AT, now)
            .set(ORGANISATION.CREATED_BY, command.requestedBy)
            .set(ORGANISATION.UPDATED_AT, now)
            .set(ORGANISATION.UPDATED_BY, command.requestedBy)
            .returning(ORGANISATION.ID)
            .fetchOne()
            ?.id
            ?: error("Insert into organisation returned no generated identifier.")
    }

    override fun lockOrganisation(organisationId: UUID) {
        // Outside a transaction the lock is released by the statement that took it.
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Locking an organisation for a provisioning decision requires an active transaction."
        }
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .forNoKeyUpdate()
            .fetch()
    }

    override fun lockOrganisationShared(organisationId: UUID) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Reading a maker-checker switch under the organisation lock requires a transaction."
        }
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .forShare()
            .fetch()
    }

    override fun amendDraft(command: AmendOrganisationDraftCommand) {
        val now = now()
        // A legal name or registration number the amend does not send is left as stored; only a
        // sent one is written, and a sent null clears it.
        val changes = mutableMapOf<Field<*>, Any?>()
        if (command.changesLegalName) changes[ORGANISATION.LEGAL_NAME] = command.legalName
        if (command.changesRegistrationNumber) {
            changes[ORGANISATION.REGISTRATION_NUMBER] = command.registrationNumber
        }
        dsl
            .update(ORGANISATION)
            .set(changes)
            .set(ORGANISATION.TENANT_CODE, command.tenantCode)
            .set(ORGANISATION.DISPLAY_NAME, command.displayName)
            .set(ORGANISATION.COUNTRY_CODE, command.countryCode)
            .set(ORGANISATION.BASE_CURRENCY_CODE, command.baseCurrencyCode)
            .set(ORGANISATION.TIMEZONE, command.timezone)
            .set(ORGANISATION.UPDATED_AT, now)
            .set(ORGANISATION.UPDATED_BY, command.actorId)
            .set(ORGANISATION.ROW_VERSION, ORGANISATION.ROW_VERSION.plus(1))
            .where(ORGANISATION.ID.eq(command.organisationId))
            .execute()
    }

    override fun saveSettings(
        organisationId: UUID,
        settings: List<StoredSetting>,
        actorId: UUID,
    ) {
        settings.forEach { setting ->
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisationId)
                .set(ORGANISATION_SETTING.SETTING_KEY, setting.key)
                .set(
                    ORGANISATION_SETTING.SETTING_VALUE,
                    JSONB.jsonb(objectMapper.writeValueAsString(setting.value)),
                ).set(ORGANISATION_SETTING.VALUE_TYPE, setting.valueType)
                .set(ORGANISATION_SETTING.IS_SENSITIVE, setting.sensitive)
                .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now())
                .set(ORGANISATION_SETTING.CREATED_AT, now())
                .set(ORGANISATION_SETTING.CREATED_BY, actorId)
                .set(ORGANISATION_SETTING.UPDATED_AT, now())
                .set(ORGANISATION_SETTING.UPDATED_BY, actorId)
                .execute()
        }
    }

    override fun hasRequiredMetadata(organisationId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .and(ORGANISATION.TENANT_CODE.ne(""))
                .and(ORGANISATION.DISPLAY_NAME.ne(""))
                .and(ORGANISATION.COUNTRY_CODE.isNotNull)
                .and(ORGANISATION.BASE_CURRENCY_CODE.isNotNull)
                .and(ORGANISATION.TIMEZONE.ne("")),
        )

    override fun hasAmendedOrganisation(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean =
        dsl.fetchExists(
            AUDIT_EVENT,
            // Leads idx_audit_event_organisation_entity, as the branch amender read does.
            AUDIT_EVENT.ORGANISATION_ID
                .eq(organisationId)
                .and(AUDIT_EVENT.ENTITY_TYPE.eq(ORGANISATION_AUDIT_ENTITY_TYPE))
                .and(AUDIT_EVENT.ENTITY_ID.eq(organisationId))
                .and(AUDIT_EVENT.ACTION.eq(ORGANISATION_AMEND_AUDIT_ACTION))
                .and(AUDIT_EVENT.OUTCOME.eq(AuditOutcome.SUCCESS.name))
                .and(AUDIT_EVENT.ACTOR_USER_ID.eq(actorId)),
        )

    /** Finds a compact organisation projection using the stable tenant-code field. */
    fun findByCode(tenantCode: String): OrganisationSummary? {
        val b = ORGANISATION_INITIAL_ADMINISTRATOR_BOOTSTRAP
        return dsl
            .select(
                ORGANISATION.ID,
                ORGANISATION.TENANT_CODE,
                ORGANISATION.DISPLAY_NAME,
                ORGANISATION.COUNTRY_CODE,
                ORGANISATION.STATUS,
                ORGANISATION.CREATED_AT,
                b.STATUS,
                b.ATTEMPTS,
                b.USER_ID,
                b.MEMBERSHIP_ID,
                b.LAST_FAILURE_CODE,
            ).from(ORGANISATION)
            .leftJoin(b)
            .on(b.ORGANISATION_ID.eq(ORGANISATION.ID))
            .where(ORGANISATION.TENANT_CODE.eq(tenantCode))
            .fetchOne()
            ?.let(::organisationSummary)
    }

    /** Executes the bounded organisation administration query. */
    fun list(filter: OrganisationListFilter): OrganisationPage {
        val b = ORGANISATION_INITIAL_ADMINISTRATOR_BOOTSTRAP
        var condition: Condition = DSL.trueCondition()
        filter.status?.let { condition = condition.and(ORGANISATION.STATUS.eq(it.name)) }
        filter.countryCode?.let { condition = condition.and(ORGANISATION.COUNTRY_CODE.eq(it)) }
        filter.createdFrom?.let {
            condition =
                condition.and(ORGANISATION.CREATED_AT.ge(it.atOffset(ZoneOffset.UTC)))
        }
        filter.createdTo?.let {
            condition =
                condition.and(ORGANISATION.CREATED_AT.le(it.atOffset(ZoneOffset.UTC)))
        }
        val total = dsl.fetchCount(ORGANISATION, condition).toLong()
        val offset =
            boundedPageOffset(filter.page, filter.size, total)
                ?: return OrganisationPage(emptyList(), total)
        val items =
            dsl
                .select(
                    ORGANISATION.ID,
                    ORGANISATION.TENANT_CODE,
                    ORGANISATION.DISPLAY_NAME,
                    ORGANISATION.COUNTRY_CODE,
                    ORGANISATION.STATUS,
                    ORGANISATION.CREATED_AT,
                    b.STATUS,
                    b.ATTEMPTS,
                    b.USER_ID,
                    b.MEMBERSHIP_ID,
                    b.LAST_FAILURE_CODE,
                ).from(ORGANISATION)
                .leftJoin(b)
                .on(b.ORGANISATION_ID.eq(ORGANISATION.ID))
                .where(condition)
                .orderBy(ORGANISATION.CREATED_AT.desc())
                .limit(filter.size)
                .offset(offset)
                .fetch(::organisationSummary)
        return OrganisationPage(items, total)
    }

    override fun organisationState(organisationId: UUID): OrganisationLifecycleState? =
        lifecycleState(organisationId)

    override fun branchTimezoneDefaults(organisationId: UUID): BranchTimezoneDefaults {
        val setting =
            DSL
                .select(settingText())
                .from(ORGANISATION_SETTING)
                .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
                .and(ORGANISATION_SETTING.SETTING_KEY.eq(TenantSettingCatalog.DEFAULT_TIMEZONE_KEY))
                .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
                .asField<String>()
        return dsl
            .select(setting, ORGANISATION.TIMEZONE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne { BranchTimezoneDefaults(setting = it.value1(), organisation = it.value2()) }
            ?: BranchTimezoneDefaults(setting = null, organisation = null)
    }

    override fun createDraft(command: CreateBranchCommand): UUID {
        val timezone = requireNotNull(command.timezone) { "A branch draft needs a resolved zone." }
        val id =
            dsl
                .insertInto(
                    BRANCH,
                ).set(BRANCH.ORGANISATION_ID, command.organisationId)
                .set(BRANCH.BRANCH_CODE, command.branchCode)
                .set(BRANCH.BRANCH_NAME, command.branchName)
                .set(
                    BRANCH.BRANCH_TYPE,
                    command.branchType,
                ).set(BRANCH.PARENT_BRANCH_ID, command.parentBranchId)
                .set(
                    BRANCH.STATUS,
                    BranchLifecycleState.DRAFT.name,
                ).set(BRANCH.TIMEZONE, timezone)
                .set(
                    BRANCH.ADDRESS_JSONB,
                    JSONB.jsonb(objectMapper.writeValueAsString(command.address)),
                ).set(BRANCH.CREATED_AT, now())
                .set(BRANCH.CREATED_BY, command.requestedBy)
                .set(BRANCH.UPDATED_AT, now())
                .set(BRANCH.UPDATED_BY, command.requestedBy)
                .returning(BRANCH.ID)
                .fetchOne()
                ?.id
                ?: error("Insert into branch returned no generated identifier.")
        dsl
            .insertInto(BRANCH_TRANSITION_LOG)
            .set(BRANCH_TRANSITION_LOG.ORGANISATION_ID, command.organisationId)
            .set(BRANCH_TRANSITION_LOG.BRANCH_ID, id)
            .set(BRANCH_TRANSITION_LOG.ENTITY_ID, id)
            .set(BRANCH_TRANSITION_LOG.TRANSITION_NAME, "CREATE_DRAFT")
            .set(BRANCH_TRANSITION_LOG.STATUS_FROM, "NONE")
            .set(BRANCH_TRANSITION_LOG.STATUS_TO, BranchLifecycleState.DRAFT.name)
            .set(BRANCH_TRANSITION_LOG.CREATED_AT, now())
            .set(BRANCH_TRANSITION_LOG.CREATED_BY, command.requestedBy)
            .set(BRANCH_TRANSITION_LOG.UPDATED_AT, now())
            .set(BRANCH_TRANSITION_LOG.UPDATED_BY, command.requestedBy)
            .set(BRANCH_TRANSITION_LOG.METADATA_JSONB, JSONB.jsonb("{\"creation\":true}"))
            .execute()
        return id
    }

    override fun updateBranch(command: UpdateBranchCommand): Boolean {
        val changes = mutableMapOf<Field<*>, Any?>()
        command.branchName?.let { changes[BRANCH.BRANCH_NAME] = it }
        if (command.changesParent) changes[BRANCH.PARENT_BRANCH_ID] = command.parentBranchId
        command.timezone?.let { changes[BRANCH.TIMEZONE] = it }
        command.address?.let {
            changes[BRANCH.ADDRESS_JSONB] = JSONB.jsonb(objectMapper.writeValueAsString(it))
        }
        // The status predicate is the guard: a suspend or close committed since the caller read the
        // state makes this match no row, and the caller reports that as a conflict.
        return dsl
            .update(BRANCH)
            .set(changes)
            .set(BRANCH.UPDATED_AT, now())
            .set(BRANCH.UPDATED_BY, command.actorId)
            .set(BRANCH.ROW_VERSION, BRANCH.ROW_VERSION.plus(1))
            .where(BRANCH.ORGANISATION_ID.eq(command.organisationId))
            .and(BRANCH.ID.eq(command.branchId))
            .and(
                BRANCH.STATUS.`in`(
                    BranchLifecycleState.DRAFT.name,
                    BranchLifecycleState.ACTIVE.name,
                ),
            ).execute() == 1
    }

    override fun claimOpenParent(
        organisationId: UUID,
        parentBranchId: UUID,
    ): Boolean =
        dsl
            .update(BRANCH)
            .set(BRANCH.ROW_VERSION, BRANCH.ROW_VERSION.plus(1))
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.eq(parentBranchId))
            .and(
                BRANCH.STATUS.notIn(
                    BranchLifecycleState.CLOSED.name,
                    BranchLifecycleState.ARCHIVED.name,
                ),
            ).execute() == 1

    override fun lockBranchHierarchy(organisationId: UUID) {
        // NO KEY UPDATE excludes another parent change but not the key-share locks branch inserts
        // take on this row, so creating branches is not held up.
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .forNoKeyUpdate()
            .fetch()
    }

    override fun branchCodeExists(
        organisationId: UUID,
        branchCode: String,
        excludingBranchId: UUID?,
    ): Boolean {
        var condition =
            BRANCH.ORGANISATION_ID
                .eq(
                    organisationId,
                ).and(BRANCH.BRANCH_CODE.eq(branchCode))
        excludingBranchId?.let { condition = condition.and(BRANCH.ID.ne(it)) }
        return dsl.fetchExists(dsl.selectOne().from(BRANCH).where(condition))
    }

    override fun branchCode(
        organisationId: UUID,
        branchId: UUID,
    ): String? =
        dsl
            .select(
                BRANCH.BRANCH_CODE,
            ).from(
                BRANCH,
            ).where(
                BRANCH.ORGANISATION_ID.eq(organisationId),
            ).and(BRANCH.ID.eq(branchId))
            .fetchOne(BRANCH.BRANCH_CODE)

    override fun parentBelongsToOrganisation(
        organisationId: UUID,
        parentBranchId: UUID,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(
                    BRANCH,
                ).where(BRANCH.ORGANISATION_ID.eq(organisationId))
                .and(BRANCH.ID.eq(parentBranchId)),
        )

    override fun isHeadOffice(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(BRANCH)
                .where(BRANCH.ORGANISATION_ID.eq(organisationId))
                .and(BRANCH.ID.eq(branchId))
                .and(BRANCH.BRANCH_CODE.eq(OrganisationBootstrapDefaults.HEAD_OFFICE_CODE)),
        )

    override fun branchState(
        organisationId: UUID,
        branchId: UUID,
    ): BranchLifecycleState? =
        dsl
            .select(
                BRANCH.STATUS,
            ).from(
                BRANCH,
            ).where(
                BRANCH.ORGANISATION_ID.eq(organisationId),
            ).and(BRANCH.ID.eq(branchId))
            .fetchOne(BRANCH.STATUS)
            ?.let(BranchLifecycleState::valueOf)

    override fun parentBranchId(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? =
        dsl
            .select(BRANCH.PARENT_BRANCH_ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.eq(branchId))
            .fetchOne(BRANCH.PARENT_BRANCH_ID)

    override fun createdBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? =
        dsl
            .select(BRANCH.CREATED_BY)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.eq(branchId))
            .fetchOne(BRANCH.CREATED_BY)

    override fun hasActiveBranchBeyondBootstrap(organisationId: UUID): Boolean =
        dsl.fetchExists(
            BRANCH,
            BRANCH.ORGANISATION_ID
                .eq(organisationId)
                .and(BRANCH.STATUS.eq(BranchLifecycleState.ACTIVE.name))
                .and(BRANCH.CREATED_BY.isDistinctFrom(SystemActor.ID)),
        )

    override fun submittedBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? =
        dsl
            .select(BRANCH_TRANSITION_LOG.CREATED_BY)
            .from(BRANCH_TRANSITION_LOG)
            .where(BRANCH_TRANSITION_LOG.ORGANISATION_ID.eq(organisationId))
            // entity_id = branch_id (chk_branch_transition_log_entity); entity_id is what
            // idx_branch_transition_log_organisation_entity (organisation_id, entity_id,
            // created_at DESC) leads with, so this is a bounded index range rather than a scan.
            .and(BRANCH_TRANSITION_LOG.ENTITY_ID.eq(branchId))
            .and(BRANCH_TRANSITION_LOG.TRANSITION_NAME.eq(BranchLifecycleTransition.SUBMIT.name))
            .orderBy(BRANCH_TRANSITION_LOG.CREATED_AT.desc(), BRANCH_TRANSITION_LOG.ID.desc())
            .limit(1)
            .fetchOne(BRANCH_TRANSITION_LOG.CREATED_BY)

    override fun hasAmended(
        organisationId: UUID,
        branchId: UUID,
        actorId: UUID,
    ): Boolean =
        dsl.fetchExists(
            AUDIT_EVENT,
            // Leads idx_audit_event_organisation_entity (organisation_id, entity_type, entity_id,
            // event_time DESC), so this is a bounded index range, not a scan of the audit trail.
            AUDIT_EVENT.ORGANISATION_ID
                .eq(organisationId)
                .and(AUDIT_EVENT.ENTITY_TYPE.eq(BRANCH_AUDIT_ENTITY_TYPE))
                .and(AUDIT_EVENT.ENTITY_ID.eq(branchId))
                .and(AUDIT_EVENT.ACTION.eq(BRANCH_UPDATE_AUDIT_ACTION))
                .and(AUDIT_EVENT.OUTCOME.eq(AuditOutcome.SUCCESS.name))
                .and(AUDIT_EVENT.ACTOR_USER_ID.eq(actorId)),
        )

    private fun now() = clock.instant().atOffset(ZoneOffset.UTC)
}

/** jOOQ adapter for durable organisation setup created inside the provisioning transaction. */
@Component
class JooqOrganisationBootstrapStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : OrganisationBootstrapStore,
    BranchPostingLock {
    override fun ensureBusinessDate(
        organisationId: UUID,
        date: LocalDate,
        overwrite: Boolean,
    ): LocalDate {
        if (hasBusinessDate(organisationId)) {
            if (!overwrite) return storedBusinessDate(organisationId)
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .execute()
            return date
        }
        dsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .execute()
        return date
    }

    override fun timezone(organisationId: UUID): String =
        requireNotNull(
            dsl
                .select(ORGANISATION.TIMEZONE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne(ORGANISATION.TIMEZONE),
        ) { "Organisation was not found." }

    private fun storedBusinessDate(organisationId: UUID): LocalDate =
        requireNotNull(
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
        ) { "Business date was not found." }

    override fun baseCurrencyCode(organisationId: UUID): String? =
        dsl
            .select(ORGANISATION.BASE_CURRENCY_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.BASE_CURRENCY_CODE)

    /**
     * The same select with `FOR SHARE`, so the code comes back attached to a row this transaction
     * holds rather than to a snapshot another transaction may already have superseded.
     *
     * Shared, not exclusive: several postings may read the code at once, and nothing in the
     * posting path writes the organisation row. The only writer is the draft amendment, which
     * cannot run against an organisation that is postable at all.
     *
     * Above `READ COMMITTED` - and the posting path runs at `SERIALIZABLE` - a change committed
     * after this transaction's snapshot makes this statement raise `40001` rather than return the
     * stale code. That failure is the point: it is what the caller's plain re-read could not do.
     * The active-transaction assertion comes first, as it does on every locking statement here,
     * because outside a transaction the lock would be taken and released by the same statement and
     * guarantee nothing at all.
     */
    override fun lockBaseCurrencyCode(organisationId: UUID): String? {
        requireActiveTransaction("Locking an organisation's base currency")
        return dsl
            .select(ORGANISATION.BASE_CURRENCY_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .forShare()
            .fetchOne(ORGANISATION.BASE_CURRENCY_CODE)
    }

    /**
     * `FOR SHARE` on the one branch row, tenant-scoped, asserted inside a transaction for the
     * reason [lockBaseCurrencyCode] gives. Above `READ COMMITTED` a change committed after this
     * transaction's snapshot makes the statement raise `40001` rather than return the stale state.
     */
    override fun lockBranchState(
        organisationId: UUID,
        branchId: UUID,
    ): BranchLifecycleState? {
        requireActiveTransaction("Locking a branch for posting")
        return dsl
            .select(BRANCH.STATUS)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.eq(branchId))
            .forShare()
            .fetchOne(BRANCH.STATUS)
            ?.let(BranchLifecycleState::valueOf)
    }

    override fun ensureHeadOfficeDraft(organisationId: UUID): HeadOfficeDraftResult {
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.BRANCH_CODE.eq(OrganisationBootstrapDefaults.HEAD_OFFICE_CODE))
            .fetchOne(BRANCH.ID)
            ?.let { return HeadOfficeDraftResult(it, false) }
        val now = now()
        val branchId =
            dsl
                .insertInto(BRANCH)
                .set(BRANCH.ORGANISATION_ID, organisationId)
                .set(BRANCH.BRANCH_CODE, OrganisationBootstrapDefaults.HEAD_OFFICE_CODE)
                .set(BRANCH.BRANCH_NAME, "Head Office")
                .set(BRANCH.BRANCH_TYPE, "HEAD_OFFICE")
                .set(BRANCH.STATUS, BranchLifecycleState.DRAFT.name)
                .set(BRANCH.TIMEZONE, timezone(organisationId))
                .set(BRANCH.CREATED_AT, now)
                .set(BRANCH.CREATED_BY, SystemActor.ID)
                .set(BRANCH.UPDATED_AT, now)
                .set(BRANCH.UPDATED_BY, SystemActor.ID)
                .returning(BRANCH.ID)
                .fetchOne()
                ?.id
                ?: error("Insert into branch returned no generated identifier.")
        dsl
            .insertInto(BRANCH_TRANSITION_LOG)
            .set(BRANCH_TRANSITION_LOG.ORGANISATION_ID, organisationId)
            .set(BRANCH_TRANSITION_LOG.BRANCH_ID, branchId)
            .set(BRANCH_TRANSITION_LOG.ENTITY_ID, branchId)
            .set(BRANCH_TRANSITION_LOG.TRANSITION_NAME, "CREATE_HEAD_OFFICE_DRAFT")
            .set(BRANCH_TRANSITION_LOG.STATUS_FROM, "NONE")
            .set(BRANCH_TRANSITION_LOG.STATUS_TO, BranchLifecycleState.DRAFT.name)
            .set(BRANCH_TRANSITION_LOG.CREATED_AT, now)
            .set(BRANCH_TRANSITION_LOG.CREATED_BY, SystemActor.ID)
            .set(BRANCH_TRANSITION_LOG.UPDATED_AT, now)
            .set(BRANCH_TRANSITION_LOG.UPDATED_BY, SystemActor.ID)
            .set(BRANCH_TRANSITION_LOG.METADATA_JSONB, JSONB.jsonb("{\"bootstrap\":true}"))
            .execute()
        return HeadOfficeDraftResult(branchId, true)
    }

    override fun createDefaultReferenceSequences(organisationId: UUID) {
        OrganisationBootstrapDefaults.SEQUENCE_CODES.forEach { code ->
            dsl
                .insertInto(REFERENCE_SEQUENCE)
                .set(REFERENCE_SEQUENCE.ORGANISATION_ID, organisationId)
                .set(REFERENCE_SEQUENCE.SEQUENCE_CODE, code)
                .set(REFERENCE_SEQUENCE.NEXT_VALUE, 1)
                .set(REFERENCE_SEQUENCE.CREATED_AT, now())
                .set(REFERENCE_SEQUENCE.CREATED_BY, SystemActor.ID)
                .set(REFERENCE_SEQUENCE.UPDATED_AT, now())
                .set(REFERENCE_SEQUENCE.UPDATED_BY, SystemActor.ID)
                .onConflict(REFERENCE_SEQUENCE.ORGANISATION_ID, REFERENCE_SEQUENCE.SEQUENCE_CODE)
                .doNothing()
                .execute()
        }
    }

    override fun createDefaultRoles(organisationId: UUID) {
        dsl.defaultRoleBundles().forEach { (roleCode, permissions) ->
            dsl
                .insertInto(ROLE)
                .set(ROLE.ORGANISATION_ID, organisationId)
                .set(ROLE.ROLE_CODE, roleCode)
                .set(ROLE.ROLE_NAME, roleCode.toDisplayName())
                .set(ROLE.SYSTEM_ROLE, true)
                .set(ROLE.STATUS, "ACTIVE")
                .set(ROLE.CREATED_AT, now())
                .set(ROLE.CREATED_BY, SystemActor.ID)
                .set(ROLE.UPDATED_AT, now())
                .set(ROLE.UPDATED_BY, SystemActor.ID)
                .onConflict(ROLE.ORGANISATION_ID, ROLE.ROLE_CODE)
                .doUpdate()
                .set(ROLE.SYSTEM_ROLE, true)
                .set(ROLE.UPDATED_AT, now())
                .set(ROLE.UPDATED_BY, SystemActor.ID)
                .execute()
            dsl.grantPermissions(organisationId, roleCode, permissions, clock)
        }
    }

    override fun headOfficeState(organisationId: UUID): BranchLifecycleState? =
        dsl
            .select(BRANCH.STATUS)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.BRANCH_CODE.eq(OrganisationBootstrapDefaults.HEAD_OFFICE_CODE))
            .fetchOne(BRANCH.STATUS)
            ?.let(BranchLifecycleState::valueOf)

    private fun hasBusinessDate(organisationId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId)),
        )

    private fun now() = clock.instant().atOffset(ZoneOffset.UTC)

    private fun requireActiveTransaction(operation: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "$operation requires an active transaction."
        }
    }
}

private fun String.toDisplayName(): String =
    replace('_', ' ').lowercase().replaceFirstChar(Char::titlecase)

/**
 * The default role bundles every newly approved tenant is seeded with. `internal`, not `private`,
 * so the permission-catalogue tests can check each bundle against the catalogue (ADR 0030) without
 * approving a fixture tenant.
 *
 * `TENANT_ADMIN` is **not listed here**: an administrator role holds every permission of its
 * scope, so its bundle is every `ACTIVE` permission whose `grant_scope` is `TENANT`, read from the
 * catalogue when the role is seeded and when readiness is checked ([roleBundles],
 * `DSLContext.defaultRoleBundles`). A new `ACTIVE` tenant-scope code therefore reaches the next
 * tenant's administrator with no edit here. The bundles below are purpose-built role design, not
 * mirrors of the catalogue, and stay explicit.
 */
internal object OrganisationBootstrapDefaults {
    const val HEAD_OFFICE_CODE = "HEAD_OFFICE"

    /** The administrator role, whose bundle is derived from the catalogue rather than listed. */
    const val TENANT_ADMIN_ROLE_CODE = "TENANT_ADMIN"

    /** The counters a tenant must hold to be ready. */
    val REQUIRED_SEQUENCE_CODES = listOf("MEMBER", "TRANSACTION", "JOURNAL")

    /**
     * The counters seeded at approval. `SACCO_MEMBER` is not required: a tenant approved by an
     * instance older than `V76` during a rolling deploy lacks it, and its first use creates it
     * (`ReferenceSequences.next` and `advanceTo`), so requiring it would only refuse a
     * reactivation.
     */
    val SEQUENCE_CODES = REQUIRED_SEQUENCE_CODES + "SACCO_MEMBER"

    /** Accounting maker: prepares and submits, never approves. */
    private val ACCOUNTING_OPERATOR_CODES =
        setOf(
            AccountingPermissions.OPENING_BALANCE_VIEW,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
            AccountingPermissions.GL_ACCOUNT_VIEW,
            AccountingPermissions.GL_ACCOUNT_CREATE,
            AccountingPermissions.GL_ACCOUNT_UPDATE,
            AccountingPermissions.GL_ACCOUNT_SUBMIT,
            AccountingPermissions.FISCAL_PERIOD_VIEW,
            AccountingPermissions.JOURNAL_VIEW,
            AccountingPermissions.JOURNAL_CREATE_MANUAL,
            AccountingPermissions.JOURNAL_SUBMIT,
            AccountingPermissions.POSTING_RULE_VIEW,
            AccountingPermissions.POSTING_RULE_CREATE,
            AccountingPermissions.POSTING_RULE_UPDATE,
            AccountingPermissions.POSTING_RULE_SUBMIT,
            AccountingPermissions.RECONCILIATION_VIEW,
            AccountingPermissions.RECONCILIATION_RUN,
            AccountingPermissions.ACCOUNTING_REPORT_VIEW,
            AccountingPermissions.ACCOUNTING_REPORT_EXPORT,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
            AccountingPermissions.EXCHANGE_RATE_PROPOSE,
            AccountingPermissions.ACCOUNT_MAPPING_VIEW,
            AccountingPermissions.ACCOUNT_MAPPING_PROPOSE,
            AccountingPermissions.CHART_TEMPLATE_ADOPT,
            AccountingPermissions.APPROPRIATION_VIEW,
            AccountingPermissions.APPROPRIATION_PREPARE,
            "auth.select_organisation",
            "auth.select_branch",
            "iam.profile.read",
        )

    /** Accounting checker: approves and posts, never prepares. */
    private val ACCOUNTING_APPROVER_CODES =
        setOf(
            AccountingPermissions.OPENING_BALANCE_VIEW,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
            AccountingPermissions.GL_ACCOUNT_VIEW,
            AccountingPermissions.GL_ACCOUNT_APPROVE,
            AccountingPermissions.GL_ACCOUNT_DEACTIVATE,
            AccountingPermissions.FISCAL_PERIOD_VIEW,
            AccountingPermissions.FISCAL_PERIOD_OPEN,
            AccountingPermissions.FISCAL_PERIOD_CLOSE,
            AccountingPermissions.JOURNAL_VIEW,
            AccountingPermissions.JOURNAL_APPROVE,
            AccountingPermissions.JOURNAL_REVERSE,
            AccountingPermissions.POSTING_RULE_VIEW,
            AccountingPermissions.POSTING_RULE_APPROVE,
            AccountingPermissions.RECONCILIATION_VIEW,
            AccountingPermissions.RECONCILIATION_RESOLVE,
            AccountingPermissions.ACCOUNTING_REPORT_VIEW,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
            AccountingPermissions.EXCHANGE_RATE_APPROVE,
            AccountingPermissions.FX_REVALUATION_VIEW,
            AccountingPermissions.FX_REVALUATION_RUN,
            AccountingPermissions.ACCOUNT_MAPPING_VIEW,
            AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
            AccountingPermissions.CHART_TEMPLATE_APPROVE,
            AccountingPermissions.APPROPRIATION_VIEW,
            AccountingPermissions.APPROPRIATION_APPROVE,
            "auth.select_organisation",
            "auth.select_branch",
            "iam.profile.read",
        )

    /**
     * The purpose-built bundles. None holds a break-glass code: only the administrator roles do.
     * Every one holds a mutation only with the views the catalogue pairs with it (ADR 0030).
     */
    val EXPLICIT_ROLE_PERMISSIONS =
        mapOf(
            "TENANT_AUDITOR" to
                setOf(
                    "audit.view",
                    "business_date.view",
                    "tenant.view",
                    "branch.view",
                    "user.view",
                    "membership.view",
                    "branch_assignment.view",
                    "role.view",
                    "role_assignment.view",
                    "permission.view",
                    "settings.view",
                    "gl_account.view",
                    "fiscal_period.view",
                    "journal.view",
                    "posting_rule.view",
                    "reconciliation.view",
                    "accounting_report.view",
                    "auth.select_organisation",
                    "auth.select_branch",
                    "iam.profile.read",
                ),
            "IAM_ADMIN" to
                setOf(
                    "user.view",
                    "user.invite",
                    "user.approve",
                    "user.assign_branch",
                    "user.assign_role",
                    "user.revoke_branch",
                    "user.revoke_role",
                    "membership.view",
                    "membership.suspend",
                    "membership.reactivate",
                    "membership.revoke",
                    "branch_assignment.view",
                    "role.create",
                    "role.update",
                    "role.assign_permission",
                    "role.view",
                    "role.activate",
                    "role.deactivate",
                    "role.remove_permission",
                    "role_assignment.view",
                    "permission.view",
                    "audit.view",
                    // To list the branches it assigns users to.
                    "branch.view",
                    "auth.select_organisation",
                    "auth.select_branch",
                    "iam.profile.read",
                ),
            "BRANCH_MANAGER" to
                setOf(
                    "branch.create",
                    "branch.update",
                    "branch.approve",
                    "branch.suspend",
                    "branch.close",
                    "branch.view",
                    "branch.reactivate",
                    "user.assign_branch",
                    // It can assign a user to a branch, so it can undo that and list the users.
                    "user.revoke_branch",
                    "user.view",
                    "branch_assignment.view",
                    "business_date.view",
                    "accounting_report.view",
                    "auth.select_organisation",
                    "auth.select_branch",
                    "iam.profile.read",
                ),
            "BRANCH_OPERATOR" to
                setOf(
                    "business_date.view",
                    "branch.view",
                    "auth.select_organisation",
                    "auth.select_branch",
                    "iam.profile.read",
                ),
            "ACCOUNTING_OPERATOR" to ACCOUNTING_OPERATOR_CODES,
            "ACCOUNTING_APPROVER" to ACCOUNTING_APPROVER_CODES,
        )

    /**
     * Every default role's bundle for one tenant: [tenantAdminCodes], the catalogue's `ACTIVE`
     * tenant-scope codes, for `TENANT_ADMIN` and the explicit lists for the rest.
     */
    fun roleBundles(tenantAdminCodes: Set<String>): Map<String, Set<String>> =
        mapOf(TENANT_ADMIN_ROLE_CODE to tenantAdminCodes) + EXPLICIT_ROLE_PERMISSIONS
}

/**
 * The default role bundles as the catalogue defines them now. The seed (`createDefaultRoles`) and
 * the readiness check behind tenant reactivation both call this, so the grant and the check
 * cannot disagree.
 */
internal fun DSLContext.defaultRoleBundles(): Map<String, Set<String>> {
    val tenantScope =
        select(PERMISSION.PERMISSION_CODE)
            .from(PERMISSION)
            .where(PERMISSION.GRANT_SCOPE.eq("TENANT"))
            .and(PERMISSION.STATUS.eq("ACTIVE"))
            .fetch(PERMISSION.PERMISSION_CODE)
            .filterNotNull()
            .toSet()
    // An empty bundle would seed an administrator that holds nothing and pass readiness vacuously.
    check(tenantScope.isNotEmpty()) { "The catalogue holds no ACTIVE tenant-scope permission." }
    return OrganisationBootstrapDefaults.roleBundles(tenantScope)
}

private fun organisationSummary(record: org.jooq.Record): OrganisationSummary {
    val b = ORGANISATION_INITIAL_ADMINISTRATOR_BOOTSTRAP
    val bootstrapStatusRaw = record.get(b.STATUS)
    val statusVal =
        OrganisationLifecycleState.valueOf(
            requireNotNull(record.get(ORGANISATION.STATUS)),
        )
    return OrganisationSummary(
        organisationId = requireNotNull(record.get(ORGANISATION.ID)),
        tenantCode = requireNotNull(record.get(ORGANISATION.TENANT_CODE)),
        displayName = requireNotNull(record.get(ORGANISATION.DISPLAY_NAME)),
        countryCode = requireNotNull(record.get(ORGANISATION.COUNTRY_CODE)),
        status = statusVal,
        createdAt = requireNotNull(record.get(ORGANISATION.CREATED_AT)).toInstant(),
        bootstrapStatus =
            bootstrapStatusRaw?.let {
                InitialAdministratorBootstrapStatus.valueOf(it)
            },
        bootstrapAttempts = record.get(b.ATTEMPTS),
        bootstrapUserId = record.get(b.USER_ID),
        bootstrapMembershipId = record.get(b.MEMBERSHIP_ID),
        lastBootstrapFailureCode =
            InitialAdministratorBootstrapFailureCode.fromStored(record.get(b.LAST_FAILURE_CODE)),
    )
}

private fun DSLContext.grantPermissions(
    organisationId: UUID,
    roleCode: String,
    permissionCodes: Set<String>,
    clock: Clock,
) {
    val roleId =
        select(ROLE.ID)
            .from(ROLE)
            .where(ROLE.ORGANISATION_ID.eq(organisationId))
            .and(ROLE.ROLE_CODE.eq(roleCode))
            .fetchOne(ROLE.ID)
            ?: error("Default role was not created.")
    select(PERMISSION.ID)
        .from(PERMISSION)
        .where(PERMISSION.PERMISSION_CODE.`in`(permissionCodes))
        .and(PERMISSION.STATUS.eq("ACTIVE"))
        .fetch(PERMISSION.ID)
        .forEach { permissionId ->
            val now = clock.instant().atOffset(ZoneOffset.UTC)
            insertInto(ROLE_PERMISSION)
                .set(ROLE_PERMISSION.ORGANISATION_ID, organisationId)
                .set(ROLE_PERMISSION.ROLE_ID, roleId)
                .set(ROLE_PERMISSION.PERMISSION_ID, permissionId)
                .set(ROLE_PERMISSION.GRANTED_AT, now)
                .set(ROLE_PERMISSION.GRANTED_BY, SystemActor.ID)
                .set(ROLE_PERMISSION.CREATED_AT, now)
                .set(ROLE_PERMISSION.CREATED_BY, SystemActor.ID)
                .set(ROLE_PERMISSION.UPDATED_AT, now)
                .set(ROLE_PERMISSION.UPDATED_BY, SystemActor.ID)
                .onConflict(
                    ROLE_PERMISSION.ORGANISATION_ID,
                    ROLE_PERMISSION.ROLE_ID,
                    ROLE_PERMISSION.PERMISSION_ID,
                ).doNothing()
                .execute()
        }
}

/** jOOQ adapter for organisation-bounded branch assignment persistence. */
@Component
class JooqBranchAssignmentStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : BranchAssignmentStore {
    override fun userExists(userId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(USER_ACCOUNT)
                .where(USER_ACCOUNT.ID.eq(userId)),
        )

    override fun membership(
        organisationId: UUID,
        userId: UUID,
    ): MembershipSnapshot? =
        dsl
            .select(
                USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS,
                USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE,
            ).from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisationId))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(userId))
            .fetchOne()
            ?.let {
                MembershipSnapshot(
                    MembershipLifecycleState.valueOf(
                        checkNotNull(it.value1()) { "membership_status is null" },
                    ),
                    MembershipType.valueOf(checkNotNull(it.value2()) { "membership_type is null" }),
                )
            }

    override fun assign(command: AssignUserToBranchCommand): BranchAssignmentWrite {
        activeAssignmentId(command)?.let { return BranchAssignmentWrite(it, changed = false) }
        val inactiveAssignmentId =
            dsl
                .select(USER_BRANCH_ASSIGNMENT.ID)
                .from(USER_BRANCH_ASSIGNMENT)
                .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(command.organisationId))
                .and(USER_BRANCH_ASSIGNMENT.USER_ID.eq(command.userId))
                .and(USER_BRANCH_ASSIGNMENT.BRANCH_ID.eq(command.branchId))
                .and(USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE.eq(command.assignmentType.name))
                .and(USER_BRANCH_ASSIGNMENT.STATUS.ne("ACTIVE"))
                .orderBy(USER_BRANCH_ASSIGNMENT.UPDATED_AT.desc())
                .limit(1)
                .fetchOne(USER_BRANCH_ASSIGNMENT.ID)
        if (inactiveAssignmentId != null) {
            dsl
                .update(USER_BRANCH_ASSIGNMENT)
                .set(USER_BRANCH_ASSIGNMENT.STATUS, "ACTIVE")
                .set(USER_BRANCH_ASSIGNMENT.REVOKED_AT, null as java.time.OffsetDateTime?)
                .set(USER_BRANCH_ASSIGNMENT.REVOKED_BY, null as UUID?)
                .set(USER_BRANCH_ASSIGNMENT.UPDATED_AT, clock.instant().atOffset(ZoneOffset.UTC))
                .set(USER_BRANCH_ASSIGNMENT.UPDATED_BY, command.assignedBy)
                .set(
                    USER_BRANCH_ASSIGNMENT.ROW_VERSION,
                    USER_BRANCH_ASSIGNMENT.ROW_VERSION.plus(1),
                ).where(USER_BRANCH_ASSIGNMENT.ID.eq(inactiveAssignmentId))
                .execute()
            return BranchAssignmentWrite(inactiveAssignmentId, changed = true)
        }
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        dsl
            .insertInto(USER_BRANCH_ASSIGNMENT)
            .set(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID, command.organisationId)
            .set(USER_BRANCH_ASSIGNMENT.USER_ID, command.userId)
            .set(USER_BRANCH_ASSIGNMENT.BRANCH_ID, command.branchId)
            .set(USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE, command.assignmentType.name)
            .set(USER_BRANCH_ASSIGNMENT.STATUS, "ACTIVE")
            .set(USER_BRANCH_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_BRANCH_ASSIGNMENT.ASSIGNED_BY, command.assignedBy)
            .set(USER_BRANCH_ASSIGNMENT.CREATED_AT, now)
            .set(USER_BRANCH_ASSIGNMENT.CREATED_BY, command.assignedBy)
            .set(USER_BRANCH_ASSIGNMENT.UPDATED_AT, now)
            .set(USER_BRANCH_ASSIGNMENT.UPDATED_BY, command.assignedBy)
            .returning(USER_BRANCH_ASSIGNMENT.ID)
            .fetchOne()
            ?.id
            ?.let { return BranchAssignmentWrite(it, changed = true) }
        error("Insert into user_branch_assignment returned no generated identifier.")
    }

    private fun activeAssignmentId(command: AssignUserToBranchCommand): UUID? =
        dsl
            .select(USER_BRANCH_ASSIGNMENT.ID)
            .from(USER_BRANCH_ASSIGNMENT)
            .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(command.organisationId))
            .and(USER_BRANCH_ASSIGNMENT.USER_ID.eq(command.userId))
            .and(USER_BRANCH_ASSIGNMENT.BRANCH_ID.eq(command.branchId))
            .and(USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE.eq(command.assignmentType.name))
            .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE"))
            .fetchOne(USER_BRANCH_ASSIGNMENT.ID)

    override fun findAssignment(
        organisationId: UUID,
        assignmentId: UUID,
    ): BranchAssignmentTarget? =
        dsl
            .select(
                USER_BRANCH_ASSIGNMENT.USER_ID,
                USER_BRANCH_ASSIGNMENT.BRANCH_ID,
                USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE,
            ).from(USER_BRANCH_ASSIGNMENT)
            .where(USER_BRANCH_ASSIGNMENT.ID.eq(assignmentId))
            .and(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
            .fetchOne { record ->
                BranchAssignmentTarget(
                    requireNotNull(record[USER_BRANCH_ASSIGNMENT.USER_ID]),
                    requireNotNull(record[USER_BRANCH_ASSIGNMENT.BRANCH_ID]),
                    BranchAssignmentType.valueOf(
                        requireNotNull(record[USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE]),
                    ),
                )
            }

    override fun activeAssignments(
        organisationId: UUID,
        userId: UUID,
    ): Int =
        dsl.fetchCount(
            USER_BRANCH_ASSIGNMENT,
            USER_BRANCH_ASSIGNMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(USER_BRANCH_ASSIGNMENT.USER_ID.eq(userId))
                .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE")),
        )

    override fun isActive(command: RevokeUserBranchAssignmentCommand): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(USER_BRANCH_ASSIGNMENT)
                .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(command.organisationId))
                .and(USER_BRANCH_ASSIGNMENT.USER_ID.eq(command.userId))
                .and(USER_BRANCH_ASSIGNMENT.BRANCH_ID.eq(command.branchId))
                .and(USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE.eq(command.assignmentType.name))
                .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE")),
        )

    override fun revoke(command: RevokeUserBranchAssignmentCommand): Boolean =
        dsl
            .update(USER_BRANCH_ASSIGNMENT)
            .set(USER_BRANCH_ASSIGNMENT.STATUS, "REVOKED")
            .set(USER_BRANCH_ASSIGNMENT.REVOKED_AT, clock.instant().atOffset(ZoneOffset.UTC))
            .set(USER_BRANCH_ASSIGNMENT.REVOKED_BY, command.revokedBy)
            .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(command.organisationId))
            .and(USER_BRANCH_ASSIGNMENT.USER_ID.eq(command.userId))
            .and(USER_BRANCH_ASSIGNMENT.BRANCH_ID.eq(command.branchId))
            .and(USER_BRANCH_ASSIGNMENT.ASSIGNMENT_TYPE.eq(command.assignmentType.name))
            .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE"))
            .execute() > 0
}

/** Adapter exposing controlled deprovisioning cleanup without widening the lifecycle store port. */
@Component
class JooqOrganisationAccessStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : OrganisationAccessStore {
    override fun countryCode(organisationId: UUID): String =
        requireNotNull(
            dsl
                .select(ORGANISATION.COUNTRY_CODE)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne(ORGANISATION.COUNTRY_CODE),
        ) { "Organisation was not found." }

    override fun branchesForDeprovisioning(organisationId: UUID): List<BranchLifecycleSnapshot> =
        dsl
            .select(BRANCH.ID, BRANCH.STATUS)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(
                BRANCH.STATUS.notIn(
                    BranchLifecycleState.CLOSED.name,
                    BranchLifecycleState.ARCHIVED.name,
                ),
            ).fetch { record ->
                BranchLifecycleSnapshot(
                    requireNotNull(record[BRANCH.ID]),
                    BranchLifecycleState.valueOf(requireNotNull(record[BRANCH.STATUS])),
                )
            }

    override fun membershipsForDeprovisioning(
        organisationId: UUID,
    ): List<MembershipLifecycleSnapshot> =
        dsl
            .select(
                USER_ORGANISATION_MEMBERSHIP.ID,
                USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS,
            ).from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisationId))
            .and(
                USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS.ne(
                    MembershipLifecycleState.REVOKED.name,
                ),
            ).fetch { record ->
                MembershipLifecycleSnapshot(
                    requireNotNull(record[USER_ORGANISATION_MEMBERSHIP.ID]),
                    MembershipLifecycleState.valueOf(
                        requireNotNull(record[USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS]),
                    ),
                )
            }

    override fun missingRequiredSetup(organisationId: UUID): Set<OrganisationSetupRequirement> =
        buildSet {
            if (!hasOperationalSettings(organisationId)) {
                add(OrganisationSetupRequirement.DEFAULT_SETTINGS)
            }
            if (!hasBusinessDate(organisationId)) add(OrganisationSetupRequirement.BUSINESS_DATE)
            if (headOfficeState(organisationId) != BranchLifecycleState.ACTIVE) {
                add(OrganisationSetupRequirement.ACTIVE_HEAD_OFFICE)
            }
            if (!hasDefaultReferenceSequences(organisationId)) {
                add(OrganisationSetupRequirement.REFERENCE_SEQUENCES)
            }
            if (!hasDefaultRolesAndPermissions(organisationId)) {
                add(OrganisationSetupRequirement.DEFAULT_ROLES_AND_PERMISSIONS)
            }
        }

    override fun revokeActiveAssignments(organisationId: UUID): List<DeprovisionedAssignment> {
        val branchAssignments =
            dsl
                .select(
                    USER_BRANCH_ASSIGNMENT.ID,
                    USER_BRANCH_ASSIGNMENT.BRANCH_ID,
                    USER_BRANCH_ASSIGNMENT.USER_ID,
                ).from(USER_BRANCH_ASSIGNMENT)
                .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
                .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE"))
                .fetch()
                .mapNotNull { it.toDeprovisionedAssignment("USER_BRANCH_ASSIGNMENT") }
        val roleAssignments =
            dsl
                .select(
                    USER_ROLE_ASSIGNMENT.ID,
                    USER_ROLE_ASSIGNMENT.BRANCH_ID,
                    USER_ROLE_ASSIGNMENT.USER_ID,
                ).from(USER_ROLE_ASSIGNMENT)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
                .and(USER_ROLE_ASSIGNMENT.STATUS.eq("ACTIVE"))
                .fetch()
                .mapNotNull { it.toDeprovisionedAssignment("USER_ROLE_ASSIGNMENT") }
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        dsl
            .update(USER_BRANCH_ASSIGNMENT)
            .set(USER_BRANCH_ASSIGNMENT.STATUS, "REVOKED")
            .set(USER_BRANCH_ASSIGNMENT.REVOKED_AT, now)
            .set(USER_BRANCH_ASSIGNMENT.REVOKED_BY, SystemActor.ID)
            .set(USER_BRANCH_ASSIGNMENT.UPDATED_AT, now)
            .set(USER_BRANCH_ASSIGNMENT.UPDATED_BY, SystemActor.ID)
            .set(USER_BRANCH_ASSIGNMENT.ROW_VERSION, USER_BRANCH_ASSIGNMENT.ROW_VERSION.plus(1))
            .where(USER_BRANCH_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
            .and(USER_BRANCH_ASSIGNMENT.STATUS.eq("ACTIVE"))
            .execute()
        dsl
            .update(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.STATUS, "REVOKED")
            .set(USER_ROLE_ASSIGNMENT.REVOKED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.REVOKED_BY, SystemActor.ID)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_BY, SystemActor.ID)
            .set(USER_ROLE_ASSIGNMENT.ROW_VERSION, USER_ROLE_ASSIGNMENT.ROW_VERSION.plus(1))
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
            .and(USER_ROLE_ASSIGNMENT.STATUS.eq("ACTIVE"))
            .execute()
        return branchAssignments + roleAssignments
    }

    private fun hasOperationalSettings(organisationId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(ORGANISATION_SETTING)
                .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisationId))
                .and(ORGANISATION_SETTING.SETTING_KEY.eq("settings.operational")),
        )

    private fun hasBusinessDate(organisationId: UUID): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId)),
        )

    private fun headOfficeState(organisationId: UUID): BranchLifecycleState? =
        dsl
            .select(BRANCH.STATUS)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.BRANCH_CODE.eq(OrganisationBootstrapDefaults.HEAD_OFFICE_CODE))
            .fetchOne(BRANCH.STATUS)
            ?.let(BranchLifecycleState::valueOf)

    private fun hasDefaultReferenceSequences(organisationId: UUID): Boolean =
        dsl
            .selectCount()
            .from(REFERENCE_SEQUENCE)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
            .and(
                REFERENCE_SEQUENCE.SEQUENCE_CODE
                    .`in`(OrganisationBootstrapDefaults.REQUIRED_SEQUENCE_CODES),
            ).fetchOne(0, Int::class.java) ==
            OrganisationBootstrapDefaults.REQUIRED_SEQUENCE_CODES.size

    private fun hasDefaultRolesAndPermissions(organisationId: UUID): Boolean =
        dsl.defaultRoleBundles().all { (roleCode, permissionCodes) ->
            val roleId =
                dsl
                    .select(ROLE.ID)
                    .from(ROLE)
                    .where(ROLE.ORGANISATION_ID.eq(organisationId))
                    .and(ROLE.ROLE_CODE.eq(roleCode))
                    .and(ROLE.STATUS.eq("ACTIVE"))
                    .fetchOne(ROLE.ID)
                    ?: return@all false
            dsl
                .selectCount()
                .from(ROLE_PERMISSION)
                .join(PERMISSION)
                .on(ROLE_PERMISSION.PERMISSION_ID.eq(PERMISSION.ID))
                .where(ROLE_PERMISSION.ORGANISATION_ID.eq(organisationId))
                .and(ROLE_PERMISSION.ROLE_ID.eq(roleId))
                .and(PERMISSION.PERMISSION_CODE.`in`(permissionCodes))
                .and(PERMISSION.STATUS.eq("ACTIVE"))
                .fetchOne(0, Int::class.java) == permissionCodes.size
        }
}

/** Adapter exposing bounded organisation administration queries. */
@Component
class JooqOrganisationQueryStore(
    private val store: JooqOrganisationBranchProvisioningStore,
) : OrganisationQueryStore {
    override fun findByCode(tenantCode: String): OrganisationSummary? = store.findByCode(tenantCode)

    override fun list(filter: OrganisationListFilter): OrganisationPage = store.list(filter)
}

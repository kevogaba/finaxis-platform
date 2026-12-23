package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.TransitionEvent
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.LifecycleAggregate
import com.finaxis.platform.lifecycle.domain.MembershipLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleTransition
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import com.finaxis.platform.lifecycle.domain.TimeZoneRule
import com.finaxis.platform.lifecycle.domain.UserLifecycleState
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.springframework.dao.DuplicateKeyException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LargeClass")
class OrganisationBranchProvisioningServiceTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecyclePersistence = LifecycleFake()
    private val events = EventCapture()
    private val audits = AuditCapture()
    private val transitionLogs = TransitionLogCapture()
    private val lifecycle =
        FoundationLifecycleService(
            TransitionExecutor(clock, transitionLogs, events),
            lifecyclePersistence,
            lifecyclePersistence,
            lifecyclePersistence,
            AuditService(audits, clock),
        )
    private val store = ProvisioningFake(lifecyclePersistence)
    private val adminBootstrapStore = FakeInitialAdministratorBootstrapStore()
    private val bootstrapService = mock(InitialAdministratorBootstrapService::class.java)
    private val permissionGuard = mock(PermissionGuard::class.java)
    private val organisations =
        OrganisationProvisioningService(
            lifecycle,
            store,
            store,
            store,
            store,
            AuditService(audits, clock),
            adminBootstrapStore,
            bootstrapService,
            permissionGuard,
            clock,
            tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true },
            bindings = mock(TenantRegulatoryBindings::class.java),
            configurationChanges = CapturedConfigurationChanges(),
        )
    private val branches =
        BranchProvisioningService(
            lifecycle,
            store,
            store,
            AuditService(audits, clock),
            events,
            permissionGuard,
            allControlsOn(),
        )

    @Test
    fun `a branch with no zone takes the tenant default, else the organisation's`() {
        val organisationId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE

        val unset = branches.createDraft(branchCommand(organisationId, timezone = null)).branchId
        assertEquals(ORGANISATION_TIMEZONE, store.branchTimezones[organisationId to unset])

        store.defaultTimezoneSettings[organisationId] = "Africa/Kampala"
        val defaulted =
            branches.createDraft(branchCommand(organisationId, timezone = null)).branchId
        assertEquals("Africa/Kampala", store.branchTimezones[organisationId to defaulted])

        val named =
            branches.createDraft(branchCommand(organisationId, timezone = "Europe/London")).branchId
        assertEquals(
            "Europe/London",
            store.branchTimezones[organisationId to named],
            "a zone the request names wins over the tenant default",
        )
    }

    @Test
    fun `a branch create naming an invalid or offset time zone is refused before any write`() {
        val organisationId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE

        listOf("Mars/Olympus", "+03:00", "UTC+3", "africa/nairobi").forEach { zone ->
            val error =
                assertFailsWith<InvalidOperationException>(zone) {
                    branches.createDraft(branchCommand(organisationId, timezone = zone))
                }
            assertEquals(TimeZoneRule.SAFE_DETAIL, error.safeDetail)
        }
        assertTrue(store.branchCreators.keys.none { it.first == organisationId })
    }

    @Test
    fun `an organisation draft naming an offset time zone is refused`() {
        val error =
            assertFailsWith<InvalidOperationException> {
                organisations.createDraft(
                    CreateOrganisationDraftCommand(
                        packCode = TestRegulatoryPacks.KENYA,
                        tenantCode = "offset",
                        displayName = "Offset SACCO",
                        legalName = "Offset SACCO Limited",
                        registrationNumber = "C-276",
                        countryCode = "KE",
                        baseCurrencyCode = "KES",
                        timezone = "+03:00",
                        requestedBy = uuidV7(),
                    ),
                )
            }
        assertEquals(TimeZoneRule.SAFE_DETAIL, error.safeDetail)
    }

    private fun branchCommand(
        organisationId: UUID,
        timezone: String?,
    ) = CreateBranchCommand(
        organisationId = organisationId,
        branchCode = "BR-${uuidV7().toString().takeLast(6).uppercase()}",
        branchName = "Zone Branch",
        branchType = "OPERATIONAL",
        timezone = timezone,
        requestedBy = uuidV7(),
    )

    @Test
    fun `creates organisation draft with requested settings and leaves the business date unset`() {
        val result =
            organisations.createDraft(
                CreateOrganisationDraftCommand(
                    packCode = TestRegulatoryPacks.KENYA,
                    tenantCode = "acme",
                    displayName = "Acme SACCO",
                    legalName = "Acme SACCO Limited",
                    registrationNumber = "C-100",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    initialSettings =
                        mapOf("base_currency" to " kes ", "default_timezone" to "Africa/Nairobi"),
                    requestedBy = uuidV7(),
                ),
            )

        assertEquals(OrganisationLifecycleState.DRAFT, result.status)
        assertNull(
            store.businessDates[result.organisationId],
            "no date is stored unless the caller names one: approval derives it from the timezone",
        )
        val stored = store.settings.getValue(result.organisationId)
        assertNull(
            stored["base_currency"],
            "the organisation's base_currency_code carries the base currency, so no setting row " +
                "is stored for it",
        )
        val timezone = stored.getValue("default_timezone")
        assertEquals("Africa/Nairobi", timezone.value)
        assertEquals(
            TenantSettingValueType.TIMEZONE.name,
            timezone.valueType,
            "provisioning must persist the catalog's declared value type, not a hard-coded STRING",
        )
        assertEquals(false, timezone.sensitive)
        assertEquals("organisation.create_draft", audits.events.single().action)
    }

    @Test
    fun `classifies the common system actor as system when creating an organisation draft`() {
        val result =
            organisations.createDraft(
                CreateOrganisationDraftCommand(
                    packCode = TestRegulatoryPacks.KENYA,
                    tenantCode = "system-acme",
                    displayName = "System Acme SACCO",
                    legalName = "System Acme SACCO Limited",
                    registrationNumber = "C-101",
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    requestedBy = SystemActor.ID,
                ),
            )

        val audit = audits.events.single()
        assertEquals(result.organisationId.toString(), audit.tenantId)
        assertEquals("organisation.create_draft", audit.action)
        assertEquals("SYSTEM", audit.actorType)
        assertEquals(SystemActor.ID.toString(), audit.actorId)
    }

    @Test
    fun `submitting organisation emits durable approval request after metadata validation`() {
        val organisationId = activeDraft()

        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = uuidV7()),
        )

        assertEquals(
            OrganisationLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertEquals(
            "finaxis.lifecycle.organisation.approval-requested",
            (events.events.single() as ExternalizedTransitionEvent).target,
        )
        assertEquals(
            OrganisationLifecycleTransition.SUBMIT.name,
            (events.events.single() as ExternalizedTransitionEvent).transition,
        )
    }

    @Test
    fun `approving organisation creates mandatory local setup before activation`() {
        val organisationId = activeDraft()
        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = uuidV7()),
        )

        organisations.approveProvisioning(
            ApproveOrganisationProvisioningCommand(organisationId, actorId = uuidV7()),
        )

        assertEquals(
            OrganisationLifecycleState.ACTIVE,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertTrue(store.headOffices.contains(organisationId))
        assertTrue(store.referenceSequences.contains(organisationId))
        assertTrue(store.defaultRoles.contains(organisationId))
        assertTrue(
            audits.events.any {
                it.action == "branch.create_draft" &&
                    it.actorType == "SYSTEM" &&
                    it.resourceType == "BRANCH" &&
                    it.metadata["bootstrap"] == "true"
            },
        )
        assertTrue(
            events.events.any {
                (it as? ExternalizedTransitionEvent)?.target ==
                    "finaxis.lifecycle.organisation.activated"
            },
        )
        assertEquals(
            OrganisationLifecycleTransition.ACTIVATE.name,
            (events.events.last() as ExternalizedTransitionEvent).transition,
        )
    }

    @Test
    fun `approval is refused when the approver is the draft's initial administrator`() {
        val organisationId = activeDraft()
        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = uuidV7()),
        )
        val approver = uuidV7()
        adminBootstrapStore.existingAdministrators[organisationId] = approver
        events.events.clear()

        val error =
            assertFailsWith<ForbiddenOperationException> {
                organisations.approveProvisioning(
                    ApproveOrganisationProvisioningCommand(organisationId, actorId = approver),
                )
            }

        assertEquals(LifecycleErrorCodes.APPROVER_IS_INITIAL_ADMINISTRATOR, error.code)
        assertEquals(
            OrganisationLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertTrue(events.events.isEmpty())
        assertTrue(!store.headOffices.contains(organisationId))
        // The refusal is audited like the tenant's other maker-checker refusals (#156).
        val denied = audits.events.single { it.outcome == AuditOutcome.DENIED }
        assertEquals(LifecycleErrorCodes.APPROVER_IS_INITIAL_ADMINISTRATOR, denied.reason)
        assertEquals(AuditSeverity.HIGH, denied.severity)
        assertEquals(approver.toString(), denied.actorId)
        assertEquals(organisationId.toString(), denied.resourceId)
    }

    @Test
    fun `approval proceeds when the initial administrator is another or no account`() {
        val withOther = activeDraft()
        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(withOther, actorId = uuidV7()),
        )
        adminBootstrapStore.existingAdministrators[withOther] = uuidV7()
        val withNone = activeDraft()
        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(withNone, actorId = uuidV7()),
        )

        listOf(withOther, withNone).forEach {
            organisations.approveProvisioning(
                ApproveOrganisationProvisioningCommand(it, actorId = uuidV7()),
            )
            assertEquals(
                OrganisationLifecycleState.ACTIVE,
                lifecyclePersistence.organisations.getValue(it).state,
            )
        }
    }

    @Test
    fun `rejecting an organisation publishes the external rejected lifecycle event`() {
        val organisationId = activeDraft()
        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = uuidV7()),
        )
        events.events.clear()

        organisations.rejectProvisioning(
            RejectOrganisationProvisioningCommand(
                organisationId,
                req("Registration validation failed"),
                actorId = uuidV7(),
            ),
        )

        assertEquals(
            OrganisationLifecycleState.REJECTED,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertEquals("Registration validation failed", transitionLogs.logs.last().reason)
        assertExternalizedTarget("finaxis.lifecycle.organisation.rejected")
    }

    @Test
    fun `suspending and reactivating an organisation publish their external lifecycle events`() {
        val organisationId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.completeSetup(organisationId)

        organisations.suspend(
            SuspendOrganisationCommand(organisationId, req("Regulatory review"), uuidV7()),
        )

        assertEquals(
            OrganisationLifecycleState.SUSPENDED,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertEquals("Regulatory review", transitionLogs.logs.last().reason)
        assertExternalizedTarget("finaxis.lifecycle.organisation.suspended")

        events.events.clear()
        organisations.reactivate(
            ReactivateOrganisationCommand(organisationId, opt("Review complete"), uuidV7()),
        )

        assertEquals(
            OrganisationLifecycleState.ACTIVE,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertExternalizedTarget("finaxis.lifecycle.organisation.reactivated")
    }

    @Test
    fun `activate branch rejects maker activating their own branch draft`() {
        val organisationId = uuidV7()
        val makerId = uuidV7()
        val checkerId = uuidV7()

        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")

        val branchId =
            branches
                .createDraft(
                    CreateBranchCommand(
                        organisationId = organisationId,
                        branchCode = "BR-TEST",
                        branchName = "Test Branch",
                        branchType = "OPERATIONAL",
                        timezone = "UTC",
                        requestedBy = makerId,
                    ),
                ).branchId

        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.PENDING_APPROVAL, "BRANCH")
        store.branchStates[organisationId to branchId] = BranchLifecycleState.PENDING_APPROVAL

        // Maker cannot activate
        assertFailsWith<ForbiddenOperationException> {
            branches.activate(
                ActivateBranchCommand(
                    organisationId = organisationId,
                    branchId = branchId,
                    actorId = makerId,
                    requestId = uuidV7(),
                ),
            )
        }

        // Distinct checker can activate
        branches.activate(
            ActivateBranchCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = checkerId,
                requestId = uuidV7(),
            ),
        )
        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
        verify(permissionGuard).requireBranchPermission(
            checkerId,
            organisationId,
            branchId,
            "branch.approve",
        )
        verify(permissionGuard, never())
            .requireBranchPermission(any(), any(), any(), eq("branch.activate"))
    }

    @Test
    fun `reactivation rejects every missing mandatory setup prerequisite`() {
        OrganisationSetupRequirement.entries.forEach { missing ->
            val organisationId = uuidV7()
            lifecyclePersistence.organisations[organisationId] =
                aggregate(organisationId, OrganisationLifecycleState.SUSPENDED, "ORGANISATION")
            store.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED
            store.completeSetup(organisationId)
            store.missingSetup += missing

            assertFailsWith<ConflictException> {
                organisations.reactivate(
                    ReactivateOrganisationCommand(organisationId, actorId = uuidV7()),
                )
            }
            store.missingSetup -= missing
        }
    }

    @Test
    fun `lists organisations with status country date and pagination filters`() {
        val filter =
            OrganisationListFilter(
                status = OrganisationLifecycleState.ACTIVE,
                countryCode = "KE",
                createdFrom = Instant.parse("2026-07-01T00:00:00Z"),
                createdTo = Instant.parse("2026-07-31T23:59:59Z"),
                page = 1,
                size = 10,
            )
        val expected =
            OrganisationPage(
                listOf(
                    OrganisationSummary(
                        uuidV7(),
                        "KE-ONE",
                        "Kenya One",
                        "KE",
                        OrganisationLifecycleState.ACTIVE,
                        Instant.parse("2026-07-14T10:00:00Z"),
                    ),
                ),
                11,
            )
        store.listResult = expected

        assertEquals(expected, organisations.list(filter))
        assertEquals(filter, store.lastListFilter)
    }

    @Test
    fun `deprovisioning revokes access and retains organisation metadata`() {
        val organisationId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE

        organisations.deprovision(
            DeprovisionOrganisationCommand(organisationId, req("contract ended"), uuidV7()),
        )

        assertEquals(
            OrganisationLifecycleState.DEPROVISIONED,
            lifecyclePersistence.organisations.getValue(organisationId).state,
        )
        assertEquals("contract ended", transitionLogs.logs.last().reason)
        assertTrue(store.revokedAssignments.isEmpty())
    }

    @Test
    fun `a deprovisioning revocation is about the user whose assignment it ends`() {
        val organisationId = uuidV7()
        val firstUser = uuidV7()
        val secondUser = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.revokedAssignments +=
            listOf(
                DeprovisionedAssignment(uuidV7(), "USER_BRANCH_ASSIGNMENT", null, firstUser),
                DeprovisionedAssignment(uuidV7(), "USER_ROLE_ASSIGNMENT", null, secondUser),
            )

        val administrator = uuidV7()
        organisations.deprovision(
            DeprovisionOrganisationCommand(organisationId, req("contract ended"), administrator),
        )

        val revocations =
            audits.events.filter {
                it.action ==
                    "organisation.deprovision_assignment_revoked"
            }
        assertEquals(
            listOf(firstUser.toString(), secondUser.toString()),
            revocations.map { it.subjectUserId },
        )
        // The row is about the organisation's assignment, so its resource is the organisation.
        assertEquals(setOf("ORGANISATION"), revocations.map { it.resourceType }.toSet())
        // The administrator who deprovisioned acted, not the platform's system actor (#184), and
        // ending access is HIGH by the severity policy.
        assertEquals(setOf(administrator.toString()), revocations.map { it.actorId }.toSet())
        assertEquals(setOf(AuditSeverity.HIGH), revocations.map { it.severity }.toSet())
    }

    @Test
    fun `branch assignment rejects an inactive organisation and protects ordinary membership`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE

        assertFailsWith<ConflictException> {
            branches.assignUser(
                AssignUserToBranchCommand(
                    organisationId,
                    userId,
                    branchId,
                    BranchAssignmentType.OPERATE,
                    uuidV7(),
                ),
            )
        }

        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)
        branches.assignUser(
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.OPERATE,
                uuidV7(),
            ),
        )

        assertFailsWith<ConflictException> {
            branches.revokeUserAssignment(
                RevokeUserBranchAssignmentCommand(
                    organisationId,
                    userId,
                    branchId,
                    BranchAssignmentType.OPERATE,
                    uuidV7(),
                ),
            )
        }
    }

    @Test
    fun `assigning yourself to a branch needs user assign self`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val self = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to self] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)
        doThrow(MissingPermissionException("user.assign_self"))
            .whenever(permissionGuard)
            .requireTenantPermission(self, organisationId, "user.assign_self")

        assertFailsWith<MissingPermissionException> {
            branches.assignUser(
                AssignUserToBranchCommand(
                    organisationId,
                    self,
                    branchId,
                    BranchAssignmentType.OPERATE,
                    self,
                ),
            )
        }

        assertEquals(0, store.assignmentCount(organisationId, self))
    }

    /**
     * Before the organisation and membership lookups: neither is seeded, so either read first would
     * answer 409 instead. The branch exists, because the route check confirms that first (#342).
     */
    @Test
    fun `assigning yourself to a branch is refused before the membership lookups`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val self = uuidV7()
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        doThrow(MissingPermissionException("user.assign_self"))
            .whenever(permissionGuard)
            .requireTenantPermission(self, organisationId, "user.assign_self")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                branches.assignUser(
                    AssignUserToBranchCommand(
                        organisationId,
                        self,
                        branchId,
                        BranchAssignmentType.OPERATE,
                        self,
                    ),
                )
            }

        assertEquals("user.assign_self", refusal.permissionCode)
    }

    @Test
    fun `assigning someone else to a branch never asks for user assign self`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)

        branches.assignUser(
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.OPERATE,
                uuidV7(),
            ),
        )

        assertEquals(1, store.assignmentCount(organisationId, userId))
        verify(permissionGuard, never())
            .requireTenantPermission(any(), any(), eq("user.assign_self"))
    }

    @Test
    fun `branch assignment rejects an inactive branch`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.SUSPENDED
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)

        assertFailsWith<ConflictException> {
            branches.assignUser(
                AssignUserToBranchCommand(
                    organisationId,
                    userId,
                    branchId,
                    BranchAssignmentType.OPERATE,
                    uuidV7(),
                ),
            )
        }

        assertEquals(0, store.assignmentCount(organisationId, userId))
    }

    @Test
    fun `branch assignment is idempotent and cannot cross organisation boundaries`() {
        val organisationId = uuidV7()
        val otherOrganisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.organisationStates[otherOrganisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[otherOrganisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)

        assertFailsWith<ResourceNotFoundException> {
            branches.assignUser(
                AssignUserToBranchCommand(
                    organisationId,
                    userId,
                    branchId,
                    BranchAssignmentType.VIEW,
                    uuidV7(),
                ),
            )
        }

        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        val command =
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.VIEW,
                uuidV7(),
            )
        branches.assignUser(command)
        branches.assignUser(command)

        assertEquals(1, store.assignmentCount(organisationId, userId))
        assertEquals(1, events.events.size)
        assertEquals(1, audits.events.count { it.action == "branch.assign_user" })
        // The user assigned is the subject; the administrator who assigned them is the actor.
        val assigned = audits.events.single { it.action == "branch.assign_user" }
        assertEquals(userId.toString(), assigned.subjectUserId)
        assertEquals(command.assignedBy.toString(), assigned.actorId)
        // Granting access takes the policy's MEDIUM, not a blanket INFO (#184).
        assertEquals(AuditSeverity.MEDIUM, assigned.severity)
        assertTrue(
            events.events.all {
                (it as? ExternalizedTransitionEvent)?.target ==
                    "finaxis.lifecycle.branch.user-assigned"
            },
        )
    }

    @Test
    fun `repeating a completed assignment revocation emits no duplicate audit or outbox event`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.AUDITOR)
        val assignment =
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.VIEW,
                uuidV7(),
            )
        branches.assignUser(assignment)
        events.events.clear()
        val revocation =
            RevokeUserBranchAssignmentCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.VIEW,
                uuidV7(),
            )

        branches.revokeUserAssignment(revocation)
        branches.revokeUserAssignment(revocation)

        assertEquals(1, events.events.size)
        assertEquals(1, audits.events.count { it.action == "branch.revoke_user" })
        assertEquals(
            userId.toString(),
            audits.events.single { it.action == "branch.revoke_user" }.subjectUserId,
        )
        // Ending access is HIGH by the policy (#184).
        assertEquals(
            AuditSeverity.HIGH,
            audits.events.single { it.action == "branch.revoke_user" }.severity,
        )
    }

    @Test
    fun `assigning a user returns the id of the active assignment it wrote or found`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)
        val command =
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.OPERATE,
                uuidV7(),
            )

        val written = branches.assignUser(command)
        val found = branches.assignUser(command)

        assertEquals(written, found)
        assertEquals(written, store.assignmentIds.values.single())
        assertEquals(1, store.assignmentCount(organisationId, userId))
    }

    @Test
    fun `revoking an assignment by id is refused before the row is read when nothing is granted`() {
        val organisationId = uuidV7()
        val revoker = uuidV7()
        val assignmentId = store.activeAssignmentOn(organisationId, uuidV7())
        doThrow(MissingPermissionException("branch_assignment.view"))
            .whenever(permissionGuard)
            .mutationBranchVisibility(revoker, organisationId, "user.revoke_branch")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                branches.revokeAssignment(
                    RevokeBranchAssignmentCommand(organisationId, assignmentId, revoker),
                )
            }

        assertEquals("branch_assignment.view", refusal.permissionCode)
        assertEquals(0, store.assignmentLookups)
        assertTrue(audits.events.isEmpty())
        assertEquals(1, store.assignments.size)
    }

    @Test
    fun `a branch scoped revoker gets one identical refusal for an unknown and a foreign row`() {
        val organisationId = uuidV7()
        val revoker = uuidV7()
        val ownBranch = uuidV7()
        val foreignBranch = uuidV7()
        val foreign = store.activeAssignmentOn(organisationId, foreignBranch)
        val own = store.activeAssignmentOn(organisationId, ownBranch)
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to ownBranch] = BranchLifecycleState.ACTIVE
        whenever(
            permissionGuard.mutationBranchVisibility(revoker, organisationId, "user.revoke_branch"),
        ).thenReturn(BranchVisibility.Branches(setOf(ownBranch)))

        val refusals =
            listOf(foreign, uuidV7()).map { assignmentId ->
                assertFailsWith<MissingPermissionException> {
                    branches.revokeAssignment(
                        RevokeBranchAssignmentCommand(organisationId, assignmentId, revoker),
                    )
                }
            }

        assertEquals("Missing permission: user.revoke_branch.", refusals[0].safeDetail)
        assertEquals(refusals[0].safeDetail, refusals[1].safeDetail)
        assertEquals(refusals[0].code, refusals[1].code)
        assertEquals(2, store.assignments.size)
        assertTrue(audits.events.isEmpty())

        branches.revokeAssignment(RevokeBranchAssignmentCommand(organisationId, own, revoker))
        assertEquals(1, store.assignments.size)
        verify(permissionGuard)
            .requireBranchPermission(revoker, organisationId, ownBranch, "user.revoke_branch")
    }

    @Test
    fun `a tenant wide revoker keeps the 404 for an unknown assignment id`() {
        val organisationId = uuidV7()
        val revoker = uuidV7()
        val branchId = uuidV7()
        val known = store.activeAssignmentOn(organisationId, branchId)
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        whenever(
            permissionGuard.mutationBranchVisibility(revoker, organisationId, "user.revoke_branch"),
        ).thenReturn(BranchVisibility.AllBranches)

        assertFailsWith<ResourceNotFoundException> {
            branches.revokeAssignment(
                RevokeBranchAssignmentCommand(organisationId, uuidV7(), revoker),
            )
        }
        assertEquals(1, store.assignments.size)

        branches.revokeAssignment(RevokeBranchAssignmentCommand(organisationId, known, revoker))
        assertEquals(0, store.assignments.size)
    }

    @Test
    fun `branch lifecycle emits externalized events for each operational transition`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE

        branches.submitForApproval(
            SubmitBranchForApprovalCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = uuidV7(),
                requestId = uuidV7(),
            ),
        )
        assertExternalizedTarget("finaxis.lifecycle.branch.approval-requested")
        assertTrue(audits.events.none { it.action == "branch.submit_as_platform_checker" })

        events.events.clear()
        branches.activate(
            ActivateBranchCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = uuidV7(),
                requestId = uuidV7(),
            ),
        )
        assertExternalizedTarget("finaxis.lifecycle.branch.activated")

        events.events.clear()
        branches.suspend(
            SuspendBranchCommand(organisationId, branchId, req("Maintenance"), uuidV7()),
        )
        assertExternalizedTarget("finaxis.lifecycle.branch.suspended")

        events.events.clear()
        branches.reactivate(
            ReactivateBranchCommand(
                organisationId,
                branchId,
                opt("Maintenance done"),
                uuidV7(),
            ),
        )
        assertExternalizedTarget("finaxis.lifecycle.branch.reactivated")

        events.events.clear()
        branches.close(
            CloseBranchCommand(organisationId, branchId, req("Branch consolidation"), uuidV7()),
        )
        assertExternalizedTarget("finaxis.lifecycle.branch.closed")
        assertEquals("Branch consolidation", transitionLogs.logs.last().reason)
    }

    @Test
    fun `closing a branch rejects active child branches`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.ACTIVE, "BRANCH")
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        lifecyclePersistence.branchesWithActiveChildren += organisationId to branchId

        assertFailsWith<ConflictException> {
            branches.close(
                CloseBranchCommand(organisationId, branchId, req("Consolidation"), uuidV7()),
            )
        }
    }

    @Test
    fun `a base currency the ledger cannot post in is refused when creating a draft`() {
        // ZZZ satisfies the old [A-Z]{3} regex and the column's CHECK constraint, so the draft
        // validated and the tenant activated - and could then never post, because the column is
        // the functional currency of every journal line.
        listOf("ZZZ", "XXY", "kes", "KE").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    organisations.createDraft(createDraftCommand(baseCurrencyCode = code))
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }
    }

    @Test
    fun `a currency with no minor unit is refused when creating a draft`() {
        // XXX ("no currency") and the metals ARE known to the JDK, so a bare ISO membership check
        // would admit them, and they carry defaultFractionDigits -1: MoneyPolicy.requireSettled
        // then refuses every ordinary amount in them. Same trap as ZZZ, so same answer.
        listOf("XXX", "XAU", "XPD").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    organisations.createDraft(createDraftCommand(baseCurrencyCode = code))
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }
    }

    @Test
    fun `real settlement currencies are accepted when creating a draft`() {
        // JPY is zero-decimal: a minor unit of zero digits is still a minor unit.
        listOf("KES", "USD", "JPY").forEach { code ->
            val result =
                organisations.createDraft(
                    createDraftCommand(tenantCode = "acme-$code", baseCurrencyCode = code),
                )
            assertEquals(OrganisationLifecycleState.DRAFT, result.status)
        }
    }

    @Test
    fun `a base currency the ledger cannot post in is refused when amending a draft`() {
        val organisationId = activeDraft()
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT

        listOf("ZZZ", "XXX", "XAU").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    organisations.amendDraft(
                        amendDraftCommand(organisationId, baseCurrencyCode = code),
                    )
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }

        organisations.amendDraft(amendDraftCommand(organisationId, baseCurrencyCode = "USD"))
    }

    @Test
    fun `creating a draft with a tenant code already in use is a 409 and writes nothing`() {
        organisations.createDraft(
            createDraftCommand(tenantCode = "taken", baseCurrencyCode = "KES"),
        )
        val audited = audits.events.size

        val failure =
            assertFailsWith<ConflictException> {
                organisations.createDraft(
                    createDraftCommand(tenantCode = "taken", baseCurrencyCode = "KES"),
                )
            }

        assertEquals("conflict", failure.code)
        assertEquals("A tenant with that tenant code already exists.", failure.safeDetail)
        assertEquals(1, store.tenantCodes.size)
        assertEquals(audited, audits.events.size)
    }

    @Test
    fun `a draft created in a lost race at the unique index is the same 409`() {
        // The pre-check is a courtesy; two concurrent creates both pass it and one hits
        // uq_organisation_tenant_code.
        store.duplicateOnWrite = true

        val failure =
            assertFailsWith<ConflictException> {
                organisations.createDraft(
                    createDraftCommand(tenantCode = "raced", baseCurrencyCode = "KES"),
                )
            }

        assertEquals("A tenant with that tenant code already exists.", failure.safeDetail)
        assertIs<DuplicateKeyException>(failure.cause)
        assertTrue(store.tenantCodes.isEmpty())
    }

    @Test
    fun `amending a draft to a tenant code held by another tenant is a 409`() {
        val other =
            organisations.createDraft(
                createDraftCommand(tenantCode = "other", baseCurrencyCode = "KES"),
            )
        val own =
            organisations.createDraft(
                createDraftCommand(tenantCode = "mine", baseCurrencyCode = "KES"),
            )
        store.organisationStates[own.organisationId] = OrganisationLifecycleState.DRAFT
        adminBootstrapStore.createDraft(own.organisationId, amendAdmin(), uuidV7())

        val failure =
            assertFailsWith<ConflictException> {
                organisations.amendDraft(
                    amendDraftCommand(own.organisationId, "KES").copy(tenantCode = "other"),
                )
            }

        assertEquals("A tenant with that tenant code already exists.", failure.safeDetail)
        assertEquals("mine", store.tenantCodes.getValue(own.organisationId))
        assertEquals("other", store.tenantCodes.getValue(other.organisationId))
        // Keeping its own code is not a clash.
        organisations.amendDraft(
            amendDraftCommand(own.organisationId, "KES").copy(tenantCode = "mine"),
        )
    }

    @Test
    fun `an amend lost in a race at the unique index is the same 409`() {
        val own =
            organisations.createDraft(
                createDraftCommand(tenantCode = "mine", baseCurrencyCode = "KES"),
            )
        store.organisationStates[own.organisationId] = OrganisationLifecycleState.DRAFT
        adminBootstrapStore.createDraft(own.organisationId, amendAdmin(), uuidV7())
        store.duplicateOnWrite = true

        val failure =
            assertFailsWith<ConflictException> {
                organisations.amendDraft(
                    amendDraftCommand(own.organisationId, "KES").copy(tenantCode = "raced"),
                )
            }

        assertEquals("A tenant with that tenant code already exists.", failure.safeDetail)
        assertIs<DuplicateKeyException>(failure.cause)
    }

    @Test
    fun `an amend carrying initial settings is refused and writes nothing`() {
        val organisationId = activeDraft()
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT
        val administratorBefore = adminBootstrapStore.records.getValue(organisationId)
        val auditedBefore = audits.events.size

        val failure =
            assertFailsWith<InvalidOperationException> {
                organisations.amendDraft(
                    amendDraftCommand(organisationId, "KES").copy(
                        initialSettings = mapOf("audit_retention_days" to "30"),
                    ),
                )
            }

        assertEquals("invalid_operation", failure.code)
        assertTrue(failure.safeDetail.contains("initial_settings"))
        assertEquals(administratorBefore, adminBootstrapStore.records.getValue(organisationId))
        assertEquals(auditedBefore, audits.events.size)
    }

    @Test
    fun `an amend carrying a business date sets it`() {
        val organisationId = activeDraft()
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT

        organisations.amendDraft(
            amendDraftCommand(organisationId, "KES").copy(
                businessDate = LocalDate.of(2026, 7, 20),
            ),
        )

        assertEquals(LocalDate.of(2026, 7, 20), store.businessDates.getValue(organisationId))
    }

    @Test
    fun `an amend without a business date leaves the stored one alone`() {
        val organisationId = activeDraft()
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT

        organisations.amendDraft(amendDraftCommand(organisationId, "KES"))

        assertEquals(LocalDate.of(2026, 7, 14), store.businessDates.getValue(organisationId))
    }

    @Test
    fun `an amend without an administrator leaves the stored administrator draft unchanged`() {
        val organisationId = activeDraft()
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT
        val administratorBefore = adminBootstrapStore.records.getValue(organisationId)

        organisations.amendDraft(amendDraftCommand(organisationId, "KES").copy(admin = null))

        assertEquals(administratorBefore, adminBootstrapStore.records.getValue(organisationId))
    }

    private fun amendAdmin() =
        InitialAdministratorDraft(
            email = "admin@test.com",
            username = "admin",
            displayName = "Admin",
            phoneE164 = null,
            sendApplicationInvite = false,
        )

    private fun createDraftCommand(
        tenantCode: String = "acme-currency",
        baseCurrencyCode: String,
    ): CreateOrganisationDraftCommand =
        CreateOrganisationDraftCommand(
            packCode = TestRegulatoryPacks.KENYA,
            tenantCode = tenantCode,
            displayName = "Acme SACCO",
            legalName = "Acme SACCO Limited",
            registrationNumber = "C-200",
            countryCode = "KE",
            baseCurrencyCode = baseCurrencyCode,
            timezone = "Africa/Nairobi",
            requestedBy = uuidV7(),
        )

    private fun amendDraftCommand(
        organisationId: UUID,
        baseCurrencyCode: String,
    ): AmendOrganisationDraftCommand =
        AmendOrganisationDraftCommand(
            packCode = null,
            organisationId = organisationId,
            tenantCode = "acme-currency",
            displayName = "Acme SACCO",
            changesLegalName = true,
            legalName = "Acme SACCO Limited",
            changesRegistrationNumber = true,
            registrationNumber = "C-200",
            countryCode = "KE",
            baseCurrencyCode = baseCurrencyCode,
            timezone = "Africa/Nairobi",
            actorId = uuidV7(),
            requestId = uuidV7(),
            admin =
                InitialAdministratorDraft(
                    email = "admin@test.com",
                    username = "admin",
                    displayName = "Admin",
                    phoneE164 = null,
                    sendApplicationInvite = false,
                ),
        )

    private fun assertExternalizedTarget(expectedTarget: String) {
        val event = assertIs<ExternalizedTransitionEvent>(events.events.single())
        assertEquals(expectedTarget, event.target)
    }

    private fun activeDraft(): UUID {
        val organisationId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.DRAFT, "ORGANISATION")
        store.metadataComplete += organisationId
        store.businessDates[organisationId] = LocalDate.of(2026, 7, 14)
        adminBootstrapStore.createDraft(
            organisationId = organisationId,
            admin =
                InitialAdministratorDraft(
                    email = "admin@test.com",
                    username = "admin",
                    displayName = "Admin",
                    phoneE164 = null,
                    sendApplicationInvite = false,
                ),
            requestedBy = UUID.randomUUID(),
        )
        return organisationId
    }
}

/**
 * Initial tenant settings supplied at draft creation. These share one authority with the
 * `/settings` endpoint - `TenantSettingCatalog` - so a value refused there cannot slip in here.
 */
class OrganisationInitialSettingsProvisioningTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecyclePersistence = LifecycleFake()
    private val events = EventCapture()
    private val audits = AuditCapture()
    private val lifecycle =
        FoundationLifecycleService(
            TransitionExecutor(clock, TransitionLogCapture(), events),
            lifecyclePersistence,
            lifecyclePersistence,
            lifecyclePersistence,
            AuditService(audits, clock),
        )
    private val store = ProvisioningFake(lifecyclePersistence)
    private val organisations =
        OrganisationProvisioningService(
            lifecycle,
            store,
            store,
            store,
            store,
            AuditService(audits, clock),
            FakeInitialAdministratorBootstrapStore(),
            mock(InitialAdministratorBootstrapService::class.java),
            mock(PermissionGuard::class.java),
            clock,
            tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true },
            bindings = mock(TenantRegulatoryBindings::class.java),
            configurationChanges = CapturedConfigurationChanges(),
        )

    @Test
    fun `an initial base_currency the ledger cannot post in is refused`() {
        // The `base_currency_code` column and the `base_currency` tenant setting are two doors
        // onto one decision. `initial_settings` used to go straight to the store, which stamped
        // every row STRING and asked the catalog nothing - so a single request could be refused
        // `XAU` as a column value and granted it as a setting.
        listOf("XAU", "ZZZ", "XXX").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    organisations.createDraft(
                        createDraftCommand(
                            tenantCode = "acme-setting-$code",
                            initialSettings = mapOf("base_currency" to code),
                        ),
                    )
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }
        assertTrue(store.settings.isEmpty(), "a refused setting must persist nothing")

        val result =
            organisations.createDraft(
                createDraftCommand(
                    tenantCode = "acme-setting-kes",
                    initialSettings = mapOf("base_currency" to "KES"),
                ),
            )
        assertNull(
            store.settings.getValue(result.organisationId)["base_currency"],
            "an equal base_currency is accepted and not stored: the column carries it",
        )
    }

    @Test
    fun `an initial base_currency that differs from the draft's base currency is refused`() {
        // The organisation's base_currency_code is the one column the ledger reads, and it is
        // written here. A setting that names a different currency could only disagree with it, so
        // the draft is refused before anything is written. An equal value is accepted (see above).
        val failure =
            assertFailsWith<InvalidOperationException> {
                organisations.createDraft(
                    createDraftCommand(
                        tenantCode = "acme-currency-mismatch",
                        initialSettings = mapOf("base_currency" to "USD"),
                    ),
                )
            }

        assertEquals(
            "initial_settings.base_currency must equal base_currency: the base currency is set " +
                "once, on the draft.",
            failure.safeDetail,
        )
        assertTrue(store.settings.isEmpty(), "a refused draft must persist nothing")
    }

    @Test
    fun `an initial setting key outside the catalog is refused`() {
        // `TenantSettingsService.createOrUpdate` resolves its definition with
        // `TenantSettingCatalog.require`, so the settings endpoint refuses any uncatalogued key.
        // Accepting one here would make provisioning the one way to persist a setting that
        // endpoint would have rejected - a typo storing silently and unmanageable afterwards.
        val failure =
            assertFailsWith<InvalidOperationException> {
                organisations.createDraft(
                    createDraftCommand(
                        tenantCode = "acme-unknown-setting",
                        initialSettings = mapOf("base_currancy" to "KES"),
                    ),
                )
            }
        assertEquals("Unknown tenant setting key: base_currancy", failure.safeDetail)
        assertTrue(store.settings.isEmpty(), "a refused setting must persist nothing")
    }

    @Test
    fun `an initial setting value that fails its catalog type rule is refused`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                organisations.createDraft(
                    createDraftCommand(
                        tenantCode = "acme-bad-timezone",
                        initialSettings = mapOf("default_timezone" to "Mars/Olympus"),
                    ),
                )
            }
        assertEquals(
            "Setting default_timezone must be a valid IANA time-zone id.",
            failure.safeDetail,
        )
    }

    private fun createDraftCommand(
        tenantCode: String,
        initialSettings: Map<String, String>,
    ): CreateOrganisationDraftCommand =
        CreateOrganisationDraftCommand(
            packCode = TestRegulatoryPacks.KENYA,
            tenantCode = tenantCode,
            displayName = "Acme SACCO",
            legalName = "Acme SACCO Limited",
            registrationNumber = "C-300",
            countryCode = "KE",
            baseCurrencyCode = "KES",
            timezone = "Africa/Nairobi",
            initialSettings = initialSettings,
            requestedBy = uuidV7(),
        )
}

private const val ORGANISATION_TIMEZONE = "Africa/Nairobi"

private class ProvisioningFake(
    private val lifecycle: LifecycleFake,
) : OrganisationLifecycleProvisioningStore,
    OrganisationBootstrapStore,
    OrganisationAccessStore,
    OrganisationQueryStore,
    BranchLifecycleStore,
    BranchAssignmentStore {
    val settings = mutableMapOf<UUID, Map<String, StoredSetting>>()

    /** The organisation lock and the branch window count, in call order. */
    val windowCalls = mutableListOf<String>()
    val businessDates = mutableMapOf<UUID, LocalDate>()
    val headOffices = mutableSetOf<UUID>()
    val headOfficeIds = mutableMapOf<UUID, UUID>()
    val referenceSequences = mutableSetOf<UUID>()
    val defaultRoles = mutableSetOf<UUID>()
    val revokedAssignments = mutableListOf<DeprovisionedAssignment>()
    val metadataComplete = mutableSetOf<UUID>()
    val missingSetup = mutableSetOf<OrganisationSetupRequirement>()
    val organisationStates = mutableMapOf<UUID, OrganisationLifecycleState>()
    val branchStates = mutableMapOf<Pair<UUID, UUID>, BranchLifecycleState>()
    val branchSubmitters = mutableMapOf<Pair<UUID, UUID>, UUID>()
    val branchAmenders = mutableSetOf<Triple<UUID, UUID, UUID>>()
    val memberships = mutableMapOf<Pair<UUID, UUID>, MembershipSnapshot>()
    val assignments = mutableSetOf<AssignmentKey>()
    val assignmentIds = mutableMapOf<AssignmentKey, UUID>()
    var assignmentLookups = 0

    /** An ACTIVE assignment of a fresh user on [branchId]; returns its id. */
    fun activeAssignmentOn(
        organisationId: UUID,
        branchId: UUID,
    ): UUID {
        val userId = uuidV7()
        memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.AUDITOR)
        val key = AssignmentKey(organisationId, userId, branchId, BranchAssignmentType.VIEW)
        assignments.add(key)
        return assignmentIds.getOrPut(key) { uuidV7() }
    }

    var listResult = OrganisationPage(emptyList(), 0)
    var lastListFilter: OrganisationListFilter? = null
    val tenantCodes = mutableMapOf<UUID, String>()
    var duplicateOnWrite = false

    override fun createDraft(command: CreateOrganisationDraftCommand): UUID {
        if (duplicateOnWrite) throw DuplicateKeyException("uq_organisation_tenant_code")
        return uuidV7().also { tenantCodes[it] = command.tenantCode }
    }

    override fun amendDraft(command: AmendOrganisationDraftCommand) {
        if (duplicateOnWrite) throw DuplicateKeyException("uq_organisation_tenant_code")
        tenantCodes[command.organisationId] = command.tenantCode
    }

    override fun lifecycleState(organisationId: UUID) = organisationStates[organisationId]

    override fun lockOrganisationShared(organisationId: UUID) = Unit

    override fun lockOrganisation(organisationId: UUID) {
        windowCalls += "lock:$organisationId"
    }

    override fun saveSettings(
        organisationId: UUID,
        settings: List<StoredSetting>,
        actorId: UUID,
    ) {
        this.settings[organisationId] = settings.associateBy(StoredSetting::key)
    }

    override fun ensureBusinessDate(
        organisationId: UUID,
        date: LocalDate,
        overwrite: Boolean,
    ): LocalDate {
        if (overwrite || organisationId !in businessDates) businessDates[organisationId] = date
        return businessDates.getValue(organisationId)
    }

    override fun countryCode(organisationId: UUID): String = "KE"

    override fun hasRequiredMetadata(organisationId: UUID) = organisationId in metadataComplete

    override fun hasAmendedOrganisation(
        organisationId: UUID,
        actorId: UUID,
    ) = false

    override fun timezone(organisationId: UUID) = "Africa/Nairobi"

    override fun baseCurrencyCode(organisationId: UUID) = "KES"

    override fun lockBaseCurrencyCode(organisationId: UUID) = "KES"

    override fun ensureHeadOfficeDraft(organisationId: UUID): HeadOfficeDraftResult {
        headOfficeIds[organisationId]?.let { return HeadOfficeDraftResult(it, false) }
        val branchId = uuidV7()
        headOfficeIds[organisationId] = branchId
        headOffices += organisationId
        lifecycle.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")
        return HeadOfficeDraftResult(branchId, true)
    }

    override fun createDefaultReferenceSequences(organisationId: UUID) {
        referenceSequences +=
            organisationId
    }

    override fun createDefaultRoles(organisationId: UUID) {
        defaultRoles += organisationId
    }

    override fun headOfficeState(organisationId: UUID) =
        headOfficeIds[organisationId]?.let { lifecycle.branches[organisationId to it]?.state }

    override fun missingRequiredSetup(organisationId: UUID): Set<OrganisationSetupRequirement> {
        val actualMissing = mutableSetOf<OrganisationSetupRequirement>()
        if (settings[organisationId]?.containsKey("settings.operational") != true) {
            actualMissing += OrganisationSetupRequirement.DEFAULT_SETTINGS
        }
        if (organisationId !in businessDates) {
            actualMissing += OrganisationSetupRequirement.BUSINESS_DATE
        }
        if (headOfficeState(organisationId) != BranchLifecycleState.ACTIVE) {
            actualMissing += OrganisationSetupRequirement.ACTIVE_HEAD_OFFICE
        }
        if (organisationId !in referenceSequences) {
            actualMissing += OrganisationSetupRequirement.REFERENCE_SEQUENCES
        }
        if (organisationId !in defaultRoles) {
            actualMissing += OrganisationSetupRequirement.DEFAULT_ROLES_AND_PERMISSIONS
        }
        return actualMissing + missingSetup
    }

    override fun branchesForDeprovisioning(organisationId: UUID) =
        emptyList<BranchLifecycleSnapshot>()

    override fun membershipsForDeprovisioning(organisationId: UUID) =
        emptyList<MembershipLifecycleSnapshot>()

    override fun revokeActiveAssignments(organisationId: UUID) = revokedAssignments

    override fun findByCode(tenantCode: String): OrganisationSummary? =
        tenantCodes.entries.firstOrNull { it.value == tenantCode }?.let { (id, code) ->
            OrganisationSummary(
                organisationId = id,
                tenantCode = code,
                displayName = "Acme SACCO",
                countryCode = "KE",
                status = OrganisationLifecycleState.DRAFT,
                createdAt = Instant.EPOCH,
            )
        }

    override fun list(filter: OrganisationListFilter): OrganisationPage {
        lastListFilter = filter
        return listResult
    }

    val branchCreators = mutableMapOf<Pair<UUID, UUID>, UUID>()

    /** The zone each created branch was stored with, keyed by organisation and branch. */
    val branchTimezones = mutableMapOf<Pair<UUID, UUID>, String?>()

    /** A tenant's current `default_timezone`; absent means unset. */
    val defaultTimezoneSettings = mutableMapOf<UUID, String>()

    override fun organisationState(organisationId: UUID) = organisationStates[organisationId]

    override fun createDraft(command: CreateBranchCommand): UUID {
        val id = uuidV7()
        branchCreators[command.organisationId to id] = command.requestedBy
        branchTimezones[command.organisationId to id] = command.timezone
        return id
    }

    override fun branchTimezoneDefaults(organisationId: UUID) =
        BranchTimezoneDefaults(
            setting = defaultTimezoneSettings[organisationId],
            organisation = ORGANISATION_TIMEZONE,
        )

    override fun branchCodeExists(
        organisationId: UUID,
        branchCode: String,
        excludingBranchId: UUID?,
    ) = false

    override fun branchCode(
        organisationId: UUID,
        branchId: UUID,
    ) = "branch-$branchId"

    override fun parentBelongsToOrganisation(
        organisationId: UUID,
        parentBranchId: UUID,
    ) = true

    override fun isHeadOffice(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean = false

    override fun branchState(
        organisationId: UUID,
        branchId: UUID,
    ) = branchStates[
        organisationId to
            branchId,
    ]

    override fun parentBranchId(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? = null

    override fun createdBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? {
        windowCalls += "creator:$branchId"
        return branchCreators[organisationId to branchId]
    }

    override fun hasActiveBranchBeyondBootstrap(organisationId: UUID): Boolean {
        windowCalls += "count:$organisationId"
        return branchStates.any { (key, state) ->
            key.first == organisationId &&
                state == BranchLifecycleState.ACTIVE &&
                branchCreators[key] != SystemActor.ID
        }
    }

    override fun submittedBy(
        organisationId: UUID,
        branchId: UUID,
    ): UUID? = branchSubmitters[organisationId to branchId]

    override fun hasAmended(
        organisationId: UUID,
        branchId: UUID,
        actorId: UUID,
    ): Boolean = Triple(organisationId, branchId, actorId) in branchAmenders

    override fun updateBranch(command: UpdateBranchCommand) = false

    override fun claimOpenParent(
        organisationId: UUID,
        parentBranchId: UUID,
    ) = true

    override fun lockBranchHierarchy(organisationId: UUID) = Unit

    override fun userExists(userId: UUID) = true

    override fun membership(
        organisationId: UUID,
        userId: UUID,
    ) = memberships[
        organisationId to
            userId,
    ]

    override fun assign(command: AssignUserToBranchCommand): BranchAssignmentWrite {
        val key =
            AssignmentKey(
                command.organisationId,
                command.userId,
                command.branchId,
                command.assignmentType,
            )
        return BranchAssignmentWrite(assignmentIds.getOrPut(key) { uuidV7() }, assignments.add(key))
    }

    override fun findAssignment(
        organisationId: UUID,
        assignmentId: UUID,
    ): BranchAssignmentTarget? {
        assignmentLookups++
        return assignmentIds.entries
            .firstOrNull { it.value == assignmentId && it.key.organisationId == organisationId }
            ?.key
            ?.let { BranchAssignmentTarget(it.userId, it.branchId, it.type) }
    }

    override fun isActive(command: RevokeUserBranchAssignmentCommand) =
        AssignmentKey(
            command.organisationId,
            command.userId,
            command.branchId,
            command.assignmentType,
        ) in assignments

    override fun activeAssignments(
        organisationId: UUID,
        userId: UUID,
    ) = assignments.count { it.organisationId == organisationId && it.userId == userId }

    override fun revoke(command: RevokeUserBranchAssignmentCommand): Boolean =
        assignments.remove(
            AssignmentKey(
                command.organisationId,
                command.userId,
                command.branchId,
                command.assignmentType,
            ),
        )

    fun assignmentCount(
        organisationId: UUID,
        userId: UUID,
    ): Int = assignments.count { it.organisationId == organisationId && it.userId == userId }

    fun completeSetup(organisationId: UUID) {
        settings[organisationId] =
            mapOf(
                "settings.operational" to
                    StoredSetting("settings.operational", "true", "STRING", false),
            )
        businessDates[organisationId] = LocalDate.of(2026, 7, 14)
        referenceSequences += organisationId
        defaultRoles += organisationId
        val branchId = uuidV7()
        headOfficeIds[organisationId] = branchId
        headOffices += organisationId
        lifecycle.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.ACTIVE, "BRANCH")
    }
}

private data class AssignmentKey(
    val organisationId: UUID,
    val userId: UUID,
    val branchId: UUID,
    val type: BranchAssignmentType,
)

private class LifecycleFake :
    FoundationLifecycleReader,
    FoundationLifecycleWriter,
    com.finaxis.platform.lifecycle.domain.LifecyclePrerequisites {
    override fun findBranchIdsWithin(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Set<UUID> = branchIds.filterTo(HashSet()) { findBranch(organisationId, it) != null }

    override fun findBranchIdsByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, UUID> = emptyMap()

    val organisations = mutableMapOf<UUID, LifecycleAggregate<OrganisationLifecycleState>>()
    val branches = mutableMapOf<Pair<UUID, UUID>, LifecycleAggregate<BranchLifecycleState>>()
    val branchesWithActiveChildren = mutableSetOf<Pair<UUID, UUID>>()

    override fun findOrganisation(id: UUID) = organisations[id]

    override fun findBranch(
        organisationId: UUID,
        branchId: UUID,
    ): LifecycleAggregate<BranchLifecycleState>? = branches[organisationId to branchId]

    override fun findUser(userId: UUID): LifecycleAggregate<UserLifecycleState>? = null

    override fun findMembership(
        organisationId: UUID,
        membershipId: UUID,
    ): LifecycleAggregate<MembershipLifecycleState>? = null

    override fun membershipUserId(
        organisationId: UUID,
        membershipId: UUID,
    ): UUID? = null

    override fun findOrganisationIdsForActiveUserAccess(userId: UUID): Set<UUID> = emptySet()

    override fun saveOrganisation(aggregate: LifecycleAggregate<OrganisationLifecycleState>) =
        aggregate

    override fun saveBranch(
        aggregate: LifecycleAggregate<BranchLifecycleState>,
    ): LifecycleAggregate<BranchLifecycleState> {
        branches[
            requireNotNull(
                aggregate.organisationId,
            ) to UUID.fromString(aggregate.aggregateId),
        ] =
            aggregate
        return aggregate
    }

    override fun saveUser(aggregate: LifecycleAggregate<UserLifecycleState>) = aggregate

    override fun saveMembership(aggregate: LifecycleAggregate<MembershipLifecycleState>) = aggregate

    override fun revokeActiveAssignments(
        organisationId: UUID,
        userId: UUID,
    ): List<DeprovisionedAssignment> = emptyList()

    override fun organisationState(organisationId: UUID) = organisations[organisationId]?.state

    override fun branchHasActiveAssignments(
        organisationId: UUID,
        branchId: UUID,
    ) = false

    override fun branchHasActiveChildren(
        organisationId: UUID,
        branchId: UUID,
    ) = organisationId to branchId in branchesWithActiveChildren

    override fun userHasKeycloakIdentity(userId: UUID) = true

    override fun userState(userId: UUID) = UserLifecycleState.ACTIVE

    override fun membershipIsBranchExempt(
        organisationId: UUID,
        userId: UUID,
    ) = false

    override fun membershipHasActiveBranchAssignment(
        organisationId: UUID,
        userId: UUID,
    ) = true

    override fun membershipHasActiveRoleAssignment(
        organisationId: UUID,
        userId: UUID,
    ) = true
}

private class AuditCapture : AuditEventRepository {
    val events = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        events += event
    }
}

private class EventCapture : TransitionEventPublisher {
    val events = mutableListOf<TransitionEvent>()

    override fun publish(event: TransitionEvent) {
        events += event
    }
}

private class TransitionLogCapture : TransitionLogRepository {
    val logs = mutableListOf<TransitionLog>()

    override fun save(log: TransitionLog) {
        logs += log
    }
}

private fun <S : Enum<S>> aggregate(
    id: UUID,
    state: S,
    type: String,
) = LifecycleAggregate(id, state, type, id, 0)

private class FakeInitialAdministratorBootstrapStore : InitialAdministratorBootstrapStore {
    val records = mutableMapOf<UUID, InitialAdministratorBootstrapRecord>()
    val existingAdministrators = mutableMapOf<UUID, UUID>()

    override fun createDraft(
        organisationId: UUID,
        admin: InitialAdministratorDraft,
        requestedBy: UUID,
    ) {
        records[organisationId] =
            InitialAdministratorBootstrapRecord(
                organisationId = organisationId,
                adminEmail = admin.email,
                adminUsername = admin.username,
                adminDisplayName = admin.displayName,
                adminPhoneE164 = admin.phoneE164,
                sendApplicationInvite = admin.sendApplicationInvite,
                status = InitialAdministratorBootstrapStatus.DRAFT,
                attempts = 0,
                requestedBy = requestedBy,
                submittedBy = null,
                approvedBy = null,
                userId = null,
                membershipId = null,
                headOfficeId = null,
                roleId = null,
                lastFailureCode = null,
                createdAt = java.time.Instant.now(),
                submittedAt = null,
                approvedAt = null,
                updatedAt = java.time.Instant.now(),
                rowVersion = 0L,
            )
    }

    override fun amendDraft(
        organisationId: UUID,
        admin: InitialAdministratorDraft,
    ) {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                adminEmail = admin.email,
                adminUsername = admin.username,
                adminDisplayName = admin.displayName,
                adminPhoneE164 = admin.phoneE164,
                sendApplicationInvite = admin.sendApplicationInvite,
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
    }

    override fun submit(
        organisationId: UUID,
        actorId: UUID,
    ) {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                status = InitialAdministratorBootstrapStatus.PENDING_ACTIVATION,
                submittedBy = actorId,
                submittedAt = java.time.Instant.now(),
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
    }

    override fun approve(
        organisationId: UUID,
        actorId: UUID,
    ) {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                status = InitialAdministratorBootstrapStatus.QUEUED,
                approvedBy = actorId,
                approvedAt = java.time.Instant.now(),
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
    }

    override fun reject(organisationId: UUID) {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                status = InitialAdministratorBootstrapStatus.DRAFT,
                submittedBy = null,
                submittedAt = null,
                approvedBy = null,
                approvedAt = null,
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
    }

    override fun find(organisationId: UUID): InitialAdministratorBootstrapRecord? =
        records[organisationId]

    override fun updateStatus(
        organisationId: UUID,
        status: InitialAdministratorBootstrapStatus,
        lastFailureCode: InitialAdministratorBootstrapFailureCode?,
        incrementAttempts: Boolean,
    ): Int {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                status = status,
                lastFailureCode = lastFailureCode,
                attempts = if (incrementAttempts) record.attempts + 1 else record.attempts,
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
        return 1
    }

    override fun existingAdministratorUserId(organisationId: UUID): UUID? =
        existingAdministrators[organisationId]

    override fun linkResolvedEntities(
        organisationId: UUID,
        userId: UUID?,
        membershipId: UUID?,
        headOfficeId: UUID?,
        roleId: UUID?,
    ) {
        val record = records[organisationId] ?: error("Not found")
        records[organisationId] =
            record.copy(
                userId = userId,
                membershipId = membershipId,
                headOfficeId = headOfficeId,
                roleId = roleId,
                updatedAt = java.time.Instant.now(),
                rowVersion = record.rowVersion + 1,
            )
    }
}

/** Target resolution and guard scope of the branch lifecycle and assignment operations. */
class BranchTargetResolutionTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecyclePersistence = LifecycleFake()
    private val events = EventCapture()
    private val audits = AuditCapture()
    private val store = ProvisioningFake(lifecyclePersistence)
    private val permissionGuard = mock(PermissionGuard::class.java)
    private val branches =
        BranchProvisioningService(
            FoundationLifecycleService(
                TransitionExecutor(clock, TransitionLogCapture(), events),
                lifecyclePersistence,
                lifecyclePersistence,
                lifecyclePersistence,
                AuditService(audits, clock),
            ),
            store,
            store,
            AuditService(audits, clock),
            events,
            permissionGuard,
            allControlsOn(),
        )

    @Test
    fun `branch operations answer not found for a branch outside the organisation`() {
        val organisationId = uuidV7()
        val otherOrganisationId = uuidV7()
        val foreignBranchId = uuidV7()
        val userId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[otherOrganisationId to foreignBranchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)
        val actorId = uuidV7()

        assertFailsWith<ResourceNotFoundException> {
            branches.activate(
                ActivateBranchCommand(
                    organisationId,
                    foreignBranchId,
                    opt("reason"),
                    actorId,
                    uuidV7(),
                ),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.suspend(
                SuspendBranchCommand(organisationId, foreignBranchId, req("reason"), actorId),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.reactivate(
                ReactivateBranchCommand(organisationId, foreignBranchId, opt("reason"), actorId),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.close(
                CloseBranchCommand(organisationId, foreignBranchId, req("reason"), actorId),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.assignUser(
                AssignUserToBranchCommand(
                    organisationId,
                    userId,
                    foreignBranchId,
                    BranchAssignmentType.OPERATE,
                    actorId,
                ),
            )
        }
    }

    @Test
    fun `tenant branch lifecycle use cases authorise first at the target branch`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val actorId = uuidV7()
        // No branch is seeded: an unknown branch would answer 404 if anything but the permission
        // check ran first, so a named 403 proves the check is the first thing the service does.
        val uses =
            listOf<Pair<String, () -> Unit>>(
                "branch.create" to {
                    branches.submitForApproval(
                        SubmitBranchForApprovalCommand(
                            organisationId,
                            branchId,
                            null,
                            actorId,
                            uuidV7(),
                        ),
                    )
                },
                "branch.approve" to {
                    branches.activate(
                        ActivateBranchCommand(organisationId, branchId, null, actorId, uuidV7()),
                    )
                },
                "branch.suspend" to {
                    branches.suspend(
                        SuspendBranchCommand(organisationId, branchId, req("reason"), actorId),
                    )
                },
                "branch.reactivate" to {
                    branches.reactivate(
                        ReactivateBranchCommand(organisationId, branchId, null, actorId),
                    )
                },
                "branch.close" to {
                    branches.close(
                        CloseBranchCommand(organisationId, branchId, req("reason"), actorId),
                    )
                },
            )

        uses.forEach { (code, use) ->
            doThrow(MissingPermissionException(code))
                .whenever(permissionGuard)
                .requireBranchPermission(actorId, organisationId, branchId, code)

            val refusal = assertFailsWith<MissingPermissionException> { use() }

            assertEquals(code, refusal.permissionCode)
        }
        assertTrue(audits.events.isEmpty())
        assertTrue(lifecyclePersistence.branches.isEmpty())
    }

    @Test
    fun `tenant branch creation authorises tenant wide first and writes no draft`() {
        val organisationId = uuidV7()
        val actorId = uuidV7()
        doThrow(MissingPermissionException("branch.create"))
            .whenever(permissionGuard)
            .requireTenantPermission(actorId, organisationId, "branch.create")
        val draftRefusal =
            assertFailsWith<MissingPermissionException> {
                branches.createDraft(
                    CreateBranchCommand(
                        organisationId = organisationId,
                        branchCode = "HQ-01",
                        branchName = "Headquarters",
                        branchType = "HEAD_OFFICE",
                        timezone = "Africa/Nairobi",
                        requestedBy = actorId,
                    ),
                )
            }
        assertEquals("branch.create", draftRefusal.permissionCode)
        assertTrue(audits.events.isEmpty())
        assertTrue(lifecyclePersistence.branches.isEmpty())
    }

    @Test
    fun `branch operations ask the permission guard about the target branch`() {
        val organisationId = uuidV7()
        val branchId = uuidV7()
        val userId = uuidV7()
        val actorId = uuidV7()
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[organisationId to branchId] = BranchLifecycleState.ACTIVE
        store.memberships[organisationId to userId] =
            MembershipSnapshot(MembershipLifecycleState.ACTIVE, MembershipType.STAFF)
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.ACTIVE, "BRANCH")

        branches.suspend(SuspendBranchCommand(organisationId, branchId, req("reason"), actorId))
        branches.assignUser(
            AssignUserToBranchCommand(
                organisationId,
                userId,
                branchId,
                BranchAssignmentType.OPERATE,
                actorId,
            ),
        )

        verify(permissionGuard)
            .requireBranchPermission(actorId, organisationId, branchId, "branch.suspend")
        verify(permissionGuard)
            .requireBranchPermission(actorId, organisationId, branchId, "user.assign_branch")
    }
}

/**
 * The platform-checker scope of branch creation, submission and activation (#153): the platform
 * permission alone authorises the step, the tenant's own maker-checker rule still applies to the
 * platform actor, and the checker step leaves an audit row naming the scope.
 */
class PlatformCheckerBranchTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecyclePersistence = LifecycleFake()
    private val events = EventCapture()
    private val audits = AuditCapture()
    private val store = ProvisioningFake(lifecyclePersistence)
    private val permissionGuard = mock(PermissionGuard::class.java)
    private val branches =
        BranchProvisioningService(
            FoundationLifecycleService(
                TransitionExecutor(clock, TransitionLogCapture(), events),
                lifecyclePersistence,
                lifecyclePersistence,
                lifecyclePersistence,
                AuditService(audits, clock),
            ),
            store,
            store,
            AuditService(audits, clock),
            events,
            permissionGuard,
            allControlsOn(),
        )
    private val organisationId = uuidV7()
    private val platformMaker = uuidV7()
    private val platformChecker = uuidV7()

    @Test
    fun `platform branch creation needs the platform permission alone in a provisioning tenant`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.PROVISIONING

        val result = branches.createDraft(createCommand(ActingScope.PLATFORM))

        assertEquals(BranchLifecycleState.DRAFT, result.status)
        verify(permissionGuard).requirePlatformPermission(platformMaker, "branch.create")
        verify(permissionGuard, never()).requireTenantPermission(any(), any(), any())
    }

    @Test
    fun `tenant branch creation still asks the tenant permission only`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE

        branches.createDraft(createCommand(ActingScope.TENANT))

        verify(
            permissionGuard,
        ).requireTenantPermission(platformMaker, organisationId, "branch.create")
        verify(permissionGuard, never()).requirePlatformPermission(any(), any())
    }

    @Test
    fun `platform branch creation keeps the tenant state rule and answers 404 for no tenant`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED

        assertFailsWith<ConflictException> {
            branches.createDraft(createCommand(ActingScope.PLATFORM))
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.createDraft(
                createCommand(ActingScope.PLATFORM).copy(organisationId = uuidV7()),
            )
        }
    }

    @Test
    fun `platform activation uses the platform permission and audits the checker scope`() {
        val branchId = pendingPlatformBranch()

        branches.activate(activateCommand(branchId, platformChecker))

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
        verify(permissionGuard).requirePlatformPermission(platformChecker, "branch.approve")
        verify(permissionGuard, never()).requireBranchPermission(any(), any(), any(), any())
        verify(permissionGuard, never()).requirePlatformPermission(any(), eq("branch.activate"))
        val audit = audits.events.single { it.action == "branch.activate_as_platform_checker" }
        assertEquals(platformChecker.toString(), audit.actorId)
        assertEquals(organisationId.toString(), audit.tenantId)
        assertEquals(branchId.toString(), audit.resourceId)
        assertEquals("PLATFORM", audit.metadata["checkerScope"])
        assertTrue(
            events.events.any {
                (it as? ExternalizedTransitionEvent)?.target == "finaxis.lifecycle.branch.activated"
            },
        )
    }

    @Test
    fun `a platform actor cannot activate the branch it created`() {
        val branchId = pendingPlatformBranch()

        assertFailsWith<ForbiddenOperationException> {
            branches.activate(activateCommand(branchId, platformMaker))
        }
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `platform activation answers 404 for a branch of another tenant`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        val otherOrganisationId = uuidV7()
        val foreignBranchId = uuidV7()
        store.branchStates[otherOrganisationId to foreignBranchId] =
            BranchLifecycleState.PENDING_APPROVAL

        assertFailsWith<ResourceNotFoundException> {
            branches.activate(activateCommand(foreignBranchId, platformChecker))
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.activate(activateCommand(uuidV7(), platformChecker))
        }
    }

    @Test
    fun `platform activation is refused before any lookup when the permission is missing`() {
        val branchId = pendingPlatformBranch()
        doThrow(
            org.springframework.security.access
                .AccessDeniedException("no"),
        ).whenever(permissionGuard)
            .requirePlatformPermission(platformChecker, "branch.approve")

        assertFailsWith<org.springframework.security.access.AccessDeniedException> {
            branches.activate(activateCommand(branchId, platformChecker))
        }
        assertFailsWith<org.springframework.security.access.AccessDeniedException> {
            branches.activate(activateCommand(uuidV7(), platformChecker))
        }
    }

    @Test
    fun `platform activation is refused while the tenant is not active`() {
        val branchId = pendingPlatformBranch()
        store.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED

        assertFailsWith<ConflictException> {
            branches.activate(activateCommand(branchId, platformChecker))
        }
    }

    @Test
    fun `platform submission uses the platform permission`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        val branchId = uuidV7()
        store.branchStates[organisationId to branchId] = BranchLifecycleState.DRAFT
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")

        branches.submitForApproval(
            SubmitBranchForApprovalCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = platformMaker,
                requestId = uuidV7(),
                scope = ActingScope.PLATFORM,
            ),
        )

        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
        verify(permissionGuard).requirePlatformPermission(platformMaker, "branch.create")
        verify(permissionGuard, never()).requireBranchPermission(any(), any(), any(), any())
        val audit = audits.events.single { it.action == "branch.submit_as_platform_checker" }
        assertEquals(platformMaker.toString(), audit.actorId)
        assertEquals(organisationId.toString(), audit.tenantId)
        assertEquals(branchId.toString(), audit.resourceId)
        assertEquals("PLATFORM", audit.metadata["checkerScope"])
    }

    @Test
    fun `a platform actor that submitted a branch cannot also activate it`() {
        val tenantAdmin = uuidV7()
        val branchId = pendingPlatformBranch()
        store.branchCreators[organisationId to branchId] = tenantAdmin
        store.branchSubmitters[organisationId to branchId] = platformMaker

        assertFailsWith<ForbiddenOperationException> {
            branches.activate(activateCommand(branchId, platformMaker))
        }
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )

        branches.activate(activateCommand(branchId, platformChecker))
        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `a tenant user who submitted a branch keeps the right to activate it`() {
        val tenantAdmin = uuidV7()
        val branchId = pendingPlatformBranch()
        store.branchCreators[organisationId to branchId] = tenantAdmin
        store.branchSubmitters[organisationId to branchId] = platformChecker

        branches.activate(
            activateCommand(branchId, platformChecker).copy(scope = ActingScope.TENANT),
        )

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `anyone who amended a branch cannot approve it on either route`() {
        val tenantAdmin = uuidV7()
        val amender = uuidV7()
        val branchId = pendingPlatformBranch()
        store.branchCreators[organisationId to branchId] = tenantAdmin
        store.branchSubmitters[organisationId to branchId] = tenantAdmin
        amended(branchId, amender)

        val platformRefusal =
            assertFailsWith<ForbiddenOperationException> {
                branches.activate(activateCommand(branchId, amender))
            }
        val tenantRefusal =
            assertFailsWith<ForbiddenOperationException> {
                branches.activate(
                    activateCommand(branchId, amender).copy(scope = ActingScope.TENANT),
                )
            }

        assertEquals(LifecycleErrorCodes.APPROVER_IS_BRANCH_MODIFIER, platformRefusal.code)
        assertEquals(LifecycleErrorCodes.APPROVER_IS_BRANCH_MODIFIER, tenantRefusal.code)
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `an earlier amender stays barred after someone else amends later`() {
        val earlier = uuidV7()
        val later = uuidV7()
        val branchId = pendingPlatformBranch()
        amended(branchId, earlier)
        amended(branchId, later)

        assertFailsWith<ForbiddenOperationException> {
            branches.activate(activateCommand(branchId, earlier))
        }
        assertFailsWith<ForbiddenOperationException> {
            branches.activate(activateCommand(branchId, later))
        }
        branches.activate(activateCommand(branchId, platformChecker))
    }

    @Test
    fun `the creator and the platform submitter are refused with the maker code`() {
        val branchId = pendingPlatformBranch()
        store.branchSubmitters[organisationId to branchId] = platformChecker
        amended(branchId, uuidV7())

        val creatorRefusal =
            assertFailsWith<ForbiddenOperationException> {
                branches.activate(activateCommand(branchId, platformMaker))
            }
        val submitterRefusal =
            assertFailsWith<ForbiddenOperationException> {
                branches.activate(activateCommand(branchId, platformChecker))
            }

        assertEquals(LifecycleErrorCodes.APPROVER_IS_BRANCH_MAKER, creatorRefusal.code)
        assertEquals(LifecycleErrorCodes.APPROVER_IS_BRANCH_MAKER, submitterRefusal.code)
    }

    @Test
    fun `a creator who also amended the branch is refused as the maker`() {
        val branchId = pendingPlatformBranch()
        amended(branchId, platformMaker)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                branches.activate(activateCommand(branchId, platformMaker))
            }

        assertEquals(LifecycleErrorCodes.APPROVER_IS_BRANCH_MAKER, refusal.code)
    }

    @Test
    fun `an unrelated checker approves a branch someone else amended`() {
        val branchId = pendingPlatformBranch()
        store.branchSubmitters[organisationId to branchId] = platformMaker
        amended(branchId, platformMaker)

        branches.activate(activateCommand(branchId, platformChecker))

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `the checker who returned a draft approves it once the maker amends and resubmits`() {
        val branchId = pendingPlatformBranch()
        store.branchSubmitters[organisationId to branchId] = platformMaker
        branches.returnForChanges(
            ReturnBranchCommand(
                organisationId,
                branchId,
                Reason.required("Branch name has a typo."),
                platformChecker,
                ActingScope.PLATFORM,
            ),
        )
        assertEquals(
            BranchLifecycleState.DRAFT,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
        // The return is a transition, not an amendment: the maker amends and resubmits.
        amended(branchId, platformMaker)
        branches.submitForApproval(
            SubmitBranchForApprovalCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = platformMaker,
                requestId = uuidV7(),
                scope = ActingScope.PLATFORM,
            ),
        )

        branches.activate(activateCommand(branchId, platformChecker))

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `a branch nobody amended can be approved by anyone but its maker`() {
        val branchId = pendingPlatformBranch()

        branches.activate(activateCommand(branchId, platformChecker))

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `platform submission is refused while the tenant is not open for branches`() {
        val branchId = pendingPlatformBranch()
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")
        store.branchStates[organisationId to branchId] = BranchLifecycleState.DRAFT
        store.organisationStates[organisationId] = OrganisationLifecycleState.SUSPENDED

        assertFailsWith<ConflictException> {
            branches.submitForApproval(
                SubmitBranchForApprovalCommand(
                    organisationId = organisationId,
                    branchId = branchId,
                    actorId = platformMaker,
                    requestId = uuidV7(),
                    scope = ActingScope.PLATFORM,
                ),
            )
        }
    }

    @Test
    fun `platform scope cannot act inside the platform organisation itself`() {
        val platformOrganisationId = PlatformOrganisation.ID
        val branchId = uuidV7()
        store.organisationStates[platformOrganisationId] = OrganisationLifecycleState.ACTIVE
        store.branchStates[platformOrganisationId to branchId] =
            BranchLifecycleState.PENDING_APPROVAL

        assertFailsWith<ResourceNotFoundException> {
            branches.createDraft(
                createCommand(ActingScope.PLATFORM).copy(organisationId = platformOrganisationId),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.submitForApproval(
                SubmitBranchForApprovalCommand(
                    platformOrganisationId,
                    branchId,
                    null,
                    platformMaker,
                    uuidV7(),
                    ActingScope.PLATFORM,
                ),
            )
        }
        assertFailsWith<ResourceNotFoundException> {
            branches.activate(
                activateCommand(
                    branchId,
                    platformChecker,
                ).copy(organisationId = platformOrganisationId),
            )
        }
        verify(permissionGuard).requirePlatformPermission(platformChecker, "branch.approve")
    }

    @Test
    fun `the platform checker is closed once the tenant has an active branch of its own`() {
        val branchId = pendingPlatformBranch()
        store.branchCreators[organisationId to branchId] = uuidV7()
        val ownBranch = uuidV7()
        store.branchStates[organisationId to ownBranch] = BranchLifecycleState.ACTIVE
        store.branchCreators[organisationId to ownBranch] = uuidV7()

        val error =
            assertFailsWith<ConflictException> {
                branches.activate(activateCommand(branchId, platformChecker))
            }
        assertEquals(LifecycleErrorCodes.PLATFORM_CHECKER_CLOSED, error.code)
        assertFailsWith<ConflictException> {
            branches.submitForApproval(
                SubmitBranchForApprovalCommand(
                    organisationId,
                    branchId,
                    null,
                    platformChecker,
                    uuidV7(),
                    ActingScope.PLATFORM,
                ),
            )
        }
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
        // The tenant's own checker is not bounded.
        branches.activate(
            activateCommand(branchId, platformChecker).copy(scope = ActingScope.TENANT),
        )
    }

    @Test
    fun `the bootstrap head office does not close the platform checker`() {
        val branchId = pendingPlatformBranch()
        val headOffice = uuidV7()
        store.branchStates[organisationId to headOffice] = BranchLifecycleState.ACTIVE
        store.branchCreators[organisationId to headOffice] = SystemActor.ID

        branches.activate(activateCommand(branchId, platformChecker))

        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `platform branch creation is not bounded by the tenant's own branches`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        val ownBranch = uuidV7()
        store.branchStates[organisationId to ownBranch] = BranchLifecycleState.ACTIVE
        store.branchCreators[organisationId to ownBranch] = uuidV7()

        branches.createDraft(createCommand(ActingScope.PLATFORM))
    }

    @Test
    fun `platform activation locks the tenant before it counts the tenant's own branches`() {
        val branchId = pendingPlatformBranch()
        store.branchCreators[organisationId to branchId] = platformMaker
        store.windowCalls.clear()

        branches.activate(activateCommand(branchId, platformChecker))

        // The lock serialises two platform checkers of one tenant (#223, ADR 0028 point 8).
        assertEquals(
            listOf("lock:$organisationId", "count:$organisationId"),
            store.windowCalls.filterNot { it.startsWith("creator:") },
        )
    }

    @Test
    fun `platform submission locks the tenant before it counts the tenant's own branches`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        val branchId = uuidV7()
        store.branchStates[organisationId to branchId] = BranchLifecycleState.DRAFT
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")

        branches.submitForApproval(
            SubmitBranchForApprovalCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = platformMaker,
                requestId = uuidV7(),
                scope = ActingScope.PLATFORM,
            ),
        )

        assertEquals(listOf("lock:$organisationId", "count:$organisationId"), store.windowCalls)
    }

    @Test
    fun `the tenant's own branch checker locks the tenant before it reads the branch maker`() {
        val branchId = pendingPlatformBranch()
        store.windowCalls.clear()

        branches.activate(
            activateCommand(branchId, platformChecker).copy(scope = ActingScope.TENANT),
        )

        // The same lock as the platform checker's, so a platform checker of the same tenant
        // waits for this activation and counts what it committed (#250, ADR 0028 point 8). The
        // tenant's own checker is not bounded, so it counts nothing.
        assertEquals("lock:$organisationId", store.windowCalls.first())
        assertEquals(1, store.windowCalls.count { it.startsWith("lock:") })
        assertTrue(store.windowCalls.contains("creator:$branchId"))
        assertTrue(store.windowCalls.none { it.startsWith("count:") })
        assertEquals(
            BranchLifecycleState.ACTIVE,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `a tenant branch checker without the permission is refused before it takes any lock`() {
        val branchId = pendingPlatformBranch()
        doThrow(MissingPermissionException("branch.approve"))
            .whenever(permissionGuard)
            .requireBranchPermission(platformChecker, organisationId, branchId, "branch.approve")
        store.windowCalls.clear()

        assertFailsWith<MissingPermissionException> {
            branches.activate(
                activateCommand(branchId, platformChecker).copy(scope = ActingScope.TENANT),
            )
        }

        // Permission first: an unauthorised caller never holds the tenant's row lock.
        assertEquals(emptyList(), store.windowCalls)
        assertEquals(
            BranchLifecycleState.PENDING_APPROVAL,
            lifecyclePersistence.branches.getValue(organisationId to branchId).state,
        )
    }

    @Test
    fun `the tenant's own branch submission takes no lock`() {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        val branchId = uuidV7()
        store.branchStates[organisationId to branchId] = BranchLifecycleState.DRAFT
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.DRAFT, "BRANCH")

        branches.submitForApproval(
            SubmitBranchForApprovalCommand(
                organisationId = organisationId,
                branchId = branchId,
                actorId = platformMaker,
                requestId = uuidV7(),
            ),
        )

        // A submission does not change the tenant's ACTIVE branch count, so it needs no lock.
        assertTrue(store.windowCalls.none { it.startsWith("lock:") })
    }

    private fun createCommand(scope: ActingScope) =
        CreateBranchCommand(
            organisationId = organisationId,
            branchCode = "BR-PLATFORM",
            branchName = "Platform Branch",
            branchType = "OPERATIONAL",
            timezone = "UTC",
            requestedBy = platformMaker,
            scope = scope,
        )

    private fun activateCommand(
        branchId: UUID,
        actorId: UUID,
    ) = ActivateBranchCommand(
        organisationId = organisationId,
        branchId = branchId,
        actorId = actorId,
        requestId = uuidV7(),
        scope = ActingScope.PLATFORM,
    )

    private fun amended(
        branchId: UUID,
        actorId: UUID,
    ) {
        store.branchAmenders += Triple(organisationId, branchId, actorId)
    }

    private fun pendingPlatformBranch(): UUID {
        store.organisationStates[organisationId] = OrganisationLifecycleState.ACTIVE
        lifecyclePersistence.organisations[organisationId] =
            aggregate(organisationId, OrganisationLifecycleState.ACTIVE, "ORGANISATION")
        val branchId = branches.createDraft(createCommand(ActingScope.PLATFORM)).branchId
        lifecyclePersistence.branches[organisationId to branchId] =
            aggregate(branchId, BranchLifecycleState.PENDING_APPROVAL, "BRANCH")
        store.branchStates[organisationId to branchId] = BranchLifecycleState.PENDING_APPROVAL
        return branchId
    }
}

private fun req(text: String) = Reason.required(text)

private fun opt(text: String) = DecisionRemark.optional(text)

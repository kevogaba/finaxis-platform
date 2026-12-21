package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.LifecycleAggregate
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Order of the organisation lock in every provisioning decision (issue #204). Each use case that
 * judges the bootstrap record or the organisation's state and then writes must take the
 * organisation lock before its first read of either, so that what it judged is what it writes
 * over. The interleaving itself is proved against Postgres in
 * `TenantApprovalReturnRaceIntegrationTests`; this pins the order for the paths that test cannot
 * hold still, return and reject among them.
 */
class OrganisationProvisioningLockOrderTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecyclePersistence = BootstrapLifecycleFake()
    private val transitionLogs = BootstrapTransitionLogCapture()
    private val store = spy(BootstrapProvisioningFake(lifecyclePersistence))
    private val adminBootstrapStore = spy(FakeInitialAdminBootstrapStore())
    private val bindings = mock(TenantRegulatoryBindings::class.java)

    /**
     * Every call that matters to the approval and rejection order, in the order it happened: the
     * organisation's FSM transitions (`ORGANISATION:<transition>`), the business date write and
     * each binding act. Branch and membership transitions are not recorded.
     */
    private val events = mutableListOf<String>()
    private val organisations =
        OrganisationProvisioningService(
            FoundationLifecycleService(
                TransitionExecutor(clock, recordingLogs(), BootstrapEventCapture()),
                lifecyclePersistence,
                lifecyclePersistence,
                lifecyclePersistence,
                AuditService(BootstrapAuditCapture(), clock),
            ),
            store,
            store,
            store,
            store,
            AuditService(BootstrapAuditCapture(), clock),
            adminBootstrapStore,
            mock(InitialAdministratorBootstrapService::class.java),
            mock(PermissionGuard::class.java),
            clock,
            tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true },
            bindings = bindings,
            configurationChanges = CapturedConfigurationChanges(),
        )

    init {
        doAnswer {
            events += "business_date"
            it.callRealMethod()
        }.whenever(store).ensureBusinessDate(any(), any(), any())
        doAnswer { events += "bindings.activateForApproval" }
            .whenever(bindings)
            .activateForApproval(any(), any(), any(), any())
        doAnswer { events += "bindings.rejectWithDraft" }
            .whenever(bindings)
            .rejectWithDraft(any(), any(), any())
    }

    @Test
    fun `approve locks the organisation before it reads the bootstrap record`() {
        val organisationId = pendingTenant()

        organisations.approveProvisioning(
            ApproveOrganisationProvisioningCommand(organisationId, actorId = uuidV7()),
        )

        inOrder(store, adminBootstrapStore).apply {
            verify(store).lockOrganisation(organisationId)
            verify(adminBootstrapStore).find(organisationId)
        }
    }

    @Test
    fun `return locks the organisation before it reads the bootstrap record`() {
        val organisationId = pendingTenant()

        organisations.returnForChanges(
            ReturnOrganisationForChangesCommand(organisationId, Reason.required("Typo."), uuidV7()),
        )

        inOrder(store, adminBootstrapStore).apply {
            verify(store).lockOrganisation(organisationId)
            verify(adminBootstrapStore).find(organisationId)
        }
    }

    @Test
    fun `amend locks the organisation, then judges the pack, then amends the draft`() {
        val organisationId = draftTenant()
        val amender = uuidV7()

        organisations.amendDraft(amendCommand(organisationId, amender, packCode = "KE-SASRA-NWDT"))

        inOrder(store, bindings).apply {
            verify(store).lockOrganisation(organisationId)
            verify(bindings).proposeForDraft(organisationId, "KE", "KE-SASRA-NWDT", amender)
            verify(store).amendDraft(any())
        }
    }

    @Test
    fun `approve starts provisioning, opens the business date, binds, then activates`() {
        val organisationId = pendingTenant()

        organisations.approveProvisioning(
            ApproveOrganisationProvisioningCommand(organisationId, actorId = uuidV7()),
        )

        assertEquals(
            listOf(
                "ORGANISATION:START_PROVISIONING",
                "business_date",
                "bindings.activateForApproval",
                "ORGANISATION:ACTIVATE",
            ),
            events.filter {
                it.startsWith("ORGANISATION:") || it == "business_date" ||
                    it.startsWith("bindings.")
            },
        )
    }

    @Test
    fun `reject transitions the organisation, then rejects its binding`() {
        val organisationId = pendingTenant()

        organisations.rejectProvisioning(
            RejectOrganisationProvisioningCommand(
                organisationId,
                Reason.required("No."),
                actorId = uuidV7(),
            ),
        )

        assertEquals(
            listOf("ORGANISATION:REJECT", "bindings.rejectWithDraft"),
            events.filter { it.startsWith("ORGANISATION:") || it.startsWith("bindings.") },
        )
    }

    @Test
    fun `return, suspend, reactivate and deprovision never touch the binding`() {
        val returned = pendingTenant()
        organisations.returnForChanges(
            ReturnOrganisationForChangesCommand(returned, Reason.required("Typo."), uuidV7()),
        )
        val active = tenantIn(OrganisationLifecycleState.ACTIVE)
        organisations.suspend(
            SuspendOrganisationCommand(active, Reason.required("Pause."), uuidV7()),
        )
        val suspended = tenantIn(OrganisationLifecycleState.SUSPENDED)
        organisations.reactivate(ReactivateOrganisationCommand(suspended, actorId = uuidV7()))
        val deprovisioned = tenantIn(OrganisationLifecycleState.ACTIVE)
        organisations.deprovision(
            DeprovisionOrganisationCommand(deprovisioned, Reason.required("Wind down."), uuidV7()),
        )

        verifyNoInteractions(bindings)
    }

    @Test
    fun `reject locks the organisation before it rewrites the bootstrap record`() {
        val organisationId = pendingTenant()

        organisations.rejectProvisioning(
            RejectOrganisationProvisioningCommand(
                organisationId,
                Reason.required("No."),
                actorId = uuidV7(),
            ),
        )

        inOrder(store, adminBootstrapStore).apply {
            verify(store).lockOrganisation(organisationId)
            verify(adminBootstrapStore).find(organisationId)
            verify(store).hasAmendedOrganisation(any(), any())
            verify(adminBootstrapStore).reject(organisationId)
        }
    }

    @Test
    fun `approve locks the organisation before it reads who amended the tenant`() {
        val organisationId = pendingTenant()

        organisations.approveProvisioning(
            ApproveOrganisationProvisioningCommand(organisationId, actorId = uuidV7()),
        )

        // The amender rule (#221) is judged on what the lock holds still, as the maker rule is.
        inOrder(store).apply {
            verify(store).lockOrganisation(organisationId)
            verify(store).hasAmendedOrganisation(any(), any())
        }
    }

    @Test
    fun `submit locks the organisation before it validates what it submits`() {
        val organisationId = draftTenant()
        val submitter = uuidV7()

        organisations.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = submitter),
        )

        inOrder(store, adminBootstrapStore).apply {
            verify(store).lockOrganisation(organisationId)
            verify(store).hasRequiredMetadata(organisationId)
            verify(adminBootstrapStore).find(organisationId)
            verify(adminBootstrapStore).submit(organisationId, submitter)
        }
    }

    @Test
    fun `amend locks the organisation before it reads the state it requires`() {
        val organisationId = draftTenant()

        organisations.amendDraft(
            AmendOrganisationDraftCommand(
                packCode = null,
                organisationId = organisationId,
                tenantCode = "amended-tenant",
                displayName = "Amended Tenant",
                legalName = null,
                registrationNumber = null,
                countryCode = "KE",
                baseCurrencyCode = "KES",
                timezone = "Africa/Nairobi",
                actorId = uuidV7(),
                requestId = uuidV7(),
                admin = administrator(),
            ),
        )

        inOrder(store).apply {
            verify(store).lockOrganisation(organisationId)
            verify(store).lifecycleState(organisationId)
            verify(store).amendDraft(any())
        }
    }

    private fun pendingTenant(): UUID =
        draftTenant().also { organisationId ->
            organisations.submitForApproval(
                SubmitOrganisationForApprovalCommand(organisationId, actorId = uuidV7()),
            )
            clearInvocations(store, adminBootstrapStore, bindings)
            events.clear()
        }

    /**
     * A tenant already in [state], with the lifecycle and store views of it agreeing and every
     * prerequisite of reactivation in place (settings, business date, active head office, the
     * reference sequences and the default roles), so only the lifecycle decides the call.
     */
    private fun tenantIn(state: OrganisationLifecycleState): UUID {
        val organisationId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            LifecycleAggregate(organisationId, state, "ORGANISATION", organisationId, 0)
        store.organisationStates[organisationId] = state
        store.metadataComplete += organisationId
        store.businessDates[organisationId] = LocalDate.of(2026, 7, 14)
        store.saveSettings(
            organisationId,
            listOf(StoredSetting("settings.operational", "true", "STRING", false)),
            uuidV7(),
        )
        store.ensureHeadOfficeDraft(organisationId)
        val headOffice = checkNotNull(store.headOfficeIds[organisationId])
        lifecyclePersistence.branches[organisationId to headOffice] =
            LifecycleAggregate(headOffice, BranchLifecycleState.ACTIVE, "BRANCH", headOffice, 0)
        store.createDefaultReferenceSequences(organisationId)
        store.createDefaultRoles(organisationId)
        return organisationId
    }

    private fun recordingLogs() =
        TransitionLogRepository { log ->
            if (log.aggregateType == "ORGANISATION") events += "ORGANISATION:${log.transition}"
            transitionLogs.save(log)
        }

    private fun amendCommand(
        organisationId: UUID,
        actorId: UUID,
        packCode: String?,
    ) = AmendOrganisationDraftCommand(
        packCode = packCode,
        organisationId = organisationId,
        tenantCode = "amended-tenant",
        displayName = "Amended Tenant",
        legalName = null,
        registrationNumber = null,
        countryCode = "KE",
        baseCurrencyCode = "KES",
        timezone = "Africa/Nairobi",
        actorId = actorId,
        requestId = uuidV7(),
        admin = administrator(),
    )

    private fun draftTenant(): UUID {
        val organisationId = uuidV7()
        lifecyclePersistence.organisations[organisationId] =
            LifecycleAggregate(
                organisationId,
                OrganisationLifecycleState.DRAFT,
                "ORGANISATION",
                organisationId,
                0,
            )
        store.metadataComplete += organisationId
        store.businessDates[organisationId] = LocalDate.of(2026, 7, 14)
        adminBootstrapStore.createDraft(organisationId, administrator(), uuidV7())
        store.organisationStates[organisationId] = OrganisationLifecycleState.DRAFT
        clearInvocations(store, adminBootstrapStore)
        return organisationId
    }

    private fun administrator() =
        InitialAdministratorDraft(
            email = "admin@test.com",
            username = "admin",
            displayName = "Admin",
            phoneE164 = null,
            sendApplicationInvite = false,
        )
}

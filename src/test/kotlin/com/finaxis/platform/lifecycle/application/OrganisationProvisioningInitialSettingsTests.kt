package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ConfigurationChangeKind
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A draft's initial settings are recorded in the configuration log, one change per key, by the
 * requester, in the draft's own transaction (regulatory follow-up 2; #504, ADR 0060 D9). The
 * collaborators are mocks; the rows the transaction commits are proven by
 * `TenantProvisioningConfigurationChangeIntegrationTests`.
 */
class OrganisationProvisioningInitialSettingsTests {
    private val clock = Clock.fixed(Instant.parse("2026-07-14T10:00:00Z"), ZoneOffset.UTC)
    private val lifecycleStore = mock(OrganisationLifecycleProvisioningStore::class.java)
    private val queryStore = mock(OrganisationQueryStore::class.java)
    private val bindings = mock(TenantRegulatoryBindings::class.java)
    private val changes = CapturedConfigurationChanges()
    private val organisationId = uuidV7()
    private val requester = uuidV7()

    private val organisations =
        OrganisationProvisioningService(
            mock(FoundationLifecycleService::class.java),
            lifecycleStore,
            mock(OrganisationBootstrapStore::class.java),
            mock(OrganisationAccessStore::class.java),
            queryStore,
            mock(AuditService::class.java),
            mock(InitialAdministratorBootstrapStore::class.java),
            mock(InitialAdministratorBootstrapService::class.java),
            mock(PermissionGuard::class.java),
            clock,
            tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true },
            bindings = bindings,
            configurationChanges = changes,
        )

    @Test
    fun `each initial setting is recorded once, as an addition by the requester`() {
        whenever(lifecycleStore.createDraft(any())).thenReturn(organisationId)

        organisations.createDraft(draft(initialSettings = INITIAL_SETTINGS))

        assertEquals(INITIAL_SETTINGS.size, changes.changes.size)
        INITIAL_SETTINGS.keys.forEach { key ->
            val change = changes.changes.single { it.columns.single().column == key }
            assertEquals(organisationId, change.organisationId)
            assertEquals(requester, change.actorId)
            assertEquals(organisationId, change.entityId)
            assertEquals("lifecycle", change.module)
            assertEquals("TENANT_SETTING", change.entityType)
            assertEquals("organisation_setting", change.tableAffected)
            assertEquals(null, change.approvedBy)
            val column = change.columns.single()
            assertEquals(ConfigurationChangeKind.ADD, column.kind)
            assertEquals(null, column.oldValue)
            assertEquals(INITIAL_SETTINGS.getValue(key), column.newValue)
            assertEquals(false, column.sensitive)
        }
    }

    @Test
    fun `a draft without initial settings records no configuration change`() {
        whenever(lifecycleStore.createDraft(any())).thenReturn(organisationId)

        organisations.createDraft(draft(initialSettings = emptyMap()))

        assertEquals(emptyList(), changes.changes)
    }

    @Test
    fun `base currency is not a stored setting, so it is not recorded`() {
        whenever(lifecycleStore.createDraft(any())).thenReturn(organisationId)

        organisations.createDraft(draft(initialSettings = mapOf("base_currency" to "KES")))

        assertEquals(emptyList(), changes.changes)
    }

    @Test
    fun `a draft cannot turn off a switch that is on by default`() {
        listOf(
            "require_maker_checker_for_user_invites",
            "require_maker_checker_for_branch_creation",
        ).forEach { key ->
            val refusal =
                assertFailsWith<ConflictException> {
                    organisations.createDraft(draft(initialSettings = mapOf(key to "false")))
                }
            assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, refusal.code)
        }
        verify(lifecycleStore, never()).createDraft(any())
    }

    @Test
    fun `a draft may store the period-close switch off, which it already is`() {
        whenever(lifecycleStore.createDraft(any())).thenReturn(organisationId)

        organisations.createDraft(
            draft(mapOf("require_maker_checker_for_period_close" to "false")),
        )

        assertEquals(1, changes.changes.size)
    }

    private fun draft(initialSettings: Map<String, String>) =
        CreateOrganisationDraftCommand(
            tenantCode = "settings-${uuidV7()}",
            displayName = "Settings Organisation",
            legalName = "Settings Organisation Limited",
            registrationNumber = "SET-${uuidV7()}",
            countryCode = "KE",
            baseCurrencyCode = "KES",
            timezone = "Africa/Nairobi",
            packCode = TestRegulatoryPacks.KENYA,
            initialSettings = initialSettings,
            requestedBy = requester,
        )

    private companion object {
        val INITIAL_SETTINGS =
            mapOf(
                "default_timezone" to "Africa/Nairobi",
                "require_maker_checker_for_branch_creation" to "true",
            )
    }
}

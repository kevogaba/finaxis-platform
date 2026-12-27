package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeKind
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.audit.ConfigurationValues
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.mockito.kotlin.mock
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The class is over LargeClass's 599-line limit (it was before the sensitive-read cases were
// added); splitting it is a separate change, so the rule is suppressed as in the other large tests.
@Suppress("LargeClass")
class TenantSettingsServiceTests {
    private val lifecycleStore = FakeLifecycleStoreForSettings()
    private val settingsStore = FakeSettingsStore()
    private val guard = FakePermissionGuard()
    private val auditEvents = RecordingAuditRepository()
    private val clock = Clock.fixed(Instant.parse("2026-07-17T10:15:30Z"), ZoneOffset.UTC)
    private val auditService = AuditService(auditEvents, clock)
    private val organisations = FakeBootstrapStore()
    private val configurationChanges = RecordingConfigurationChangeRecorder()
    private val service =
        TenantSettingsService(
            lifecycleStore,
            settingsStore,
            organisations,
            guard,
            auditService,
            configurationChanges,
            TenantSettingDefinitions(listOf(ProbeSwitch())),
            mock(),
        )

    private val organisationId = uuidV7()
    private val actorId = uuidV7()

    private fun activate() {
        lifecycleStore.states[organisationId] = OrganisationLifecycleState.ACTIVE
    }

    @Test
    fun `base_currency is a read-only mirror, so createOrUpdate refuses it before any write`() {
        // The organisation's base_currency_code is the column the ledger reads. A setting row
        // could only ever disagree with it, so the write is refused outright, with nothing
        // stored or audited.
        activate()
        organisations.currency[organisationId] = "KES"

        val failure =
            assertFailsWith<InvalidOperationException> {
                service.createOrUpdate(
                    CreateOrUpdateTenantSettingCommand(
                        organisationId,
                        "base_currency",
                        "USD",
                        actorId,
                    ),
                )
            }

        assertEquals(BASE_CURRENCY_MIRROR_DETAIL, failure.safeDetail)
        assertNull(settingsStore.stored(organisationId, "base_currency"))
        assertEquals(0, auditEvents.saved.size)
    }

    @Test
    fun `base_currency is a read-only mirror, so deactivate refuses it and closes nothing`() {
        activate()
        organisations.currency[organisationId] = "KES"
        settingsStore.put(organisationId, StoredSetting("base_currency", "KES", "CURRENCY", false))

        val failure =
            assertFailsWith<InvalidOperationException> {
                service.deactivate(
                    DeactivateTenantSettingCommand(organisationId, "base_currency", actorId),
                )
            }

        assertEquals(BASE_CURRENCY_MIRROR_DETAIL, failure.safeDetail)
        assertEquals("KES", settingsStore.stored(organisationId, "base_currency")?.value)
        assertEquals(0, auditEvents.saved.size)
    }

    @Test
    fun `get of base_currency shows the organisation column, not a stale stored row`() {
        activate()
        organisations.currency[organisationId] = "USD"
        settingsStore.put(organisationId, StoredSetting("base_currency", "KES", "CURRENCY", false))

        val view = service.get(GetTenantSettingQuery(organisationId, "base_currency", actorId))

        assertEquals("USD", view.value)
        assertEquals("CURRENCY", view.valueType)
    }

    @Test
    fun `get of base_currency does not read the stored row it ignores`() {
        activate()
        organisations.currency[organisationId] = "USD"
        settingsStore.put(organisationId, StoredSetting("base_currency", "KES", "CURRENCY", false))

        service.get(GetTenantSettingQuery(organisationId, "base_currency", actorId))

        assertFalse(
            settingsStore.readKeys.contains("base_currency"),
            "a read of the mirror key must not touch the stored row it ignores",
        )
    }

    @Test
    fun `list shows base_currency from the organisation column`() {
        activate()
        organisations.currency[organisationId] = "EUR"
        settingsStore.put(organisationId, StoredSetting("base_currency", "KES", "CURRENCY", false))

        val page = service.list(ListTenantSettingsQuery(organisationId, actorId))

        assertEquals("EUR", page.items.single { it.key == "base_currency" }.value)
    }

    @Test
    fun `settings operational is hidden from list and refused by get as an unknown key`() {
        // The platform writes this marker at approval; it is not a tenant setting, so it counts
        // toward nothing and reads as no key at all.
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("settings.operational", "true", "STRING", false),
        )

        val page = service.list(ListTenantSettingsQuery(organisationId, actorId))
        // The catalogue's keys and the one switch this test declares.
        assertEquals(TenantSettingCatalog.keys().size + 1L, page.totalItems)
        assertFalse(page.items.any { it.key == "settings.operational" })

        assertFailsWith<InvalidOperationException> {
            service.get(GetTenantSettingQuery(organisationId, "settings.operational", actorId))
        }
    }

    @Test
    fun `an unset platform-only setting lists as null, not as the redaction mask`() {
        activate()
        guard.deny(PLATFORM_ORG_ID, "tenant_setting.manage_platform")

        val page = service.list(ListTenantSettingsQuery(organisationId, actorId))

        assertNull(page.items.single { it.key == "audit_retention_days" }.value)
    }

    @Test
    fun `an unset setting is marked default and a stored one is not`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("require_maker_checker_for_user_invites", "false", "BOOLEAN", false),
        )

        val items =
            service
                .list(ListTenantSettingsQuery(organisationId, actorId))
                .items
                .associateBy { it.key }

        // Unset: the catalogue default is shown and flagged as such.
        val unset = items.getValue("require_maker_checker_for_branch_creation")
        assertEquals("true", unset.value)
        assertTrue(unset.isDefault)
        // Stored: an explicit value, even one equal to what the default would be.
        val stored = items.getValue("require_maker_checker_for_user_invites")
        assertEquals("false", stored.value)
        assertFalse(stored.isDefault)
    }

    @Test
    fun `every catalogue setting lists its label description and group`() {
        activate()

        val items = service.list(ListTenantSettingsQuery(organisationId, actorId)).items

        items.forEach {
            assertTrue(!it.label.isNullOrBlank(), "${it.key} label")
            assertTrue(!it.description.isNullOrBlank(), "${it.key} description")
            assertTrue(!it.group.isNullOrBlank(), "${it.key} group")
        }
        assertEquals(
            "Approvals",
            items.single { it.key == "require_maker_checker_for_user_invites" }.group,
        )
    }

    @Test
    fun `a stored key outside the catalogue has no metadata and is not a default`() {
        activate()
        settingsStore.put(organisationId, StoredSetting("legacy.flag", "x", "STRING", false))

        val extra =
            service
                .list(ListTenantSettingsQuery(organisationId, actorId))
                .items
                .single { it.key == "legacy.flag" }

        assertNull(extra.label)
        assertNull(extra.description)
        assertNull(extra.group)
        assertFalse(extra.isDefault)
    }

    @Test
    fun `createOrUpdate rejects an inactive organisation`() {
        lifecycleStore.states[organisationId] = OrganisationLifecycleState.SUSPENDED
        assertFailsWith<ConflictException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId,
                    "base_currency",
                    "KES",
                    actorId,
                ),
            )
        }
    }

    @Test
    fun `createOrUpdate rejects an unknown key`() {
        activate()
        assertFailsWith<InvalidOperationException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(organisationId, "bogus", "x", actorId),
            )
        }
    }

    @Test
    fun `createOrUpdate requires settings-update permission for a normal setting`() {
        activate()
        guard.deny(organisationId, "settings.update")
        assertFailsWith<SecurityException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId,
                    "default_timezone",
                    "Africa/Nairobi",
                    actorId,
                ),
            )
        }
    }

    @Test
    fun `base_currency is forbidden without settings-update, before the mirror answer`() {
        // The permission check precedes the mirror refusal on both write paths, so a caller who may
        // not write learns nothing: it gets the same 403 it gets for any key, never the 422 that
        // would tell it the key is a read-only mirror.
        activate()
        organisations.currency[organisationId] = "KES"
        guard.deny(organisationId, "settings.update")

        assertFailsWith<SecurityException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(organisationId, "base_currency", "USD", actorId),
            )
        }
        assertFailsWith<SecurityException> {
            service.deactivate(
                DeactivateTenantSettingCommand(organisationId, "base_currency", actorId),
            )
        }
    }

    @Test
    fun `switching the scheduled advance on needs business-date advance and off does not`() {
        activate()
        guard.deny(organisationId, "business_date.advance")
        val key = "business_date_auto_advance_enabled"

        assertFailsWith<SecurityException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(organisationId, key, "TRUE", actorId),
            )
        }
        assertEquals(null, settingsStore.stored(organisationId, key))

        // Turning it off takes authority away, so settings.update alone is enough.
        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(organisationId, key, "false", actorId),
        )
        assertEquals("false", settingsStore.stored(organisationId, key)?.value)
    }

    @Test
    fun `createOrUpdate persists and audits a normal setting`() {
        activate()
        val view =
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId,
                    "default_timezone",
                    " Africa/Nairobi ",
                    actorId,
                ),
            )
        assertEquals("Africa/Nairobi", view.value)
        assertEquals(
            "Africa/Nairobi",
            settingsStore.stored(organisationId, "default_timezone")?.value,
        )
        assertEquals(1, auditEvents.saved.count { it.action == "settings.update" })
    }

    @Test
    fun `a write records the setting's change through the recorder`() {
        activate()

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "default_timezone",
                "Africa/Nairobi",
                actorId,
            ),
        )

        val change = configurationChanges.recorded.single()
        assertEquals("organisation_setting", change.tableAffected)
        assertEquals(organisationId, change.entityId)
        val column = change.columns.single()
        assertEquals("default_timezone", column.column)
        assertEquals(ConfigurationChangeKind.ADD, column.kind)
    }

    @Test
    fun `a refused write records no configuration change`() {
        activate()
        organisations.currency[organisationId] = "KES"

        assertFailsWith<InvalidOperationException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(organisationId, "base_currency", "USD", actorId),
            )
        }

        assertEquals(emptyList(), configurationChanges.recorded)
    }

    @Test
    fun `an ordinary write cannot turn a declared switch off, but can turn it on`() {
        activate()
        val key = ProbeSwitch().key

        val refusal =
            assertFailsWith<ConflictException> {
                service.createOrUpdate(
                    CreateOrUpdateTenantSettingCommand(organisationId, key, " FALSE ", actorId),
                )
            }

        assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, refusal.code)
        assertEquals(null, settingsStore.currentSetting(organisationId, key))
        assertEquals(emptyList(), configurationChanges.recorded)
        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(organisationId, key, "true", actorId),
        )
        assertEquals("true", settingsStore.currentSetting(organisationId, key)?.value)
        assertEquals(listOf(organisationId), lifecycleStore.locked.distinct())
        assertEquals(AuditSeverity.HIGH, auditEvents.saved.last().severity)
    }

    @Test
    fun `no plain write turns off a switch that is on by default`() {
        activate()
        listOf(
            TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY,
            TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY,
        ).forEach { key ->
            assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, put(key, "false"))
            assertEquals(null, settingsStore.stored(organisationId, key), key)

            assertEquals(null, put(key, "true"))
            assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, put(key, "false"))
            // Deleting a switch that is on by default leaves it on.
            service.deactivate(DeactivateTenantSettingCommand(organisationId, key, actorId))
        }
    }

    @Test
    fun `period close is refused only the writes that take it from on to off`() {
        activate()
        val key = TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY

        // Off already, so storing false or deleting changes nothing.
        assertEquals(null, put(key, "false"))
        service.deactivate(DeactivateTenantSettingCommand(organisationId, key, actorId))
        assertEquals(null, put(key, "true"))

        assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, put(key, "false"))
        val refusal =
            assertFailsWith<ConflictException> {
                service.deactivate(DeactivateTenantSettingCommand(organisationId, key, actorId))
            }
        assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, refusal.code)
        assertEquals("true", settingsStore.stored(organisationId, key)?.value)
    }

    @Test
    fun `storing false again over an approved off changes nothing and is allowed`() {
        activate()
        val key = TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY
        settingsStore.put(organisationId, StoredSetting(key, "false", "BOOLEAN", false))

        assertEquals(null, put(key, "false"))
    }

    /** Writes [key], returning the refusal's code, or null when the write was accepted. */
    private fun put(
        key: String,
        value: String,
    ): String? =
        try {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(organisationId, key, value, actorId),
            )
            null
        } catch (ex: ConflictException) {
            ex.code
        }

    @Test
    fun `changing a maker-checker switch is audited HIGH and another setting is not`() {
        activate()
        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "require_maker_checker_for_branch_creation",
                "true",
                actorId,
            ),
        )
        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "default_timezone",
                "Africa/Nairobi",
                actorId,
            ),
        )

        val severities =
            auditEvents.saved
                .filter { it.action == "settings.update" }
                .associate { it.resourceId to it.severity }
        assertEquals(
            AuditSeverity.HIGH,
            severities["require_maker_checker_for_branch_creation"],
        )
        assertEquals(AuditSeverity.INFO, severities["default_timezone"])
    }

    @Test
    fun `a maker-checker switch change locks the organisation and another setting does not`() {
        activate()
        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "require_maker_checker_for_user_invites",
                "true",
                actorId,
            ),
        )
        service.deactivate(
            DeactivateTenantSettingCommand(
                organisationId,
                "require_maker_checker_for_user_invites",
                actorId,
            ),
        )
        assertEquals(listOf(organisationId, organisationId), lifecycleStore.locked)

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "default_timezone",
                "Africa/Nairobi",
                actorId,
            ),
        )
        assertEquals(2, lifecycleStore.locked.size)
    }

    @Test
    fun `createOrUpdate requires platform permission for a platform-only setting`() {
        activate()
        guard.deny(PLATFORM_ORG_ID, "tenant_setting.manage_platform")
        assertFailsWith<SecurityException> {
            service.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId,
                    "audit_retention_days",
                    "30",
                    actorId,
                ),
            )
        }
    }

    @Test
    fun `get redacts a sensitive setting value`() {
        activate()
        settingsStore.put(organisationId, StoredSetting("some_secret", "hunter2", "STRING", true))
        val view = service.get(GetTenantSettingQuery(organisationId, "some_secret", actorId))
        assertEquals("***REDACTED***", view.value)
    }

    @Test
    fun `get masks a stored sensitive row whose catalogue key is not sensitive`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("default_timezone", "Africa/Nairobi", "TIMEZONE", sensitive = true),
        )

        val view = service.get(GetTenantSettingQuery(organisationId, "default_timezone", actorId))

        assertEquals(ConfigurationValues.MASK, view.value)
        assertTrue(view.sensitive)
    }

    @Test
    fun `get returns null value for an unset catalog key`() {
        activate()
        assertNull(
            service.get(GetTenantSettingQuery(organisationId, "default_timezone", actorId)).value,
        )
    }

    @Test
    fun `get requires settings-view permission`() {
        activate()
        guard.deny(organisationId, "settings.view")

        assertFailsWith<SecurityException> {
            service.get(GetTenantSettingQuery(organisationId, "base_currency", actorId))
        }
    }

    @Test
    fun `get of an unknown key is refused as forbidden before the key is judged when denied`() {
        activate()
        guard.deny(organisationId, "settings.view")

        assertFailsWith<SecurityException> {
            service.get(GetTenantSettingQuery(organisationId, "no_such_key", actorId))
        }
    }

    @Test
    fun `get of an unknown key is invalid when the caller may read settings`() {
        activate()

        assertFailsWith<InvalidOperationException> {
            service.get(GetTenantSettingQuery(organisationId, "no_such_key", actorId))
        }
    }

    @Test
    fun `list requires settings-view permission`() {
        activate()
        guard.deny(organisationId, "settings.view")

        assertFailsWith<SecurityException> {
            service.list(ListTenantSettingsQuery(organisationId, actorId))
        }
    }

    @Test
    fun `list masks platform-only values without platform permission`() {
        activate()
        guard.deny(PLATFORM_ORG_ID, "tenant_setting.manage_platform")
        settingsStore.put(
            organisationId,
            StoredSetting("audit_retention_days", "30", "INT", false),
        )

        val page = service.list(ListTenantSettingsQuery(organisationId, actorId))

        assertEquals("***REDACTED***", page.items.single { it.key == "audit_retention_days" }.value)
    }

    @Test
    fun `list returns empty page for extreme page offset`() {
        activate()

        val page =
            service.list(
                ListTenantSettingsQuery(
                    organisationId,
                    actorId,
                    page = Int.MAX_VALUE,
                    size = 100,
                ),
            )

        assertEquals(emptyList(), page.items)
        assertTrue(page.totalItems > 0)
    }

    @Test
    fun `get returns a catalog default when no stored row exists`() {
        activate()

        val view =
            service.get(
                GetTenantSettingQuery(
                    organisationId,
                    "business_date_auto_advance_enabled",
                    actorId,
                ),
            )

        assertEquals("false", view.value)
    }

    @Test
    fun `deactivate closes the setting`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("default_timezone", "Africa/Nairobi", "TIMEZONE", false),
        )
        service.deactivate(
            DeactivateTenantSettingCommand(organisationId, "default_timezone", actorId),
        )
        assertNull(settingsStore.stored(organisationId, "default_timezone"))
    }

    @Test
    fun `deactivate records the value it closes, read under the lock not before it`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("default_timezone", "Europe/London", "TIMEZONE", false),
        )
        // A stale unlocked read would see an older value than the one actually closed.
        settingsStore.staleRead =
            StoredSetting("default_timezone", "Africa/Nairobi", "TIMEZONE", false)

        service.deactivate(
            DeactivateTenantSettingCommand(organisationId, "default_timezone", actorId),
        )

        val column =
            configurationChanges.recorded
                .single()
                .columns
                .single()
        assertEquals("Europe/London", column.oldValue)
    }

    @Test
    fun `deactivating a stored sensitive row masks it even if the catalogue is not sensitive`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("default_timezone", "Africa/Nairobi", "TIMEZONE", true),
        )

        service.deactivate(
            DeactivateTenantSettingCommand(organisationId, "default_timezone", actorId),
        )

        val column =
            configurationChanges.recorded
                .single()
                .columns
                .single()
        assertEquals(ConfigurationValues.MASK, column.oldValue)
        assertTrue(column.sensitive)
    }

    @Test
    fun `a platform-scope write runs inside the tenant's data scope`() {
        activate()

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "audit_retention_days",
                "3000",
                uuidV7(),
                platformScope = true,
            ),
        )

        assertEquals(listOf<UUID?>(organisationId), settingsStore.writeScopes)
    }

    @Test
    fun `a platform-scope deactivate, get and list read inside the tenant's data scope`() {
        activate()
        settingsStore.put(
            organisationId,
            StoredSetting("audit_retention_days", "3000", "INT", sensitive = false),
        )

        service.deactivate(
            DeactivateTenantSettingCommand(
                organisationId,
                "audit_retention_days",
                uuidV7(),
                platformScope = true,
            ),
        )
        assertEquals("lockedCurrentSetting" to organisationId, settingsStore.readScopes.last())

        settingsStore.readScopes.clear()
        service.get(GetTenantSettingQuery(organisationId, "audit_retention_days", uuidV7(), true))
        assertEquals("currentSetting" to organisationId, settingsStore.readScopes.last())

        settingsStore.readScopes.clear()
        service.list(ListTenantSettingsQuery(organisationId, uuidV7(), platformScope = true))
        assertEquals("currentSettingsList" to organisationId, settingsStore.readScopes.last())
    }

    @Test
    fun `a stored sensitive row stays masked when the catalogue no longer marks it sensitive`() {
        activate()
        val key = TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY
        settingsStore.put(
            organisationId,
            StoredSetting(key, PLAINTEXT, "BOOLEAN", sensitive = true),
        )

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(organisationId, key, "false", actorId),
        )

        assertNoPlaintextRecorded()
    }

    @Test
    fun `a stored sensitive row stays masked when a deactivation removes it`() {
        activate()
        val key = TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY
        settingsStore.put(
            organisationId,
            StoredSetting(key, PLAINTEXT, "BOOLEAN", sensitive = true),
        )

        service.deactivate(DeactivateTenantSettingCommand(organisationId, key, actorId))

        assertNoPlaintextRecorded()
    }

    private fun assertNoPlaintextRecorded() {
        val change =
            configurationChanges.recorded
                .single()
                .columns
                .single()
        assertTrue(change.sensitive)
        assertFalse(PLAINTEXT in listOf(change.oldValue, change.newValue).toString())
        val audit = auditEvents.saved.single()
        // The audit writer redacts the before-state before it persists the row.
        assertTrue("REDACTED" in audit.before.toString())
        assertFalse(PLAINTEXT in audit.before.toString())
        assertFalse(PLAINTEXT in audit.after.toString())
        assertFalse(PLAINTEXT in audit.metadata.toString())
    }

    @Test
    fun `a tenant-scope write opens no explicit data scope`() {
        activate()

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY,
                "false",
                actorId,
            ),
        )

        assertEquals(listOf<UUID?>(null), settingsStore.writeScopes)
    }

    @Test
    fun `a platform-scope write records the change under the tenant with the platform actor`() {
        activate()
        val platformActor = uuidV7()

        service.createOrUpdate(
            CreateOrUpdateTenantSettingCommand(
                organisationId,
                "audit_retention_days",
                "3000",
                platformActor,
                platformScope = true,
            ),
        )

        val change = configurationChanges.recorded.single()
        assertEquals(organisationId, change.organisationId)
        assertEquals(platformActor, change.actorId)
    }

    @Test
    fun `deactivate is a no-op when no setting is currently active`() {
        activate()

        service.deactivate(
            DeactivateTenantSettingCommand(organisationId, "default_timezone", actorId),
        )

        assertEquals(0, auditEvents.saved.size)
    }

    private companion object {
        val PLATFORM_ORG_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
        const val BASE_CURRENCY_MIRROR_DETAIL =
            "base_currency is derived from the organisation's base currency " +
                "and cannot be changed here."
    }
}

/** Collects the changes [TenantSettingsService] records, in order. */
private class RecordingConfigurationChangeRecorder : ConfigurationChangeRecorder {
    val recorded = mutableListOf<ConfigurationChange>()

    override fun record(change: ConfigurationChange) {
        recorded += change
    }
}

private class FakeLifecycleStoreForSettings : OrganisationLifecycleProvisioningStore {
    val states = mutableMapOf<UUID, OrganisationLifecycleState>()

    override fun lifecycleState(organisationId: UUID) = states[organisationId]

    val locked = mutableListOf<UUID>()

    override fun lockOrganisationShared(organisationId: UUID) = Unit

    override fun lockOrganisation(organisationId: UUID) {
        locked += organisationId
    }

    override fun createDraft(command: CreateOrganisationDraftCommand): UUID = uuidV7()

    override fun saveSettings(
        organisationId: UUID,
        settings: List<StoredSetting>,
        actorId: UUID,
    ) = Unit

    override fun hasRequiredMetadata(organisationId: UUID): Boolean = true

    override fun hasAmendedOrganisation(
        organisationId: UUID,
        actorId: UUID,
    ): Boolean = false
}

private class FakeSettingsStore : OrganisationSettingsStore {
    override fun sharedSettingValue(
        organisationId: UUID,
        key: String,
    ): String? = currentSetting(organisationId, key)?.value

    private val data = mutableMapOf<Pair<UUID, String>, StoredSetting>()

    /** The explicit tenant data scope the thread held at each write (#505, decision B). */
    val writeScopes = mutableListOf<UUID?>()

    /** The read operation and the explicit tenant data scope the thread held at each read. */
    val readScopes = mutableListOf<Pair<String, UUID?>>()

    fun put(
        organisationId: UUID,
        setting: StoredSetting,
    ) {
        data[organisationId to setting.key] = setting
    }

    fun stored(
        organisationId: UUID,
        key: String,
    ): StoredSetting? = data[organisationId to key]

    override fun currentSettings(
        organisationId: UUID,
        keys: Set<String>,
    ): Map<String, String> =
        keys.mapNotNull { key -> data[organisationId to key]?.let { key to it.value } }.toMap()

    override fun updateSettings(
        organisationId: UUID,
        updates: Map<String, String>,
        actorId: UUID,
    ) = Unit

    /** Every key [currentSetting] was asked for, in order. */
    val readKeys = mutableListOf<String>()

    /** When set, [currentSetting] answers this row instead of the stored one (a stale read). */
    var staleRead: StoredSetting? = null

    override fun currentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? {
        readScopes += "currentSetting" to TenantDataScope.current()
        readKeys += key
        return staleRead ?: data[organisationId to key]
    }

    override fun currentSettingsList(organisationId: UUID): List<StoredSetting> {
        readScopes += "currentSettingsList" to TenantDataScope.current()
        return data.filterKeys { it.first == organisationId }.values.toList()
    }

    override fun lockedCurrentSetting(
        organisationId: UUID,
        key: String,
    ): StoredSetting? {
        readScopes += "lockedCurrentSetting" to TenantDataScope.current()
        return data[organisationId to key]
    }

    override fun upsertSetting(
        organisationId: UUID,
        key: String,
        value: String,
        valueType: String,
        sensitive: Boolean,
        actorId: UUID,
    ): StoredSetting? {
        writeScopes += TenantDataScope.current()
        val before = data[organisationId to key]
        data[organisationId to key] = StoredSetting(key, value, valueType, sensitive)
        return before
    }

    override fun deactivateSetting(
        organisationId: UUID,
        key: String,
        actorId: UUID,
    ): Boolean = data.remove(organisationId to key) != null
}

private class FakePermissionGuard : PermissionGuard {
    private val denied = mutableSetOf<Pair<UUID, String>>()

    fun deny(
        organisationId: UUID,
        permissionCode: String,
    ) {
        denied.add(organisationId to permissionCode)
    }

    override fun requirePermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        if (denied.contains(organisationId to permissionCode)) {
            throw SecurityException("Missing permission: $permissionCode")
        }
    }

    override fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        requirePermission(actorId, organisationId, permissionCode)
    }

    override fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    ) {
        requirePermission(actorId, organisationId, permissionCode)
    }

    override fun requirePlatformPermission(
        actorId: UUID,
        permissionCode: String,
    ) {
        val platformOrgId = UUID.fromString("00000000-0000-0000-0000-000000000000")
        requirePermission(actorId, platformOrgId, permissionCode)
    }

    override fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): BranchVisibility =
        if (denied.contains(organisationId to permissionCode)) {
            BranchVisibility.Branches(emptySet())
        } else {
            BranchVisibility.AllBranches
        }

    override fun mutationBranchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): BranchVisibility = branchVisibility(actorId, organisationId, permissionCode)
}

/** The organisation's base currency column: the one thing [OrganisationBootstrapStore] answers. */
private class FakeBootstrapStore : OrganisationBootstrapStore {
    val currency = mutableMapOf<UUID, String>()

    override fun baseCurrencyCode(organisationId: UUID): String? = currency[organisationId]

    override fun lockBaseCurrencyCode(organisationId: UUID): String? = currency[organisationId]

    override fun ensureBusinessDate(
        organisationId: UUID,
        date: LocalDate,
        overwrite: Boolean,
    ) = unused()

    override fun timezone(organisationId: UUID): String = unused()

    override fun ensureHeadOfficeDraft(organisationId: UUID): HeadOfficeDraftResult = unused()

    override fun createDefaultReferenceSequences(organisationId: UUID) = unused()

    override fun createDefaultRoles(organisationId: UUID) = unused()

    override fun headOfficeState(organisationId: UUID): BranchLifecycleState? = unused()

    private fun unused(): Nothing = error("not used by tenant settings")
}

private class RecordingAuditRepository : AuditEventRepository {
    val saved = mutableListOf<AuditEvent>()

    override fun save(event: AuditEvent) {
        saved.add(event)
    }
}

private const val PLAINTEXT = "plaintext-secret"

/** A switch a flow would declare, for tests. */
private class ProbeSwitch : MakerCheckerSwitch("require_maker_checker_for_probe", "Probe", "Probe")

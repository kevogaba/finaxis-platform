package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.common.audit.ConfigurationValues
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A tenant setting write records its change in `configuration_change` in the same transaction
 * (#504, ADR 0060 D9): one row per changed setting, none for an identical rewrite, and none left
 * behind by a rolled-back write. The `settings.update` audit row is unchanged (ERD "Writing a
 * change row", decision A).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantSettingsConfigurationChangeIntegrationTests(
    private val settings: TenantSettingsService,
    private val settingsStore: OrganisationSettingsStore,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val rows = ConfigurationChangeRows(dsl)
    private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val admin: UUID = LOCAL_USER_ID
    private val tenant: UUID = fixture.createActiveOrganisation("setting-change-log", admin)

    @Test
    fun `a first write records one ADD row with its new value`() {
        write("Africa/Nairobi")

        val row = rows.forEntity(tenant, tenant).single { it.columnAffected == KEY }
        assertEquals("ADD", row.changeKind)
        assertEquals("Africa/Nairobi", row.newText)
        assertNull(row.oldJson)
        assertEquals(
            listOf("lifecycle", "TENANT_SETTING", "organisation_setting"),
            listOf(row.module, row.entityType, row.tableAffected),
        )
        assertEquals(admin, row.actorUserId)
    }

    @Test
    fun `changing a setting records one MODIFY row with the old and new value`() {
        write("Africa/Nairobi")
        write("Europe/London")

        val last = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
        assertEquals(
            Triple("MODIFY", "Africa/Nairobi", "Europe/London"),
            Triple(last.changeKind, last.oldText, last.newText),
        )
    }

    @Test
    fun `rewriting the same value records nothing`() {
        write("Africa/Nairobi")
        write("Africa/Nairobi")

        assertEquals(1, rows.forEntity(tenant, tenant).count { it.columnAffected == KEY })
    }

    @Test
    fun `deactivating a setting records one DELETE row with its old value`() {
        write("Africa/Nairobi")
        inTenantRequest {
            settings.deactivate(DeactivateTenantSettingCommand(tenant, KEY, admin))
        }

        val last = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
        assertEquals(
            Triple("DELETE", "Africa/Nairobi", null),
            Triple(last.changeKind, last.oldText, last.newJson),
        )
    }

    @Test
    fun `a deletion records the value it actually closed, the latest one`() {
        write("Africa/Nairobi")
        write("Europe/London")
        inTenantRequest {
            settings.deactivate(DeactivateTenantSettingCommand(tenant, KEY, admin))
        }

        val last = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
        assertEquals("DELETE", last.changeKind)
        assertEquals("Europe/London", last.oldText)
    }

    @Test
    fun `a rolled-back write leaves no change row`() {
        tx.execute {
            write("Africa/Nairobi")
            it.setRollbackOnly()
        }

        assertEquals(0, rows.forEntity(tenant, tenant).count { it.columnAffected == KEY })
    }

    @Test
    fun `a write over a stored sensitive row masks the previous value in log and audit`() {
        plantSensitiveSetting(RAW_VALUE)

        write("Europe/London")

        val row = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
        assertEquals("MODIFY", row.changeKind)
        assertTrue(row.valueMasked)
        assertEquals(ConfigurationValues.MASK, row.oldText)
        assertNoRawValue(row.oldJson, row.newJson, row.oldText, row.newText)
        assertRedactedBeforeInAudit()
    }

    @Test
    fun `a deactivation of a stored sensitive row masks its value in the change log and audit`() {
        plantSensitiveSetting(RAW_VALUE)

        inTenantRequest {
            settings.deactivate(DeactivateTenantSettingCommand(tenant, KEY, admin))
        }

        val row = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
        assertEquals("DELETE", row.changeKind)
        assertTrue(row.valueMasked)
        assertEquals(ConfigurationValues.MASK, row.oldText)
        assertNoRawValue(row.oldJson, row.newJson, row.oldText, row.newText)
        assertRedactedBeforeInAudit()
    }

    /**
     * Plants a current row flagged sensitive under a key the catalogue no longer marks so. The
     * value is written through the store inside the tenant's data scope, so it is stored as a
     * tenant-data envelope exactly as the application stores one (#505).
     */
    private fun plantSensitiveSetting(value: String) {
        tx.execute {
            TenantDataScope.within(tenant) {
                settingsStore.upsertSetting(tenant, KEY, value, "TIMEZONE", true, admin)
            }
        }
    }

    private fun assertNoRawValue(vararg texts: String?) {
        texts.forEach { assertFalse(RAW_VALUE in it.orEmpty()) }
    }

    /** The tenant's latest `settings.update` audit row holds the masked before-state. */
    private fun assertRedactedBeforeInAudit() {
        val audit =
            dsl
                .select(AUDIT_EVENT.BEFORE_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant))
                .and(AUDIT_EVENT.ACTION.eq("settings.update"))
                .and(AUDIT_EVENT.BEFORE_JSONB.isNotNull)
                .orderBy(AUDIT_EVENT.ID.desc())
                .limit(1)
                .fetchOne()
        val before = audit?.get(AUDIT_EVENT.BEFORE_JSONB)?.data().orEmpty()
        assertTrue("REDACTED" in before, "audit before-state must be redacted: $before")
        assertFalse(RAW_VALUE in before)
    }

    /**
     * Runs [block] as a request of this tenant: the tenant's encrypted settings are readable only
     * from inside the request's own tenant (#505), as they are for a tenant admin's request.
     */
    private fun <T> inTenantRequest(block: () -> T): T =
        RequestContexts.with(RequestContext(tenant = TenantContext(tenant))) {
            withRequestContext(block)
        }

    private fun write(value: String) {
        inTenantRequest {
            settings.createOrUpdate(CreateOrUpdateTenantSettingCommand(tenant, KEY, value, admin))
        }
    }

    private companion object {
        val KEY: String = TenantSettingCatalog.DEFAULT_TIMEZONE_KEY
        val LOCAL_USER_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        const val RAW_VALUE = "Africa/Nairobi"
    }
}

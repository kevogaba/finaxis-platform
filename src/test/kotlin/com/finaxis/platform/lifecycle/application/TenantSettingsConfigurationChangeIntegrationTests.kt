package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.audit.ConfigurationChangeRows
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
import kotlin.test.assertNull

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
    dsl: DSLContext,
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
        withRequestContext {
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
        withRequestContext {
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

    private fun write(value: String) {
        withRequestContext {
            settings.createOrUpdate(CreateOrUpdateTenantSettingCommand(tenant, KEY, value, admin))
        }
    }

    private companion object {
        val KEY: String = TenantSettingCatalog.DEFAULT_TIMEZONE_KEY
        val LOCAL_USER_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    }
}

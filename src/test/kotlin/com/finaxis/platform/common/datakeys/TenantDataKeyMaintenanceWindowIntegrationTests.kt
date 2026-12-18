package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The maintenance's hourly rotation over its windows (#505, ADR 0041): one window of one tenant per
 * hour, run over every window of the shared database, so a tenant behind a newer one is reached and
 * a poisoned tenant fails only its own window. Each run takes a fixed clock for its slot, and the
 * windows are computed from the store's own count, which the shared database never fixes.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDataKeyMaintenanceWindowIntegrationTests(
    private val dsl: DSLContext,
    private val keys: TenantDataKeyService,
    private val store: TenantDataKeyStore,
    private val rekey: TenantDataRekeyService,
    private val settings: OrganisationSettingsStore,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transaction = TransactionTemplate(transactionManager)
    private val person: UUID = insertPerson(dsl)

    @Test
    fun `the rotation reaches a stranded tenant behind a newer settled one within its windows`() {
        drainStrandedTenants()
        // The stranded tenant is rotated first, so its retirement is the older one: the settled
        // tenant, rotated and re-keyed after it, is the freshest and sorts first by retirement.
        val stranded = rotatedTenantWithSetting("maint-window-stranded", "stranded-secret")
        val settled = rotatedTenantWithSetting("maint-window-settled", "settled-secret")
        rekey.rekey(settled)

        val windows = store.countOrganisationsWithRetiredKeys()
        (0 until windows).forEach { slot -> maintenanceAt(slot.toLong()).run() }

        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(stranded), "the stranded tenant moved")
        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(settled))
    }

    @Test
    fun `a poisoned tenant fails its own window and does not stop the windows behind it`() {
        drainStrandedTenants()
        val poisoned = fixture.createOrganisation("maint-window-poisoned")
        keys.createInitialKey(poisoned, SystemActor.ID)
        plantSensitiveSetting(dsl, poisoned, "test_poison", "not-an-envelope")
        keys.rotate(poisoned, person, "rotate")
        val good = rotatedTenantWithSetting("maint-window-good", "good-secret")

        val windows = store.countOrganisationsWithRetiredKeys()
        val results = (0 until windows).map { slot -> maintenanceAt(slot.toLong()).run() }

        assertTrue(results.any { it.failed > 0 }, "the poisoned tenant's window failed")
        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(good), "the good tenant moved")
    }

    /** The maintenance of one window of one tenant, read at the given hour's [slot]. */
    private fun maintenanceAt(slot: Long): TenantDataKeyMaintenance =
        maintenance(
            limit = 1,
            clock = Clock.fixed(Instant.ofEpochSecond(slot * SECONDS_PER_HOUR), ZoneOffset.UTC),
        )

    /** A maintenance of [limit] tenants per step on [clock]. */
    private fun maintenance(
        limit: Int,
        clock: Clock,
    ): TenantDataKeyMaintenance =
        TenantDataKeyMaintenance(
            store = store,
            keys = keys,
            rekey = rekey,
            properties =
                DataKeyProperties(
                    kek =
                        DataKeyProperties.Kek(
                            currentId = "local1",
                            currentKey = "bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE=",
                        ),
                    maintenance = DataKeyProperties.Maintenance(maxOrganisationsPerRun = limit),
                ),
            clock = clock,
        )

    /** Runs the maintenance until a run re-keys nothing, so no other tenant is stranded. */
    private fun drainStrandedTenants() {
        var runs = 0
        do {
            val result = maintenance(limit = DEFAULT_LIMIT, Clock.systemUTC()).run()
            runs++
        } while (result.rekeyed > 0 && runs < MAX_RUNS)
    }

    /** A tenant with a version 1 key and one sensitive setting, then rotated: data left behind. */
    private fun rotatedTenantWithSetting(
        label: String,
        value: String,
    ): UUID {
        val org = fixture.createOrganisation(label)
        keys.createInitialKey(org, SystemActor.ID)
        transaction.executeWithoutResult {
            TenantDataScope.within(org) {
                settings.upsertSetting(org, "test_secret", value, "STRING", true, SystemActor.ID)
            }
        }
        keys.rotate(org, person, "rotate")
        return org
    }

    private companion object {
        /** Enough runs to reach the test's tenant when the shared database holds many others. */
        const val MAX_RUNS = 20
        const val DEFAULT_LIMIT = 500
        const val SECONDS_PER_HOUR = 3_600L
    }
}

package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.datakeys.adapter.inbound.jobrunr.TenantDataKeyMaintenanceFailedException
import com.finaxis.platform.common.datakeys.adapter.inbound.jobrunr.TenantDataKeyMaintenanceJob
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tenant data key maintenance (#505, ADR 0060 decision I). The backfill gives each eligible
 * tenant without a key its version 1 as the system actor, never a draft tenant or the platform
 * organisation. The safety net re-keys a stranded tenant directly and counts only the work it did.
 * Each tenant is isolated: a poisoned tenant ahead of a good one does not stop the good one, and
 * the job's failure carries a class name and nothing else.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@MockitoSpyBean(types = [TenantDataKeyService::class])
class TenantDataKeyMaintenanceIntegrationTests(
    private val dsl: DSLContext,
    private val maintenance: TenantDataKeyMaintenance,
    private val keys: TenantDataKeyService,
    private val settings: OrganisationSettingsStore,
    private val job: TenantDataKeyMaintenanceJob,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transaction = TransactionTemplate(transactionManager)
    private val person: UUID = insertPerson(dsl)

    @Test
    fun `the maintenance job gives every eligible tenant without a key its first version`() {
        // The draft tenant is created first, so it has the lower id: the assertion that it gets no
        // key is not vacuous, since the awaiting list is read in id order.
        val draft = fixture.createOrganisation("maint-draft")
        dsl
            .update(ORGANISATION)
            .set(ORGANISATION.STATUS, "DRAFT")
            .where(ORGANISATION.ID.eq(draft))
            .execute()
        val eligible = fixture.createOrganisation("maint-eligible")

        var runs = 0
        while (versionsOf(eligible).isEmpty() && runs < MAX_RUNS) {
            maintenance.run()
            runs++
        }

        val versions = versionsOf(eligible)
        assertEquals(1, versions.size)
        val first = versions.single()
        assertEquals(1, first.keyVersion)
        assertEquals("ACTIVE", first.status)
        assertEquals(SystemActor.ID, first.createdBy)
        assertTrue(versionsOf(draft).isEmpty(), "a draft tenant gets no key")
        assertTrue(versionsOf(PLATFORM).isEmpty(), "the platform organisation holds no key")

        assertEquals(0, maintenance.run().created, "a settled run creates nothing")
        assertEquals(1, versionsOf(eligible).size, "a settled tenant gets no second key")
    }

    @Test
    fun `a poisoned backfill does not stop the good tenant behind it`() {
        val poisoned = fixture.createOrganisation("maint-poisoned-backfill")
        val good = fixture.createOrganisation("maint-good-backfill")
        doAnswer { invocation ->
            if (invocation.getArgument<UUID>(0) == poisoned) error("planted failure")
            invocation.callRealMethod()
        }.whenever(keys).createInitialKey(any(), any())

        val result = maintenance.run()

        assertEquals(1, versionsOf(good).size, "the good tenant still gets its key")
        assertTrue(versionsOf(poisoned).isEmpty())
        assertTrue(result.failed >= 1)
        assertEquals(IllegalStateException::class.java.name, result.failureClass)
    }

    @Test
    fun `the safety net re-keys a stranded tenant directly and counts only its real work`() {
        drainStrandedTenants()
        val org = fixture.createOrganisation("maint-stranded")
        keys.createInitialKey(org, SystemActor.ID)
        transaction.executeWithoutResult {
            TenantDataScope.within(org) {
                settings.upsertSetting(
                    org,
                    "test_secret",
                    "stranded",
                    "STRING",
                    true,
                    SystemActor.ID,
                )
            }
        }
        // The rotation's re-key job stays present: a job id that exists is never enqueued again,
        // so the safety net must re-key the tenant itself.
        keys.rotate(org, person, "rotate")

        val result = maintenance.run()

        assertEquals(1, result.rekeyed, "exactly the one stranded tenant was re-keyed")
        assertEquals(1, result.reencrypted, "exactly the one ciphertext was moved")
        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(org))
        assertEquals(0, maintenance.run().rekeyed, "a settled tenant is not re-keyed again")
    }

    @Test
    fun `a poisoned re-key does not stop the good tenant and the job fails message-free`() {
        drainStrandedTenants()
        // The poisoned tenant is created first, so it has the lower id, and it is rotated last, so
        // its retirement is the freshest: the retired-key list reaches it before the good tenant.
        val poisoned = fixture.createOrganisation("maint-poisoned-rekey")
        keys.createInitialKey(poisoned, SystemActor.ID)
        plantSensitiveSetting(dsl, poisoned, "test_poison", "not-an-envelope")
        val good = tenantWithSetting("maint-good-rekey", "good-secret")
        keys.rotate(good, person, "rotate")
        keys.rotate(poisoned, person, "rotate")

        val result = maintenance.run()

        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(good), "the good tenant was re-keyed")
        assertTrue(result.failed >= 1)
        val failure =
            assertFailsWith<TenantDataKeyMaintenanceFailedException> { job.run() }
        assertNull(failure.cause)
        assertTrue(
            failure.message in
                setOf(
                    MalformedTenantCiphertextException::class.java.name,
                    TenantDataDecryptionException::class.java.name,
                    IllegalStateException::class.java.name,
                ),
            "the message is a class name, got ${failure.message}",
        )
        assertTrue(failure.message.orEmpty().none { it.isWhitespace() })
    }

    /** Runs the maintenance until a run re-keys nothing, so no other tenant is stranded. */
    private fun drainStrandedTenants() {
        var runs = 0
        do {
            val result = maintenance.run()
            runs++
        } while (result.rekeyed > 0 && runs < MAX_RUNS)
    }

    /** A tenant with a version 1 key and one sensitive setting under it. */
    private fun tenantWithSetting(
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
        return org
    }

    private fun versionsOf(organisation: UUID) =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisation))
            .fetch()

    private companion object {
        /** Enough runs to reach the test's tenant when the shared database holds many others. */
        const val MAX_RUNS = 20
        val PLATFORM: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
    }
}

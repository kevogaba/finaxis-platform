package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.datakeys.MalformedTenantCiphertextException
import com.finaxis.platform.common.datakeys.TenantDataContextException
import com.finaxis.platform.common.datakeys.TenantDataDecryptionException
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.datakeys.insertPerson
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sensitive tenant settings are stored as tenant-data envelopes and read back in clear, only in
 * their own tenant's scope (#505, ADR 0060 decision A, the first adopter of the tenant data key).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OrganisationSettingEncryptionIntegrationTests(
    private val dsl: DSLContext,
    private val store: OrganisationSettingsStore,
    private val source: OrganisationSettingCiphertextSource,
    private val keys: TenantDataKeyService,
    transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transaction = TransactionTemplate(transactionManager)
    private val person: UUID = insertPerson(dsl)

    private fun tenantWithKey(label: String): UUID =
        fixture.createOrganisation(label).also { keys.createInitialKey(it, SystemActor.ID) }

    private fun write(
        organisation: UUID,
        key: String,
        value: String,
        sensitive: Boolean = true,
    ) {
        transaction.execute {
            inScope(organisation) {
                store.upsertSetting(organisation, key, value, "STRING", sensitive, SystemActor.ID)
            }
        }
    }

    private fun inScope(
        organisation: UUID,
        block: () -> Unit,
    ) {
        TenantDataScope.within(organisation, block)
    }

    private fun rawValue(
        organisation: UUID,
        key: String,
    ): String =
        dsl
            .select(ORGANISATION_SETTING.SETTING_VALUE)
            .from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisation))
            .and(ORGANISATION_SETTING.SETTING_KEY.eq(key))
            .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
            .fetchSingle()
            .value1()!!
            .data()

    @Test
    fun `a sensitive setting is stored as an envelope and read back in clear`() {
        val org = tenantWithKey("settings-enc-envelope")
        write(org, "test_secret", "hunter2", sensitive = true)

        val raw = rawValue(org, "test_secret")
        assertTrue(raw.startsWith("\"fdk1.1."), raw)
        assertFalse("hunter2" in raw)
        inScope(org) {
            assertEquals("hunter2", store.currentSetting(org, "test_secret")!!.value)
            assertEquals("hunter2", store.currentSettings(org, setOf("test_secret"))["test_secret"])
            assertEquals(
                "hunter2",
                store.currentSettingsList(org).single { it.key == "test_secret" }.value,
            )
        }
    }

    @Test
    fun `a non-sensitive setting is stored as before`() {
        val org = tenantWithKey("settings-enc-plain")
        write(org, "test_plain", "plain", sensitive = false)

        assertEquals("\"plain\"", rawValue(org, "test_plain"))
        assertEquals("plain", store.currentSetting(org, "test_plain")!!.value)
    }

    @Test
    fun `a sensitive setting cannot be read in another tenant's context`() {
        val org = tenantWithKey("settings-enc-owner")
        val other = tenantWithKey("settings-enc-other")
        write(org, "test_secret", "hunter2", sensitive = true)

        assertFailsWith<TenantDataContextException> {
            TenantDataScope.within(other) { store.currentSetting(org, "test_secret") }
        }
    }

    @Test
    fun `a sensitive read with no scope and no request context is refused`() {
        val org = tenantWithKey("settings-enc-no-scope")
        write(org, "test_secret", "hunter2")

        assertNull(RequestContexts.current())
        assertFailsWith<TenantDataContextException> {
            store.currentSetting(org, "test_secret")
        }
    }

    @Test
    fun `a locked read decrypts a sensitive setting inside its transaction and scope`() {
        val org = tenantWithKey("settings-enc-locked")
        write(org, "test_secret", "hunter2")

        val value =
            checkNotNull(
                transaction.execute {
                    TenantDataScope.within(org) {
                        store.lockedCurrentSetting(org, "test_secret")?.value
                    }
                },
            )
        assertEquals("hunter2", value)
    }

    @Test
    fun `a sensitive row that is not an envelope fails both its read and its count`() {
        val org = tenantWithKey("settings-enc-malformed")
        write(org, "test_secret", "hunter2")
        database.ownerDsl.execute(
            "UPDATE organisation_setting SET setting_value = '\"not-an-envelope\"' " +
                "WHERE organisation_id = '$org' AND setting_key = 'test_secret' " +
                "AND effective_to IS NULL",
        )

        inScope(org) {
            assertFailsWith<MalformedTenantCiphertextException> {
                store.currentSetting(org, "test_secret")
            }
        }
        assertFailsWith<MalformedTenantCiphertextException> {
            source.countByKeyVersion(org)
        }
    }

    @Test
    fun `an envelope copied by the owner to another key's row is refused on read`() {
        val org = tenantWithKey("settings-enc-copied")
        write(org, "test_secret", "hunter2")
        write(org, "test_other", "placeholder")
        database.ownerDsl.execute(
            "UPDATE organisation_setting SET setting_value = (" +
                "SELECT setting_value FROM organisation_setting " +
                "WHERE organisation_id = '$org' AND setting_key = 'test_secret' " +
                "AND effective_to IS NULL) " +
                "WHERE organisation_id = '$org' AND setting_key = 'test_other' " +
                "AND effective_to IS NULL",
        )

        inScope(org) {
            assertFailsWith<TenantDataDecryptionException> {
                store.currentSetting(org, "test_other")
            }
        }
    }

    @Test
    fun `the source counts every sensitive row of its tenant, history included`() {
        val org = tenantWithKey("settings-enc-count")
        val other = tenantWithKey("settings-enc-count-other")
        write(org, "test_secret", "first", sensitive = true)
        write(org, "test_secret", "second", sensitive = true)
        write(org, "test_plain", "plain", sensitive = false)
        write(other, "test_secret", "elsewhere", sensitive = true)

        assertEquals(mapOf(1 to 2L), source.countByKeyVersion(org))
        assertEquals(mapOf(1 to 1L), source.countByKeyVersion(other))
    }

    @Test
    fun `the source names its store and moves nothing for a tenant with no sensitive rows`() {
        assertEquals("organisation_setting", source.sourceName)
        val org = tenantWithKey("settings-enc-empty")
        keys.rotate(org, person, "rotate")
        val moved =
            transaction.execute {
                TenantDataScope.within(org) { source.reencryptBatch(org, 2, 10) }
            }
        assertEquals(0, moved)
    }

    @Test
    fun `the source re-encrypts in bounded batches`() {
        val org = tenantWithKey("settings-enc-batches")
        for (index in 1..5) write(org, "test_batch_$index", "value-$index")
        keys.rotate(org, person, "rotate")

        val moved =
            List(4) {
                checkNotNull(
                    transaction.execute {
                        TenantDataScope.within(org) {
                            source.reencryptBatch(org, 2, 2)
                        }
                    },
                )
            }

        assertEquals(listOf(2, 2, 1, 0), moved)
        assertEquals(mapOf(2 to 5L), keys.ciphertextCounts(org))
        for (index in 1..5) {
            inScope(org) {
                assertEquals("value-$index", store.currentSetting(org, "test_batch_$index")!!.value)
            }
        }
    }
}

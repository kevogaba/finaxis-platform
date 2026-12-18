package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.datakeys.adapter.outbound.kek.ConfiguredKeyEncryptionKeys
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestPropertySource
import java.security.SecureRandom
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The KEK re-wrap on the context's database (#505, ADR 0060 D11, W6): a retired key-encryption key
 * moves every live data key to the current one, and what those keys decrypt does not change.
 * The context's current KEK is `kek2`; `local1` is retired and still unwraps the keys it wrapped.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@TestPropertySource(
    properties = [
        "finaxis.security.data-keys.kek.current-id=kek2",
        "finaxis.security.data-keys.kek.current-key=AAMGCQwPEhUYGx4hJCcqLTAzNjk8P0JFSEtOUVRXWl0=",
        "finaxis.security.data-keys.kek.retired.local1=" +
            "bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE=",
    ],
)
class KekRewrapIntegrationTests(
    private val dsl: DSLContext,
    private val jdbc: JdbcTemplate,
    private val keys: TenantDataKeyService,
    private val cipher: TenantDataCipher,
    private val store: TenantDataKeyStore,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val person: UUID = insertPerson(dsl)

    @Test
    fun `kek rewrap moves every live key to the current kek without changing what it decrypts`() {
        val retiredKeks =
            ConfiguredKeyEncryptionKeys(
                DataKeyProperties(
                    kek = DataKeyProperties.Kek(currentId = "local1", currentKey = LOCAL_KEY),
                ),
            )
        val tenantA = fixture.createOrganisation("dk-rewrap-a")
        val tenantB = fixture.createOrganisation("dk-rewrap-b")
        val tenantC = fixture.createOrganisation("dk-rewrap-c")
        for (org in listOf(tenantA, tenantB, tenantC)) {
            val dek = ByteArray(DEK_BYTES).also(SecureRandom()::nextBytes)
            store.insertActive(org, 1, retiredKeks.wrap(org, 1, dek), "AES-256-GCM", person)
        }
        val envelope = TenantDataScope.within(tenantA) { cipher.encryptText(tenantA, CTX, PLAIN) }
        val wrappedBefore = wrappedOf(tenantA, 1)
        keys.rotate(tenantB, person, "rotation before the kek change")
        keys.rotate(tenantC, person, "rotation before the kek change")
        keys.destroy(tenantC, 1, person, "retired and unused")

        assertEquals(
            KekRewrapResult(rewrapped = 2, remaining = 0),
            keys.rewrapUnderCurrentKek(person, "kek rotation"),
        )

        val live =
            dsl
                .selectFrom(TENANT_DATA_KEY)
                .where(TENANT_DATA_KEY.STATUS.ne("DESTROYED"))
                .fetch()
        assertEquals(setOf("config:kek2"), live.map { it.kekReference }.toSet())
        assertEquals(
            "config:local1",
            dsl
                .select(TENANT_DATA_KEY.KEK_REFERENCE)
                .from(TENANT_DATA_KEY)
                .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(tenantC))
                .and(TENANT_DATA_KEY.KEY_VERSION.eq(1))
                .fetchSingle()
                .value1(),
        )
        assertFalse(wrappedOf(tenantA, 1).contentEquals(wrappedBefore))
        assertEquals(
            PLAIN,
            TenantDataScope.within(tenantA) { cipher.decryptText(tenantA, CTX, envelope) },
        )

        assertEquals(
            KekRewrapResult(rewrapped = 0, remaining = 0),
            keys.rewrapUnderCurrentKek(person, "again"),
        )
        assertEquals(listOf("2:0", "0:0"), rewrapAudit())
    }

    /** The `rewrapped:remaining` pair of each KEK re-wrap audit row, in order. */
    private fun rewrapAudit(): List<String> =
        jdbc
            .queryForList(
                "SELECT (metadata_jsonb ->> 'rewrapped') || ':' || " +
                    "(metadata_jsonb ->> 'remaining') FROM audit_event " +
                    "WHERE organisation_id = ? AND action = ? ORDER BY id",
                String::class.java,
                PLATFORM,
                TenantDataKeyAuditActions.KEK_REWRAP,
            ).filterNotNull()

    private fun wrappedOf(
        org: UUID,
        version: Int,
    ): ByteArray? =
        dsl
            .select(TENANT_DATA_KEY.WRAPPED_KEY)
            .from(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(org))
            .and(TENANT_DATA_KEY.KEY_VERSION.eq(version))
            .fetchSingle()
            .value1()

    private companion object {
        val PLATFORM: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
        const val CTX = "test:rewrap"
        const val PLAIN = "rewrapped-secret"
        const val DEK_BYTES = 32
        const val LOCAL_KEY = "bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE="
    }
}

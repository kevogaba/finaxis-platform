package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.TENANT_BLIND_INDEX_KEY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The per-tenant blind index over its sealed key on PostgreSQL (#537, ADR 0062 P1). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantBlindIndexIntegrationTests(
    private val dsl: DSLContext,
    private val keys: TenantDataKeyService,
    private val index: TenantBlindIndex,
) {
    private val fixture = JournalSchemaFixture(dsl)

    private fun tenantWithKey(label: String): UUID =
        fixture.createOrganisation(label).also { keys.createInitialKey(it, SystemActor.ID) }

    private fun mac(
        organisation: UUID,
        context: String = CONTEXT,
        value: String = VALUE,
    ): ByteArray = TenantDataScope.within(organisation) { index.mac(organisation, context, value) }

    private fun storedKeys(organisation: UUID): List<String> =
        dsl
            .select(TENANT_BLIND_INDEX_KEY.INDEX_KEY_ENC)
            .from(TENANT_BLIND_INDEX_KEY)
            .where(TENANT_BLIND_INDEX_KEY.ORGANISATION_ID.eq(organisation))
            .fetch { requireNotNull(it.value1()) }

    @Test
    fun `a read creates no key, and the first write creates one sealed key`() {
        val org = tenantWithKey("bidx-first")
        TenantDataScope.within(org) { assertNull(index.macIfKeyed(org, CONTEXT, VALUE)) }
        assertEquals(emptyList(), storedKeys(org))

        val first = mac(org)

        assertEquals(32, first.size)
        assertContentEquals(first, mac(org))
        TenantDataScope.within(org) {
            assertContentEquals(first, index.macIfKeyed(org, CONTEXT, VALUE))
        }
        assertTrue(TenantCiphertext.isEnvelope(storedKeys(org).single()))
    }

    @Test
    fun `the index differs by tenant, context and value`() {
        val org = tenantWithKey("bidx-differs")
        val other = tenantWithKey("bidx-other")
        val first = mac(org)

        assertFalse(first.contentEquals(mac(other)))
        assertFalse(first.contentEquals(mac(org, "member_identifier.passport")))
        assertFalse(first.contentEquals(mac(org, value = "AB1235")))
    }

    @Test
    fun `concurrent first writes agree on one key`() {
        val org = tenantWithKey("bidx-race")
        val pool = Executors.newFixedThreadPool(WRITERS)
        try {
            val results =
                List(WRITERS) { CompletableFuture.supplyAsync({ mac(org) }, pool) }
                    .map { it.get(1, TimeUnit.MINUTES) }

            results.forEach { assertContentEquals(results.first(), it) }
            assertEquals(1, storedKeys(org).size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `another tenant's index is not reachable from a scope`() {
        val org = tenantWithKey("bidx-scope")
        val other = tenantWithKey("bidx-scope-other")

        TenantDataScope.within(other) {
            assertFailsWith<TenantDataContextException> { index.mac(org, CONTEXT, VALUE) }
            assertFailsWith<TenantDataContextException> { index.macIfKeyed(org, CONTEXT, VALUE) }
        }
    }

    private companion object {
        const val CONTEXT = "member_identifier.national_id"
        const val VALUE = "AB1234"
        const val WRITERS = 4
    }
}

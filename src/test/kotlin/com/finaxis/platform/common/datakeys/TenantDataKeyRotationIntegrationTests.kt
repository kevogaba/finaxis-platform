package com.finaxis.platform.common.datakeys

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * DEK rotation, destruction and their audit on the context's database (#505, ADR 0060 D11, W6):
 * a rotation retires the active version and encrypts under the next, a retired version is
 * destroyed only once nothing is encrypted under it, and the audit rows carry ids, version
 * numbers, counts and the operator's reason, never key material.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDataKeyRotationIntegrationTests(
    private val dsl: DSLContext,
    private val keys: TenantDataKeyService,
    private val store: TenantDataKeyStore,
    private val cipher: TenantDataCipher,
    private val settings: OrganisationSettingsStore,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transaction = TransactionTemplate(transactionManager)
    private val person: UUID = insertPerson(dsl)

    private fun tenantWithKey(label: String): UUID =
        fixture.createOrganisation(label).also { keys.createInitialKey(it, SystemActor.ID) }

    private fun tenantInStatus(
        label: String,
        status: String,
    ): UUID {
        val org = fixture.createOrganisation(label)
        keys.createInitialKey(org, SystemActor.ID)
        dsl
            .update(ORGANISATION)
            .set(ORGANISATION.STATUS, status)
            .where(ORGANISATION.ID.eq(org))
            .execute()
        return org
    }

    @Test
    fun `a rotation in a draft or deprovisioned tenant is refused as not eligible`() {
        for (status in listOf("DRAFT", "DEPROVISIONED")) {
            val org = tenantInStatus("dk-$status", status)
            assertEquals(
                "data_keys.tenant_not_eligible",
                assertFailsWith<ConflictException> { keys.rotate(org, person, "rotate") }.code,
                status,
            )
            assertEquals(listOf("ACTIVE"), rows(org).map { it.status })
        }
    }

    @Test
    fun `a blank reason is refused and a reason is counted in code points`() {
        val org = tenantWithKey("dk-reason")
        assertEquals(
            "data_keys.reason_required",
            assertFailsWith<InvalidOperationException> { keys.rotate(org, person, "  ") }.code,
        )
        assertEquals(
            "data_keys.reason_too_long",
            assertFailsWith<InvalidOperationException> {
                keys.rotate(org, person, "x".repeat(501))
            }.code,
        )
        assertEquals(
            "data_keys.reason_too_long",
            assertFailsWith<InvalidOperationException> {
                keys.rotate(org, person, SUPPLEMENTARY.repeat(501))
            }.code,
        )
        // 500 supplementary characters are 1000 UTF-16 units but 500 code points: accepted.
        assertEquals(
            DataKeyRotation(org, 2, 1),
            keys.rotate(org, person, SUPPLEMENTARY.repeat(500)),
        )
    }

    @Test
    fun `a page outside the bounds is refused with its own code`() {
        val org = tenantWithKey("dk-page")
        for ((page, size) in listOf(-1 to 10, 0 to 0, 0 to 101)) {
            assertEquals(
                "data_keys.page_invalid",
                assertFailsWith<InvalidOperationException> {
                    keys.list(org, page, size)
                }.code,
            )
        }
    }

    @Test
    fun `a system actor cannot destroy or re-wrap`() {
        val org = tenantWithKey("dk-system-destroy")
        keys.rotate(org, person, "rotate")
        assertEquals(
            "data_keys.person_required",
            assertFailsWith<InvalidOperationException> {
                keys.destroy(org, 1, SystemActor.ID, "destroy")
            }.code,
        )
        assertEquals(
            "data_keys.person_required",
            assertFailsWith<InvalidOperationException> {
                keys.rewrapUnderCurrentKek(SystemActor.ID, "rewrap")
            }.code,
        )
        assertEquals("DECRYPT_ONLY", rows(org).first { it.keyVersion == 1 }.status)
    }

    @Test
    fun `rotation waits for an in-flight writer that holds the active key for share`() {
        val org = tenantWithKey("dk-inflight")
        val writerHolds = CountDownLatch(1)
        val writerMayCommit = CountDownLatch(1)
        val writer =
            CompletableFuture.runAsync {
                transaction.execute {
                    store.findActiveForShare(org)
                    writerHolds.countDown()
                    assertTrue(writerMayCommit.await(20, TimeUnit.SECONDS))
                }
            }
        assertTrue(writerHolds.await(20, TimeUnit.SECONDS))
        val rotation = CompletableFuture.supplyAsync { keys.rotate(org, person, "rotate") }
        // The rotation's FOR UPDATE on every version row must queue behind the writer's FOR SHARE.
        awaitWaitingLockRequest()
        assertFalse(rotation.isDone, "rotation ran past a writer holding the active key")
        writerMayCommit.countDown()
        writer.get(20, TimeUnit.SECONDS)
        assertEquals(DataKeyRotation(org, 2, 1), rotation.get(20, TimeUnit.SECONDS))
    }

    /**
     * Two rotations race. Thread A locks every version, rotates and holds its transaction open
     * until a lock request is waiting in the database: thread B's rotation, which has by then read
     * the active version (its unlocked read precedes its lockAll). After A commits, B's
     * compare-and-set on the version it observed matches no ACTIVE row and it is refused with
     * no_active_key.
     */
    @Test
    fun `of two racing rotations exactly one succeeds`() {
        val org = tenantWithKey("dk-race")
        val aLocked = CountDownLatch(1)
        val a =
            CompletableFuture.supplyAsync {
                transaction.execute {
                    store.lockAll(org)
                    val rotated = keys.rotate(org, person, "rotation A")
                    aLocked.countDown()
                    awaitWaitingLockRequest()
                    rotated
                }
            }
        assertTrue(aLocked.await(20, TimeUnit.SECONDS))
        val b = CompletableFuture.supplyAsync { runCatching { keys.rotate(org, person, "B") } }

        assertEquals(DataKeyRotation(org, 2, 1), a.get(20, TimeUnit.SECONDS))
        val failure = b.get(20, TimeUnit.SECONDS).exceptionOrNull()
        assertTrue(failure is ConflictException, "second rotation: $failure")
        assertEquals("data_keys.no_active_key", failure.code)
        assertEquals(listOf("DECRYPT_ONLY", "ACTIVE"), rows(org).map { it.status })
        assertEquals(listOf(1, 2), rows(org).map { it.keyVersion })
    }

    @Test
    fun `rotation retires the active version and encrypts under the next`() {
        val org = tenantWithKey("dk-rotate")
        val old = TenantDataScope.within(org) { cipher.encryptText(org, CTX, "before") }

        val rotation = keys.rotate(org, person, "scheduled rotation")

        assertEquals(DataKeyRotation(org, 2, 1), rotation)
        val rows = rows(org)
        assertEquals(listOf("DECRYPT_ONLY", "ACTIVE"), rows.map { it.status })
        assertNotNull(rows[0].retiredAt)
        assertEquals("before", TenantDataScope.within(org) { cipher.decryptText(org, CTX, old) })
        assertTrue(
            TenantDataScope
                .within(org) { cipher.encryptText(org, CTX, "after") }
                .startsWith("fdk1.2."),
        )
    }

    @Test
    fun `an envelope whose version is edited is refused once version two exists`() {
        val org = tenantWithKey("dk-edited")
        val first = TenantDataScope.within(org) { cipher.encryptText(org, CTX, PLAIN) }
        keys.rotate(org, person, "scheduled rotation")
        val second = TenantDataScope.within(org) { cipher.encryptText(org, CTX, PLAIN) }
        assertTrue(second.startsWith("fdk1.2."))

        assertFailsWith<TenantDataDecryptionException> {
            TenantDataScope.within(org) {
                cipher.decrypt(org, CTX, first.replaceFirst("fdk1.1.", "fdk1.2."))
            }
        }
        assertFailsWith<TenantDataDecryptionException> {
            TenantDataScope.within(org) {
                cipher.decrypt(org, CTX, second.replaceFirst("fdk1.2.", "fdk1.1."))
            }
        }
    }

    @Test
    fun `rotation without an active key is refused`() {
        val org = fixture.createOrganisation("dk-no-key")
        val error = assertFailsWith<ConflictException> { keys.rotate(org, person, "rotate") }
        assertEquals("data_keys.no_active_key", error.code)
        assertEquals(0, rows(org).size)
    }

    @Test
    fun `the platform organisation holds no key to rotate`() {
        val error =
            assertFailsWith<ConflictException> {
                keys.rotate(PLATFORM, person, "rotate")
            }
        assertEquals("data_keys.tenant_not_eligible", error.code)
    }

    @Test
    fun `a system actor cannot rotate`() {
        val org = tenantWithKey("dk-system-rotate")
        val error =
            assertFailsWith<InvalidOperationException> {
                keys.rotate(org, SystemActor.ID, "rotate")
            }
        assertEquals("data_keys.person_required", error.code)
        assertEquals(listOf("ACTIVE"), rows(org).map { it.status })
    }

    @Test
    fun `destroying the active version is refused and an unknown version is not found`() {
        val org = tenantWithKey("dk-destroy-active")
        assertEquals(
            "data_keys.version_not_retired",
            assertFailsWith<ConflictException> { keys.destroy(org, 1, person, "destroy") }.code,
        )
        assertEquals(
            "data_keys.version_not_found",
            assertFailsWith<ResourceNotFoundException> {
                keys.destroy(org, 9, person, "destroy")
            }.code,
        )
    }

    @Test
    fun `a retired version is not destroyed while ciphertext remains under it`() {
        val org = tenantWithKey("dk-ciphertext")
        transaction.execute {
            TenantDataScope.within(org) {
                settings.upsertSetting(org, SECRET_KEY, "value", "STRING", true, SystemActor.ID)
            }
        }
        keys.rotate(org, person, "rotate")

        assertEquals(
            "data_keys.ciphertext_remains",
            assertFailsWith<ConflictException> {
                keys.destroy(org, 1, person, "destroy")
            }.code,
        )
        val retired = rows(org).first { it.keyVersion == 1 }
        assertEquals("DECRYPT_ONLY", retired.status)
        assertNotNull(retired.wrappedKey)
    }

    @Test
    fun `destroying a retired version removes its material and its envelopes become unreadable`() {
        val org = tenantWithKey("dk-destroy")
        val envelope = TenantDataScope.within(org) { cipher.encryptText(org, CTX, PLAIN) }
        keys.rotate(org, person, "rotate")

        keys.destroy(org, 1, person, "retired and unused")

        val destroyed = rows(org).first { it.keyVersion == 1 }
        assertEquals("DESTROYED", destroyed.status)
        assertNull(destroyed.wrappedKey)
        assertNotNull(destroyed.destroyedAt)
        assertFailsWith<TenantDataKeyDestroyedException> {
            TenantDataScope.within(org) { cipher.decrypt(org, CTX, envelope) }
        }
        assertEquals(
            "data_keys.version_not_retired",
            assertFailsWith<ConflictException> {
                keys.destroy(org, 1, person, "destroy again")
            }.code,
        )
    }

    @Test
    fun `audit rows carry ids, versions and counts and never key material`() {
        val org = tenantWithKey("dk-audit")
        val wrappedBeforeDestroy = mutableListOf<ByteArray>()
        keys.rotate(org, person, "rotate")
        rows(org).forEach { wrappedBeforeDestroy += it.wrappedKey!! }
        keys.destroy(org, 1, person, "destroy")

        val rotate = auditRows(org, TenantDataKeyAuditActions.ROTATE)
        val destroy = auditRows(org, TenantDataKeyAuditActions.DESTROY)
        assertEquals(1, rotate.size)
        assertEquals(1, destroy.size)
        assertEquals("USER", rotate.single()["actor_type"])
        assertEquals("USER", destroy.single()["actor_type"])
        assertEquals(
            setOf("keyVersion", "previousKeyVersion"),
            metadataKeys(rotate.single()),
        )
        assertEquals(setOf("keyVersion"), metadataKeys(destroy.single()))
        assertEquals("HIGH", rotate.single()["severity"])
        assertEquals("HIGH", destroy.single()["severity"])
        val rotateMetadata = ObjectMapper().readTree(rotate.single()["metadata_jsonb"].toString())
        assertEquals(2, rotateMetadata["keyVersion"].asInt())
        assertEquals(1, rotateMetadata["previousKeyVersion"].asInt())
        val destroyMetadata = ObjectMapper().readTree(destroy.single()["metadata_jsonb"].toString())
        assertEquals(1, destroyMetadata["keyVersion"].asInt())

        val text = (rotate + destroy).joinToString("\n") { row -> row.values.joinToString("|") }
        val encoders =
            listOf(
                Base64.getEncoder(),
                Base64.getUrlEncoder(),
                Base64.getUrlEncoder().withoutPadding(),
            )
        for (wrapped in wrappedBeforeDestroy) {
            for (encoder in encoders) {
                assertTrue(encoder.encodeToString(wrapped) !in text, "key material in an audit row")
            }
        }
    }

    /**
     * Polls until a lock request waits in this database. A thread blocked on another's row locks
     * has already run every statement before the blocking one, so the ordering is proven, not
     * timed. Bounded at 20 seconds.
     */
    private fun awaitWaitingLockRequest() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (waitingLockRequests() == 0L) {
            check(System.nanoTime() < deadline) { "no lock request waited within 20 seconds" }
            Thread.sleep(10)
        }
    }

    private fun waitingLockRequests(): Long =
        (dsl.fetchValue(WAITING_LOCK_REQUESTS) as Number).toLong()

    private fun rows(org: UUID): List<KeyRow> =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(org))
            .orderBy(TENANT_DATA_KEY.KEY_VERSION)
            .fetch()
            .map {
                KeyRow(it.keyVersion!!, it.status!!, it.retiredAt, it.destroyedAt, it.wrappedKey)
            }

    private fun auditRows(
        org: UUID,
        action: String,
    ): List<Map<String, Any?>> =
        dsl
            .fetch(
                "SELECT * FROM audit_event WHERE organisation_id = ? AND action = ?",
                org,
                action,
            ).intoMaps()

    private fun metadataKeys(row: Map<String, Any?>): Set<String> =
        ObjectMapper()
            .readTree(row["metadata_jsonb"].toString())
            .fieldNames()
            .asSequence()
            .toSet()

    /** A key row as the test reads it. Not a data class: it holds wrapped key bytes. */
    private class KeyRow(
        val keyVersion: Int,
        val status: String,
        val retiredAt: OffsetDateTime?,
        val destroyedAt: OffsetDateTime?,
        val wrappedKey: ByteArray?,
    )

    private companion object {
        val PLATFORM: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
        const val CTX = "test:rotation"
        const val PLAIN = "rotated-secret"
        const val SECRET_KEY = "test_rotation_secret"

        // A row-lock wait is a transactionid or tuple lock with no database column, so the wait is
        // matched to its session, whose database is this context's.
        const val WAITING_LOCK_REQUESTS =
            "SELECT count(*) FROM pg_catalog.pg_locks l " +
                "JOIN pg_catalog.pg_stat_activity a ON a.pid = l.pid " +
                "WHERE NOT l.granted AND a.datname = pg_catalog.current_database()"
        const val SUPPLEMENTARY = "\uD83D\uDE00"
    }
}

/** Inserts a person the audit foreign key can name, and returns its id. */
internal fun insertPerson(dsl: DSLContext): UUID {
    val id = uuidV7()
    val now = OffsetDateTime.now()
    dsl
        .insertInto(USER_ACCOUNT)
        .set(USER_ACCOUNT.ID, id)
        .set(USER_ACCOUNT.USERNAME, "u-$id")
        .set(USER_ACCOUNT.EMAIL, "u-$id@t.test")
        .set(USER_ACCOUNT.DISPLAY_NAME, "dk")
        .set(USER_ACCOUNT.STATUS, "ACTIVE")
        .set(USER_ACCOUNT.CREATED_AT, now)
        .set(USER_ACCOUNT.UPDATED_AT, now)
        .execute()
    return id
}

package com.finaxis.platform.common.datakeys

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tenant data cipher and the initial key on the context's database (#505, ADR 0060 D11, W6):
 * a value encrypted in its tenant's scope decrypts there, and never anywhere else, under any
 * context, version or tampering.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDataCipherIntegrationTests(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
    private val keys: TenantDataKeyService,
    private val transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val orgA: UUID =
        fixture.createOrganisation("dk-cipher-a").also { keys.createInitialKey(it, SystemActor.ID) }
    private val orgB: UUID =
        fixture.createOrganisation("dk-cipher-b").also { keys.createInitialKey(it, SystemActor.ID) }

    @Test
    fun `creating the initial key twice creates one version`() {
        val org = fixture.createOrganisation("dk-initial")
        assertTrue(keys.createInitialKey(org, SystemActor.ID))
        assertFalse(keys.createInitialKey(org, SystemActor.ID))

        val row =
            dsl
                .selectFrom(
                    TENANT_DATA_KEY,
                ).where(TENANT_DATA_KEY.ORGANISATION_ID.eq(org))
                .fetchSingle()
        assertEquals(1, row.keyVersion)
        assertEquals("ACTIVE", row.status)
        assertEquals("AES-256-GCM", row.algorithm)
        assertEquals("config:local1", row.kekReference)
        assertEquals(60, row.wrappedKey!!.size)
    }

    @Test
    fun `racing creators of one tenant's initial key leave one version and no error`() {
        val org = fixture.createOrganisation("dk-race")
        val template = TransactionTemplate(transactionManager)
        val pool = Executors.newFixedThreadPool(RACERS)
        try {
            val ready = CountDownLatch(RACERS)
            val go = CountDownLatch(1)
            val attempts =
                (1..RACERS).map {
                    pool.submit(
                        Callable {
                            ready.countDown()
                            go.await()
                            runCatching {
                                checkNotNull(
                                    template.execute { keys.createInitialKey(org, SystemActor.ID) },
                                )
                            }
                        },
                    )
                }
            ready.await()
            go.countDown()
            val outcomes = attempts.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            assertTrue(outcomes.all { it.isSuccess }, "a creator threw: $outcomes")
            assertEquals(1, outcomes.count { it.getOrThrow() })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, dsl.fetchCount(TENANT_DATA_KEY, TENANT_DATA_KEY.ORGANISATION_ID.eq(org)))
    }

    @Test
    fun `a value encrypted in its tenant's context decrypts to the same bytes`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        assertTrue(envelope.startsWith("fdk1.1."))
        assertFalse(PLAIN in envelope)
        assertEquals(
            PLAIN,
            TenantDataScope.within(orgA) { cipher.decryptText(orgA, CONTEXT, envelope) },
        )
    }

    @Test
    fun `another tenant cannot decrypt a tenant's envelope`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        assertFailsWith<TenantDataDecryptionException> {
            TenantDataScope.within(orgB) { cipher.decrypt(orgB, CONTEXT, envelope) }
        }
    }

    @Test
    fun `an envelope moved to another context is refused`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        assertFailsWith<TenantDataDecryptionException> {
            TenantDataScope.within(orgA) { cipher.decrypt(orgA, "test:other", envelope) }
        }
    }

    @Test
    fun `a tampered envelope is refused at its nonce and at its tag`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        val payloadStart = envelope.lastIndexOf('.') + 1
        for (index in listOf(payloadStart, envelope.lastIndex)) {
            assertFailsWith<TenantDataDecryptionException>("flipped at $index") {
                TenantDataScope.within(
                    orgA,
                ) { cipher.decrypt(orgA, CONTEXT, flipAt(envelope, index)) }
            }
        }
    }

    @Test
    fun `an envelope whose version is edited is refused`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        val edited = envelope.replaceFirst("fdk1.1.", "fdk1.2.")
        assertFailsWith<TenantDataKeyMissingException> {
            TenantDataScope.within(orgA) { cipher.decrypt(orgA, CONTEXT, edited) }
        }
    }

    @Test
    fun `a tenant's key is refused outside its own context`() {
        assertFailsWith<TenantDataContextException> {
            cipher.encrypt(
                orgA,
                CONTEXT,
                PLAIN.toByteArray(),
            )
        }
        assertFailsWith<TenantDataContextException> {
            TenantDataScope.within(orgB) { cipher.encrypt(orgA, CONTEXT, PLAIN.toByteArray()) }
        }
        val succeeded =
            RequestContexts.with(RequestContext(tenant = TenantContext(orgA))) {
                cipher.encryptText(orgA, CONTEXT, PLAIN)
            }
        assertTrue(succeeded.startsWith("fdk1.1."))
        assertFailsWith<TenantDataContextException> {
            RequestContexts.with(RequestContext(tenant = TenantContext(orgA))) {
                TenantDataScope.within(orgB) { cipher.encrypt(orgA, CONTEXT, PLAIN.toByteArray()) }
            }
        }
    }

    @Test
    fun `a tenant with no key cannot encrypt`() {
        val bare = fixture.createOrganisation("dk-bare")
        assertFailsWith<TenantDataKeyMissingException> {
            TenantDataScope.within(bare) { cipher.encrypt(bare, CONTEXT, PLAIN.toByteArray()) }
        }
    }

    @Test
    fun `no exception message carries the plaintext or the envelope`() {
        val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, PLAIN) }
        val payloadText = envelope.substringAfterLast('.')
        val attempts: List<() -> Unit> =
            listOf(
                { TenantDataScope.within(orgB) { cipher.decrypt(orgB, CONTEXT, envelope) } },
                { cipher.encrypt(orgA, CONTEXT, PLAIN.toByteArray()) },
                { TenantDataScope.within(orgA) { cipher.decrypt(orgA, "test:other", envelope) } },
                {
                    TenantDataScope.within(orgA) {
                        cipher.decrypt(orgA, CONTEXT, flipAt(envelope, envelope.lastIndex))
                    }
                },
                {
                    TenantDataScope.within(orgA) {
                        cipher.decrypt(orgA, CONTEXT, envelope.replaceFirst("fdk1.1.", "fdk1.2."))
                    }
                },
            )
        val failures = attempts.map { runCatching(it).exceptionOrNull() }
        assertTrue(failures.all { it != null }, "an attempt succeeded: $failures")
        val messages = failures.map { it!!.message.orEmpty() }
        assertTrue(
            messages.none { PLAIN in it || envelope in it || payloadText in it },
            messages.toString(),
        )
        val rendered =
            StoredTenantDataKey(
                TenantDataKeyMetadata(
                    id = uuidV7(),
                    organisationId = orgA,
                    keyVersion = 1,
                    status = TenantDataKeyStatus.ACTIVE,
                    algorithm = "AES-256-GCM",
                    kekReference = "config:local1",
                    activatedAt = OffsetDateTime.now(),
                    retiredAt = null,
                    destroyedAt = null,
                ),
                ByteArray(60),
            ).toString()
        assertTrue("[redacted]" in rendered)
    }

    /** Replaces the character at [index] with the one whose base64url value differs in bit 5. */
    private fun flipAt(
        envelope: String,
        index: Int,
    ): String {
        val replacement = ALPHABET[ALPHABET.indexOf(envelope[index]) xor 32]
        return envelope.substring(0, index) + replacement + envelope.substring(index + 1)
    }

    private companion object {
        const val CONTEXT = "test:secret"
        const val PLAIN = "s3cret"
        const val RACERS = 2
        const val TIMEOUT_SECONDS = 60L
        val ALPHABET: List<Char> = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')
    }
}

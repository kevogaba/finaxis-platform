package com.finaxis.platform.common.documents

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.RequestTooLargeException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.application.ServiceUnavailableException
import com.finaxis.platform.common.datakeys.TenantCiphertextSource
import com.finaxis.platform.common.datakeys.TenantDataContextException
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.datakeys.insertPerson
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * The document store against PostgreSQL and SeaweedFS (#535): what reaches storage, who can read
 * it, how tampering is refused, and how a purge and a key rotation leave the rows.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DocumentStoreIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val store: DocumentStore,
    private val purge: DocumentPurge,
    private val context: ApplicationContext,
    transactionManager: PlatformTransactionManager,
) {
    @MockitoSpyBean
    private lateinit var storage: ObjectStorage

    private val keys = context.getBean(TenantDataKeyService::class.java)
    private val transaction = TransactionTemplate(transactionManager)
    private val fixture = JournalSchemaFixture(dsl)
    private val person: UUID by lazy { insertPerson(dsl) }

    @Test
    fun `a stored document reads back and storage holds no plaintext`() {
        val org = tenant()

        val id = stored(org, PDF)

        val row = row(id)
        assertThat(row.status).isEqualTo("STORED")
        assertThat(row.sizeBytes).isEqualTo(PDF.size.toLong())
        assertThat(row.storageKey).matches("[0-9a-f]{64}")
        val bytes = storage.get(row.storageKey!!, PDF.size + 64)!!
        assertThat(String(bytes, Charsets.ISO_8859_1)).doesNotContain(SECRET)
        assertThat(bytes.size).isEqualTo(PDF.size + DocumentCipher.OVERHEAD_BYTES)
        assertThat(row.objectKeyEnc).startsWith("fdk1.")
        val read = within(org) { store.read(org, id) }
        assertThat(read.content).isEqualTo(PDF)
        assertThat(read.contentType).isEqualTo(PDF_TYPE)
    }

    @Test
    fun `only the three types within the size bounds whose bytes match are accepted`() {
        val org = tenant()

        listOf(
            byteArrayOf() to PDF_TYPE,
            PDF to "image/gif",
            PDF to "image/png",
        ).forEach { (content, type) ->
            assertThatThrownBy { stored(org, content, type) }
                .isInstanceOf(InvalidOperationException::class.java)
        }
        val tooLarge = PDF.copyOf(DocumentContentType.MAXIMUM_SIZE_BYTES + 1)
        assertThatThrownBy { stored(org, tooLarge) }
            .isInstanceOf(RequestTooLargeException::class.java)
        assertThat(count(org)).isZero()
        val largest = PDF.copyOf(DocumentContentType.MAXIMUM_SIZE_BYTES)
        val id = stored(org, largest)
        assertThat(within(org) { store.read(org, id) }.content).isEqualTo(largest)
    }

    @Test
    fun `a data file may be larger than a document, up to a bound of its own`() {
        val org = tenant()
        val type = DocumentContentType.DATA_FILE

        fun keep(size: Int) =
            within(org) {
                transaction.execute {
                    val content = ByteArray(size) { 'a'.code.toByte() }
                    store.store(org, content, type.mediaType, person, setOf(type))
                }
            }

        val id = checkNotNull(keep(type.maximumSizeBytes))
        assertThat(within(org) { store.read(org, id) }.content).hasSize(10 * 1024 * 1024)
        assertThatThrownBy { keep(type.maximumSizeBytes + 1) }
            .isInstanceOf(RequestTooLargeException::class.java)
    }

    @Test
    fun `text is kept only where the caller asks for it, and only as UTF-8 without a NUL`() {
        val org = tenant()
        val csv = "a,b\n".toByteArray()
        val type = DocumentContentType.CSV.mediaType

        assertThatThrownBy { stored(org, csv, type) }
            .isInstanceOf(InvalidOperationException::class.java)
        val accepted = setOf(DocumentContentType.CSV)
        listOf(byteArrayOf(0x61, 0xC3.toByte()), byteArrayOf(0x61, 0)).forEach { bytes ->
            assertThatThrownBy {
                within(org) {
                    transaction.execute { store.store(org, bytes, type, person, accepted) }
                }
            }.isInstanceOf(InvalidOperationException::class.java)
        }
        val id =
            checkNotNull(
                within(org) {
                    transaction.execute { store.store(org, csv, type, person, accepted) }
                },
            )
        assertThat(within(org) { store.read(org, id) }.content).isEqualTo(csv)
    }

    @Test
    fun `store needs a transaction and a usable tenant`() {
        val org = tenant()
        val other = tenant()

        assertThatThrownBy { within(org) { store.store(org, PDF, PDF_TYPE, person) } }
            .isInstanceOf(IllegalTransactionStateException::class.java)
        assertThatThrownBy {
            within(other) { transaction.execute { store.store(org, PDF, PDF_TYPE, person) } }
        }.isInstanceOf(TenantDataContextException::class.java)
        assertThat(count(org)).isZero()
    }

    @Test
    fun `a caller holding the organisation row is refused instead of waiting forever`() {
        val org = tenant()

        assertThatThrownBy {
            within(org) {
                transaction.execute {
                    dsl
                        .selectFrom(ORGANISATION)
                        .where(ORGANISATION.ID.eq(org))
                        .forUpdate()
                        .fetch()
                    store.store(org, PDF, PDF_TYPE, person)
                }
            }
        }.satisfies({ assertUnavailable(it) })

        assertThat(count(org)).isZero()
    }

    @Test
    fun `another tenant can neither read nor purge a document`() {
        val org = tenant()
        val other = tenant()
        val id = stored(org, PDF)

        assertThatThrownBy { within(other) { store.read(other, id) } }
            .isInstanceOf(ResourceNotFoundException::class.java)
        assertThatThrownBy { within(other) { store.read(org, id) } }
            .isInstanceOf(TenantDataContextException::class.java)
        assertThatThrownBy { purgeRequest(other, id) }
            .isInstanceOf(ResourceNotFoundException::class.java)
        assertThat(row(id).status).isEqualTo("STORED")
    }

    @Test
    fun `an altered object is refused`() {
        val org = tenant()
        val id = stored(org, PDF)
        val key = row(id).storageKey!!
        val bytes = storage.get(key, PDF.size + 64)!!

        storage.put(key, bytes.clone().also { it[20] = (it[20].toInt() xor 1).toByte() })
        assertIntegrityFailure(org, id)
        storage.put(key, bytes + 0)
        assertIntegrityFailure(org, id)
        storage.delete(key)
        assertIntegrityFailure(org, id)
    }

    @Test
    fun `an altered hash, type or envelope, and a matching hash over other bytes, are refused`() {
        val org = tenant()
        val id = stored(org, PDF)
        val twin = stored(org, PDF)
        val owner = database.ownerDsl
        val original = row(id)

        fun restore() {
            owner
                .update(STORED_OBJECT)
                .set(STORED_OBJECT.SHA256, original.sha256)
                .set(STORED_OBJECT.CONTENT_TYPE, original.contentType)
                .set(STORED_OBJECT.OBJECT_KEY_ENC, original.objectKeyEnc)
                .where(STORED_OBJECT.ID.eq(id))
                .execute()
        }
        owner
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.SHA256, ByteArray(32))
            .where(STORED_OBJECT.ID.eq(id))
            .execute()
        assertIntegrityFailure(org, id)
        restore()
        owner
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.CONTENT_TYPE, "image/png")
            .where(STORED_OBJECT.ID.eq(id))
            .execute()
        assertIntegrityFailure(org, id)
        restore()
        // The other row's envelope is bound to the other row's id.
        owner
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.OBJECT_KEY_ENC, row(twin).objectKeyEnc)
            .where(STORED_OBJECT.ID.eq(id))
            .execute()
        assertIntegrityFailure(org, id)
        restore()
        // Another object's bytes under this row, with a hash that matches them.
        val other = storage.get(row(twin).storageKey!!, PDF.size + 64)!!
        storage.put(original.storageKey!!, other)
        owner
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.SHA256, row(twin).sha256)
            .where(STORED_OBJECT.ID.eq(id))
            .execute()
        assertIntegrityFailure(org, id)
    }

    @Test
    fun `a rolled back caller leaves a pending row the purge removes`() {
        val org = tenant()
        lateinit var id: UUID

        assertThatThrownBy {
            within(org) {
                transaction.execute {
                    id = store.store(org, PDF, PDF_TYPE, person)
                    error("the caller fails")
                }
            }
        }.hasMessage("the caller fails")

        val pending = row(id)
        assertThat(pending.status).isEqualTo("PENDING")
        assertThat(storage.get(pending.storageKey!!, 1)).isNotNull
        purge.run()
        assertThat(row(id).status).describedAs("younger than an hour").isEqualTo("PENDING")
        age(id)
        assertThat(purge.run().failed).isZero()
        assertThat(row(id).status).isEqualTo("PURGED")
        assertThat(row(id).objectKeyEnc).isNotEqualTo(pending.objectKeyEnc)
        assertThat(storage.get(pending.storageKey!!, 1)).isNull()
    }

    @Test
    fun `a failed upload is refused and its row is purged later`() {
        val org = tenant()
        // The bytes arrived, but the answer did not.
        doAnswer { invocation ->
            invocation.callRealMethod()
            throw storeFailure()
        }.whenever(storage).put(any(), any())

        assertThatThrownBy { stored(org, PDF) }.satisfies({ assertUnavailable(it) })

        reset(storage)
        val id =
            dsl
                .select(STORED_OBJECT.ID)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(org))
                .fetchOne()!!
                .value1()!!
        val pending = row(id)
        assertThat(pending.status).isEqualTo("PENDING")
        assertThat(storage.get(pending.storageKey!!, 1)).isNotNull
        age(id)
        purge.run()
        assertThat(row(id).status).isEqualTo("PURGED")
        assertThat(storage.get(pending.storageKey!!, 1)).isNull()
    }

    @Test
    fun `a failed download is refused as unavailable, for as long as the store asked`() {
        val org = tenant()
        val id = stored(org, PDF)
        doThrow(storeFailure(IntegrationFailureKind.RATE_LIMITED, Duration.ofMinutes(2)))
            .whenever(storage)
            .get(any(), any())

        assertThatThrownBy { within(org) { store.read(org, id) } }
            .satisfies({ assertUnavailable(it, Duration.ofMinutes(2)) })
    }

    @Test
    fun `a purge run stops while the store is down and a later one finishes the work`() {
        val org = tenant()
        val ids = List(5) { stored(org, PDF).also { id -> purgeRequest(org, id) } }
        doThrow(storeFailure()).whenever(storage).delete(any())

        assertThat(purge.run().failed).isEqualTo(3)

        verify(storage, times(3)).delete(any())
        assertThat(ids.map { row(it).status }).containsOnly("PURGING")
        reset(storage)
        assertThat(purge.run().failed).isZero()
        assertThat(ids.map { row(it).status }).containsOnly("PURGED")
    }

    @Test
    fun `documents the store refuses to delete do not stop the others`() {
        val org = tenant()
        val ids = List(5) { stored(org, PDF).also { id -> purgeRequest(org, id) } }
        val refused = ids.take(4)
        val refusedKeys = refused.map { row(it).storageKey }
        doAnswer { invocation ->
            if (invocation.getArgument<String>(0) in refusedKeys) {
                throw storeFailure(IntegrationFailureKind.REJECTED)
            }
            invocation.callRealMethod()
        }.whenever(storage).delete(any())

        assertThat(purge.run().failed).isEqualTo(4)

        assertThat(refused.map { row(it).status }).containsOnly("PURGING")
        assertThat(row(ids.last()).status).isEqualTo("PURGED")
        reset(storage)
        purge.run()
    }

    @Test
    fun `an upload the purge overtook is not marked stored`() {
        val org = tenant()
        doAnswer { invocation ->
            invocation.callRealMethod()
            // Another worker, as the job is: its own transaction, never the caller's.
            CompletableFuture
                .runAsync {
                    val id =
                        dsl
                            .select(STORED_OBJECT.ID)
                            .from(STORED_OBJECT)
                            .where(STORED_OBJECT.ORGANISATION_ID.eq(org))
                            .fetchOne()!!
                            .value1()!!
                    age(id)
                    purge.run()
                }.join()
        }.whenever(storage).put(any(), any())

        assertThatThrownBy { stored(org, PDF) }.isInstanceOf(IllegalStateException::class.java)

        reset(storage)
        assertThat(
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(org))
                .fetch { it.value1() },
        ).containsExactly("PURGED")
    }

    @Test
    fun `a purge request destroys the key at once and a failed delete is retried`() {
        val org = tenant()
        val id = stored(org, PDF)
        val before = row(id)

        purgeRequest(org, id)

        val purging = row(id)
        assertThat(purging.status).isEqualTo("PURGING")
        assertThat(purging.objectKeyEnc).isNotEqualTo(before.objectKeyEnc)
        assertThatThrownBy { within(org) { store.read(org, id) } }
            .isInstanceOf(ResourceNotFoundException::class.java)
        purgeRequest(org, id)
        assertThat(row(id).rowVersion)
            .describedAs("a repeat changes nothing")
            .isEqualTo(purging.rowVersion)

        doThrow(storeFailure()).whenever(storage).delete(any())
        val failed = purge.run()
        assertThat(failed.failed).isEqualTo(1)
        assertThat(failed.failureClass).isEqualTo(ObjectStorageException::class.java.name)
        assertThat(row(id).status).isEqualTo("PURGING")

        reset(storage)
        assertThat(purge.run().failed).isZero()
        assertThat(row(id).status).isEqualTo("PURGED")
        assertThat(storage.get(before.storageKey!!, 1)).isNull()
        purgeRequest(org, id)
        assertThat(row(id).status).isEqualTo("PURGED")
    }

    @Test
    fun `rows of every status are re-keyed, so the old version can be destroyed`() {
        val org = tenant()
        val kept = stored(org, PDF)
        val purging = stored(org, PDF).also { purgeRequest(org, it) }
        val purged = stored(org, PDF).also { purgeRequest(org, it) }
        purge.run()
        val pending =
            within(org) {
                var id: UUID? = null
                assertThrows<IllegalStateException> {
                    transaction.execute {
                        id = store.store(org, PDF, PDF_TYPE, person)
                        error("rolled back")
                    }
                }
                id!!
            }
        // One of each status, the purge having taken both marked rows before the last store.
        dsl
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.STATUS, "PURGING")
            .where(STORED_OBJECT.ID.eq(purging))
            .execute()
        assertThat(listOf(kept, purging, purged, pending).map { row(it).status })
            .containsExactly("STORED", "PURGING", "PURGED", "PENDING")
        val source =
            context
                .getBeansOfType(TenantCiphertextSource::class.java)
                .values
                .single { it.sourceName == "stored_object" }
        assertThat(source.countByKeyVersion(org)).isEqualTo(mapOf(1 to 4L))

        keys.rotate(org, person, "rotation")
        assertThatThrownBy { keys.destroy(org, 1, person, "still in use") }
            .isInstanceOf(ConflictException::class.java)
        within(org) { context.getBean(TenantDataRekeyService::class.java).rekey(org) }

        assertThat(source.countByKeyVersion(org)).isEqualTo(mapOf(2 to 4L))
        keys.destroy(org, 1, person, "re-keyed")
        assertThat(within(org) { store.read(org, kept) }.content).isEqualTo(PDF)
    }

    private fun tenant(): UUID =
        fixture.createOrganisation("documents").also { keys.createInitialKey(it, person) }

    private fun <T> within(
        organisationId: UUID,
        block: () -> T,
    ): T = TenantDataScope.within(organisationId, block)

    private fun stored(
        organisationId: UUID,
        content: ByteArray,
        type: String = PDF_TYPE,
    ): UUID =
        within(organisationId) {
            transaction.execute { store.store(organisationId, content, type, person) }
        }

    private fun purgeRequest(
        organisationId: UUID,
        id: UUID,
    ) {
        within(organisationId) {
            transaction.executeWithoutResult { store.requestPurge(organisationId, id, person) }
        }
    }

    private fun row(id: UUID) =
        dsl.selectFrom(STORED_OBJECT).where(STORED_OBJECT.ID.eq(id)).fetchOne()!!

    private fun count(organisationId: UUID): Int =
        dsl.fetchCount(STORED_OBJECT, STORED_OBJECT.ORGANISATION_ID.eq(organisationId))

    private fun age(id: UUID) {
        dsl
            .update(STORED_OBJECT)
            .set(STORED_OBJECT.UPDATED_AT, OffsetDateTime.now().minusHours(2))
            .where(STORED_OBJECT.ID.eq(id))
            .execute()
    }

    private fun assertIntegrityFailure(
        organisationId: UUID,
        id: UUID,
    ) {
        assertThatThrownBy { within(organisationId) { store.read(organisationId, id) } }
            .satisfies({ assertCode(it, "document_store.integrity_failed") })
    }

    private fun storeFailure(
        kind: IntegrationFailureKind = IntegrationFailureKind.UNAVAILABLE,
        retryAfter: Duration? = null,
    ) = ObjectStorageException(kind, "boom", retryAfter = retryAfter)

    private fun assertUnavailable(
        failure: Throwable,
        retryAfter: Duration = ServiceUnavailableException.DEFAULT_RETRY_AFTER,
    ) {
        assertThat(failure).isInstanceOf(ServiceUnavailableException::class.java).hasNoCause()
        assertThat((failure as ServiceUnavailableException).code)
            .isEqualTo("document_store.unavailable")
        assertThat(failure.retryAfter).isEqualTo(retryAfter)
    }

    private fun assertCode(
        failure: Throwable,
        code: String,
    ) {
        assertThat(failure).isInstanceOf(ConflictException::class.java)
        assertThat((failure as ConflictException).code).isEqualTo(code)
    }

    private companion object {
        const val SECRET = "plaintext-marker-of-a-members-identity"
        const val PDF_TYPE = "application/pdf"
        val PDF: ByteArray = "%PDF-1.7\n$SECRET\n".toByteArray()
    }
}

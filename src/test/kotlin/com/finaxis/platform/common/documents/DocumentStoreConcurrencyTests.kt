package com.finaxis.platform.common.documents

import com.finaxis.platform.common.application.ServiceUnavailableException
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.persistence.TransactionLockBound
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.util.UUID

/** Uploads past `max-concurrent-uploads` are refused at once, never queued (#535). */
class DocumentStoreConcurrencyTests {
    private val objects: StoredObjectStore = mock()
    private val storage: ObjectStorage = mock()
    private val cipher: TenantDataCipher = mock()
    private val store =
        DocumentStoreService(
            objects,
            storage,
            cipher,
            mock<PlatformTransactionManager> {
                on { getTransaction(anyOrNull()) } doReturn SimpleTransactionStatus()
            },
            DocumentUploadLimit(properties(uploads = 1), 2),
            mock<TransactionLockBound>(),
        )

    @Test
    fun `a limit that is not below the pool size is refused`() {
        DocumentUploadLimit(properties(uploads = 9), 10)

        assertThatThrownBy { DocumentUploadLimit(properties(uploads = 10), 10) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("maximum-pool-size (10)")
    }

    @Test
    fun `an upload beyond the limit is refused and the permit is returned afterwards`() {
        val organisationId = UUID.randomUUID()
        val refusals = mutableListOf<String>()
        whenever(cipher.encrypt(any(), any(), any())).thenReturn("fdk1.1.sealed")
        whenever(objects.markStored(any(), any(), any())).thenReturn(true)
        var nested = true
        doAnswer {
            if (nested) {
                nested = false
                runCatching { upload(organisationId) }
                    .onFailure { failure ->
                        refusals +=
                            (failure as ServiceUnavailableException).code
                    }
            }
        }.whenever(storage).put(any(), any())

        upload(organisationId)
        upload(organisationId)

        assertThat(refusals).containsExactly("document_store.unavailable")
    }

    private fun properties(uploads: Int) =
        DocumentProperties("http://s3.example", "r", "b", "a", "s", maxConcurrentUploads = uploads)

    private fun upload(organisationId: UUID) =
        TenantDataScope.within(organisationId) {
            store.store(organisationId, "%PDF-1".toByteArray(), "application/pdf", organisationId)
        }
}

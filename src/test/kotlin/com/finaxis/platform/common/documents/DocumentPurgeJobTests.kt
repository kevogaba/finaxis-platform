package com.finaxis.platform.common.documents

import com.finaxis.platform.common.documents.adapter.inbound.jobrunr.DocumentPurgeFailedException
import com.finaxis.platform.common.documents.adapter.inbound.jobrunr.DocumentPurgeJob
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** The purge job fails with a class name only when a row failed. */
class DocumentPurgeJobTests {
    private val purge: DocumentPurge = mock()

    @Test
    fun `a run with a failed row fails with its class name`() {
        whenever(purge.run()).thenReturn(DocumentPurgeResult(1, 1, "a.Failure"))

        assertThatThrownBy { DocumentPurgeJob(purge).run() }
            .isInstanceOf(DocumentPurgeFailedException::class.java)
            .hasMessage("a.Failure")
            .hasNoCause()
    }

    @Test
    fun `a clean run completes`() {
        whenever(purge.run()).thenReturn(DocumentPurgeResult(1, 0))

        DocumentPurgeJob(purge).run()
    }
}

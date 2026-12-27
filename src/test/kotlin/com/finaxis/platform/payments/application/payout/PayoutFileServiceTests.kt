package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doReturnConsecutively
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.assertEquals

/** What the file of a batch holds is still what the batch pays when it is kept (#572). */
class PayoutFileServiceTests {
    private val actor = PaymentActor(uuidV7(), uuidV7())
    private val batch =
        PayoutBatch(
            id = uuidV7(),
            organisationId = actor.organisationId,
            settlementAccountId = uuidV7(),
            fileProfileId = uuidV7(),
            payoutCount = 2,
            totalAmount = BigDecimal("30"),
            currencyCode = "KES",
            status = PayoutBatchStatus.APPROVED,
            proposedBy = actor.actorId,
            proposedAt = Instant.EPOCH,
            decision = null,
            file = null,
            rowVersion = 1,
        )
    private val documents =
        mock<DocumentStore> {
            on { store(any(), any(), any(), any(), any()) } doReturn uuidV7()
        }
    private val checks =
        mock<PayoutBatchChecks> { on { write(any(), any()) } doReturn byteArrayOf(1) }

    @Test
    fun `a payout that failed while the file was made leaves the batch without that file`() {
        val (stays, fails) = List(2) { uuidV7() }
        val batches =
            mock<PayoutBatchStore> {
                on { find(any(), any(), any()) } doReturn batch
                on { payoutIds(any(), eq(PayoutStatus.APPROVED), any()) } doReturn emptyList()
                on { payoutIds(any(), eq(PayoutStatus.ISSUED), any()) } doReturnConsecutively
                    listOf(listOf(stays, fails), listOf(stays))
                on { fileLines(any()) } doReturn emptyList()
            }

        val refused =
            assertThrows<ConflictException> {
                PayoutFileService(mock(), batches, mock(), checks, documents, mock())
                    .export(actor, batch.id)
            }

        assertEquals(PaymentErrors.BATCH_STATE, refused.code)
        verify(batches, never()).markExported(any(), any(), any())
    }
}

package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.AdmissionFeeReceipt
import com.finaxis.platform.member.application.policy.SocietyMoney
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The number and the fee of an admission, with the fee itself faked. */
class MemberAdmissionNumberingTests {
    private val organisation = UUID.randomUUID()
    private val branch = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val member =
        mock<MemberRecord> {
            on { organisationId } doReturn organisation
            on { homeBranchId } doReturn branch
            on { id } doReturn UUID.randomUUID()
        }
    private val numbers =
        mock<MemberNumberAllocator> { on { allocate(organisation, branch) } doReturn "M000001" }
    private val receipt =
        AdmissionFeeReceipt(UUID.randomUUID(), UUID.randomUUID(), "JV-1", replayed = false)
    private val mappingSet = UUID.randomUUID()
    private val fees =
        mock<MemberEntranceFee> {
            on { mappingSetId(organisation) } doReturn mappingSet
            on { post(any(), any()) } doReturn receipt
        }

    @Test
    fun `a fee above zero is posted after the number is taken and named in the log`() {
        val number = numbering().take(member, basis("500"), actor)

        assertEquals("M000001", number.memberNumber)
        assertEquals(
            mapOf(
                "mappingSetId" to mappingSet.toString(),
                "journalEntryId" to receipt.journalEntryId.toString(),
                "journalReference" to "JV-1",
            ),
            number.feeMetadata,
        )
        assertEquals(emptyMap(), number.auditFacts)
        val charge = argumentCaptor<EntranceFeeCharge>()
        verify(fees).post(charge.capture(), eq(actor))
        assertEquals("M000001", charge.firstValue.memberNumber)
        assertEquals(basis("500").fee, charge.firstValue.fee)
        assertEquals(basis("500").admittedOn, charge.firstValue.admittedOn)
        assertEquals(mappingSet, charge.firstValue.mappingSetId)
    }

    @Test
    fun `a reused payment reference is counted for the audit row`() {
        whenever(fees.reusedReferenceCount(any())).thenReturn(2)

        val number = numbering().take(member, basis("500"), actor)

        assertEquals(mapOf("reusedPaymentReferenceCount" to 2), number.auditFacts)
    }

    @Test
    fun `a fee of zero reaches neither the fee checks nor accounting`() {
        val number = numbering().take(member, basis("0"), actor)

        assertEquals(emptyMap(), number.feeMetadata)
        verifyNoInteractions(fees)
    }

    @Test
    fun `a fee that cannot be paid takes no number`() {
        doThrow(ConflictException(code = "member.payment_reference_missing", safeDetail = "No."))
            .whenever(fees)
            .requirePayable(any(), any())

        val refused =
            assertFailsWith<ConflictException> { numbering().take(member, basis("0.01"), actor) }

        assertEquals("member.payment_reference_missing", refused.code)
        verify(numbers, never()).allocate(any(), any())
    }

    private fun numbering() = MemberAdmissionNumbering(numbers, fees, mock(), mock())

    private fun basis(fee: String) =
        AdmissionBasis(
            LocalDate.of(2045, 1, 16),
            UUID.fromString("00000000-0000-7000-8000-000000000001"),
            SocietyMoney(BigDecimal(fee), "TZS"),
        )
}

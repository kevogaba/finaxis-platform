package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.AdmissionFeeDue
import com.finaxis.platform.member.AdmissionFeeReceipt
import com.finaxis.platform.member.MemberAdmissionFee
import com.finaxis.platform.member.application.policy.SocietyMoney
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.beans.factory.ObjectProvider
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The number and the fee of an admission, with the fee provider #544 will supply faked. */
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
    private val posted = mutableListOf<AdmissionFeeDue>()
    private val provider =
        object : MemberAdmissionFee {
            override fun post(admission: AdmissionFeeDue): AdmissionFeeReceipt {
                posted += admission
                return receipt
            }
        }

    @Test
    fun `a fee above zero is posted after the number is taken and named in the log`() {
        val number = numbering(provider).take(member, basis("500"), actor)

        assertEquals("M000001", number.memberNumber)
        assertEquals(
            mapOf(
                "journalEntryId" to receipt.journalEntryId.toString(),
                "journalReference" to "JV-1",
            ),
            number.feeMetadata,
        )
        val due = posted.single()
        assertEquals(BigDecimal("500"), due.amount)
        assertEquals("TZS", due.currencyCode)
        assertEquals(basis("500").admittedOn, due.admittedOn)
        assertEquals(actor, due.actorId)
    }

    @Test
    fun `a fee of zero posts nothing`() {
        val number = numbering(provider).take(member, basis("0"), actor)

        assertEquals(emptyMap(), number.feeMetadata)
        assertEquals(emptyList(), posted)
    }

    @Test
    fun `a fee nothing can post takes no number`() {
        val refused =
            assertFailsWith<ConflictException> {
                numbering(null).take(member, basis("0.01"), actor)
            }

        assertEquals("member.admission_fee_not_supported", refused.code)
        verify(numbers, never()).allocate(any(), any())
    }

    private fun numbering(fee: MemberAdmissionFee?) =
        MemberAdmissionNumbering(
            numbers,
            mock<ObjectProvider<MemberAdmissionFee>> { on { getIfAvailable() } doReturn fee },
        )

    private fun basis(fee: String) =
        AdmissionBasis(
            LocalDate.of(2045, 1, 16),
            UUID.fromString("00000000-0000-7000-8000-000000000001"),
            SocietyMoney(BigDecimal(fee), "TZS"),
        )
}

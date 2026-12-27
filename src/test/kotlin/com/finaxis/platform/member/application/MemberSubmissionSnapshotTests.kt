package com.finaxis.platform.member.application

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.application.policy.SocietyPolicyValues
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A by-law version approved while a submission runs cannot split it: the type rule, the fee and
 * the recorded version id all come from one read.
 */
class MemberSubmissionSnapshotTests {
    private val date = LocalDate.of(2027, 1, 4)
    private val inForce = snapshot(setOf(MemberType.JOINT), "0")
    private val approvedMeanwhile = snapshot(setOf(MemberType.INDIVIDUAL), "500")

    @Test
    fun `one by-law version judges a submission and is recorded on it`() {
        val member =
            mock<MemberRecord> {
                on { id } doReturn uuidV7()
                on { organisationId } doReturn uuidV7()
                on { homeBranchId } doReturn uuidV7()
                on { memberType } doReturn MemberType.JOINT
                on { mandateRule } doReturn MandateRule.ANY_ONE
            }
        val bylaws = mock<SocietyPolicy>()
        whenever(bylaws.forTenant(any(), any())).thenReturn(inForce, approvedMeanwhile)
        val completion = mock<SubmissionCompletion>()
        val draftLock = mock<MemberDraftLock>()
        whenever(draftLock.lock(any(), any(), any())).thenReturn(member)
        whenever(completion.complete(any(), any(), any())).thenReturn(member)

        transaction(bylaws, draftLock, completion).submit(
            MemberActCommand(MemberActor(uuidV7(), member.organisationId), member.id, 0),
            MemberBranchVisibility.TenantWide,
        )

        verify(bylaws, times(1)).forTenant(any(), any())
        verify(completion).complete(any(), any(), eq(inForce.policyVersionId.toString()))
    }

    private fun transaction(
        bylaws: SocietyPolicy,
        draftLock: MemberDraftLock,
        completion: SubmissionCompletion,
    ): MemberSubmissionTransaction {
        val signatory =
            mock<MemberSignatory> { on { status } doReturn MemberStatus.ACTIVE }
        val signatories =
            mock<MemberSignatoryStore> {
                on { lockCurrent(any(), any()) } doReturn listOf(signatory, signatory)
            }
        val mandate =
            mock<MemberDocument> {
                on { type } doReturn MemberDocumentType.MANDATE
            }
        val documents =
            mock<MemberDocumentStore> { on { current(any(), any()) } doReturn listOf(mandate) }
        val identifiers = mock<MemberIdentifierStore>()
        val policy = mock<RegulatoryPolicy> { on { forTenant(any(), any()) } doReturn mock() }
        val dates =
            mock<MemberBusinessDateLookup> {
                on { lockCurrentBusinessDate(any()) } doReturn date
            }
        val consents =
            mock<MemberConsents> {
                on { allows(any(), any(), any<ConsentPurpose>(), anyOrNull()) } doReturn true
            }
        val branches = mock<MemberBranchLookup> { on { isActive(any(), any()) } doReturn true }
        val requirements =
            MemberApplicationRequirements(
                branches,
                MemberSignatoryCompleteness(mock(), signatories, identifiers, policy),
                MemberRelatedPartyCompleteness(mock()),
                MemberHoldings(identifiers, documents, consents),
                mock(),
            )
        return MemberSubmissionTransaction(
            draftLock,
            SubmissionBasis(dates, policy, bylaws),
            requirements,
            completion,
        )
    }

    private fun snapshot(
        types: Set<MemberType>,
        fee: String,
    ) = SocietyPolicySnapshot(
        uuidV7(),
        1,
        SocietyPolicyValues(
            entranceFee = SocietyMoney(BigDecimal(fee), "TZS"),
            exitNoticeDays = null,
            dormancyMonths = null,
            allowedMemberTypes = types,
            minimumShareCapital = null,
        ),
    )
}

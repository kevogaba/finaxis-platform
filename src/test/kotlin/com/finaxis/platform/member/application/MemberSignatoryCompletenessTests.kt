package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.VerificationStatus
import com.finaxis.platform.regulatory.application.policy.EntityIdentifier
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The entity identifiers of the completeness check: no published pack version states them yet, so
 * the pack is a mock.
 */
class MemberSignatoryCompletenessTests {
    private val signatories = mock<MemberSignatoryStore>()
    private val identifiers = mock<MemberIdentifierStore>()
    private val policy = mock<RegulatoryPolicy>(defaultAnswer = Answers.RETURNS_DEEP_STUBS)
    private val completeness =
        MemberSignatoryCompleteness(mock(), signatories, identifiers, policy)
    private val today = LocalDate.of(2027, 1, 4)

    @Test
    fun `a group needs the identifiers its pack asks, and a joint member none`() {
        whenever(
            policy.forTenant(any(), any()).identity.entityRequiredIdentifiers(),
        ).thenReturn(setOf(EntityIdentifier.REGISTRATION_NUMBER, EntityIdentifier.TAX_ID))
        whenever(signatories.lockCurrent(any(), any())).thenReturn(List(2) { signatory() })
        whenever(identifiers.currentIndexes(any(), any()))
            .thenReturn(listOf(held(IdentifierType.REGISTRATION_NUMBER)))

        listOf(MemberType.GROUP, MemberType.CORPORATE).forEach { type ->
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    completeness.requireForSubmission(member(type), today)
                }
            assertEquals("member.entity_identifiers_missing", refusal.code)
        }
        completeness.requireForSubmission(member(MemberType.JOINT), today)

        whenever(identifiers.currentIndexes(any(), any()))
            .thenReturn(
                listOf(held(IdentifierType.REGISTRATION_NUMBER), held(IdentifierType.TAX_ID)),
            )
        completeness.requireForSubmission(member(MemberType.GROUP), today)
    }

    private fun held(type: IdentifierType) =
        StoredIdentifierIndex(
            UUID.randomUUID(),
            type,
            ByteArray(32),
            null,
            VerificationStatus.UNVERIFIED,
        )

    private fun signatory() =
        MemberSignatory(
            id = UUID.randomUUID(),
            signatoryMemberId = UUID.randomUUID(),
            role = "Holder",
            status = MemberStatus.ACTIVE,
            memberNumber = "1",
            displayName = "Signatory",
            homeBranchId = UUID.randomUUID(),
        )

    private fun member(type: MemberType) =
        MemberRecord(
            id = UUID.randomUUID(),
            organisationId = UUID.randomUUID(),
            memberNumber = null,
            memberType = type,
            status = MemberStatus.DRAFT,
            homeBranchId = UUID.randomUUID(),
            displayName = "Entity",
            preferredLanguage = "en",
            person = null,
            addresses = emptyList(),
            mandateRule = MandateRule.ANY_TWO,
            createdBy = null,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            rowVersion = 0,
        )
}

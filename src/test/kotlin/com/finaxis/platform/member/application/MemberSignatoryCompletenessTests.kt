package com.finaxis.platform.member.application

import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.VerificationStatus
import com.finaxis.platform.regulatory.application.policy.EntityIdentifier
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The entity identifiers of the completeness check: no published pack version states them yet, so
 * the pack is a mock.
 */
class MemberSignatoryCompletenessTests {
    private val identifiers = mock<MemberIdentifierStore>()
    private val completeness =
        MemberSignatoryCompleteness(mock(), mock(), identifiers, mock())

    @Test
    fun `a group needs the identifiers its pack asks, and a joint member none`() {
        val required = { setOf(EntityIdentifier.REGISTRATION_NUMBER, EntityIdentifier.TAX_ID) }
        whenever(identifiers.currentIndexes(any(), any()))
            .thenReturn(listOf(held(IdentifierType.REGISTRATION_NUMBER)))

        listOf(MemberType.GROUP, MemberType.CORPORATE).forEach { type ->
            val problems = completeness.entityIdentifierProblems(member(type), required)
            assertEquals(
                listOf("member.entity_identifiers_missing" to "TAX_ID"),
                problems.map { it.requirement.code to it.item },
            )
        }
        assertEquals(
            emptyList(),
            completeness.entityIdentifierProblems(member(MemberType.JOINT), required),
        )

        whenever(identifiers.currentIndexes(any(), any()))
            .thenReturn(
                listOf(held(IdentifierType.REGISTRATION_NUMBER), held(IdentifierType.TAX_ID)),
            )
        assertEquals(
            emptyList(),
            completeness.entityIdentifierProblems(member(MemberType.GROUP), required),
        )
    }

    private fun held(type: IdentifierType) =
        StoredIdentifierIndex(
            UUID.randomUUID(),
            type,
            ByteArray(32),
            null,
            VerificationStatus.UNVERIFIED,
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

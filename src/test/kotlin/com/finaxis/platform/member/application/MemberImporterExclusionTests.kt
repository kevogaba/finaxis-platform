package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.imports.MemberImportBatch
import com.finaxis.platform.member.application.imports.MemberImportStore
import com.finaxis.platform.member.domain.MemberStatus
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who may verify what a legacy import brought in (#550). */
class MemberImporterExclusionTests {
    private val organisation = UUID.randomUUID()
    private val uploader = UUID.randomUUID()
    private val approver = UUID.randomUUID()
    private val batchId = UUID.randomUUID()
    private val batch =
        mock<MemberImportBatch> {
            on { proposedBy } doReturn uploader
            on { decidedBy } doReturn approver
        }
    private val batches =
        mock<MemberImportStore> {
            on { find(organisation, batchId) } doReturn
                batch
        }
    private var denials = 0

    private fun member(importBatchId: UUID?) =
        MemberRecord(
            id = UUID.randomUUID(),
            organisationId = organisation,
            memberNumber = null,
            memberType = MemberType.INDIVIDUAL,
            status = MemberStatus.ACTIVE,
            homeBranchId = UUID.randomUUID(),
            displayName = "Test",
            preferredLanguage = "en",
            person = null,
            addresses = emptyList(),
            mandateRule = null,
            createdBy = null,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            rowVersion = 0,
            importBatchId = importBatchId,
        )

    private fun exclusion(
        secondPersonRequired: Boolean,
    ): Pair<MemberImporterExclusion, MemberImportVerificationSecondPerson> {
        val secondPerson =
            mock<MemberImportVerificationSecondPerson> {
                on { requiredBy(any()) } doReturn secondPersonRequired
            }
        return MemberImporterExclusion(batches, secondPerson) to secondPerson
    }

    @Test
    fun `a member no import brought in is never restricted`() {
        val (exclusion, secondPerson) = exclusion(secondPersonRequired = true)

        assertFalse(exclusion.requireNotImporter(uploader, member(null)) { denials++ })
        assertEquals(0, denials)
        verifyNoInteractions(batches, secondPerson)
    }

    @Test
    fun `someone outside the import verifies without reading the switch`() {
        val (exclusion, secondPerson) = exclusion(secondPersonRequired = true)

        assertFalse(
            exclusion.requireNotImporter(UUID.randomUUID(), member(batchId)) { denials++ },
        )
        assertEquals(0, denials)
        verify(secondPerson, never()).requiredBy(any())
    }

    @Test
    fun `the uploader and the approver are refused and recorded`() {
        val (exclusion, _) = exclusion(secondPersonRequired = true)

        listOf(uploader, approver).forEach { actor ->
            val refusal =
                assertFailsWith<ForbiddenOperationException> {
                    exclusion.requireNotImporter(actor, member(batchId)) { denials++ }
                }
            assertEquals(MemberErrors.VERIFIER_IS_MAKER, refusal.code)
        }
        assertEquals(2, denials)
    }

    @Test
    fun `with the switch off an importer verifies as a self-approval`() {
        val (exclusion, _) = exclusion(secondPersonRequired = false)

        listOf(uploader, approver).forEach { actor ->
            assertTrue(exclusion.requireNotImporter(actor, member(batchId)) { denials++ })
        }
        assertEquals(0, denials)
    }
}

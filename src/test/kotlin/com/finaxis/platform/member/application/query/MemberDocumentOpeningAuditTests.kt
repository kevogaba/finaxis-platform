package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.documents.StoredDocument
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberStatus
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import java.time.Instant
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** The opening of a member's scan is audited before the file is handed out (#543). */
class MemberDocumentOpeningAuditTests {
    private val actor = MemberActor(UUID.randomUUID(), UUID.randomUUID())
    private val member =
        MemberRecord(
            id = UUID.randomUUID(),
            organisationId = actor.organisationId,
            memberNumber = null,
            memberType = MemberType.INDIVIDUAL,
            status = MemberStatus.DRAFT,
            homeBranchId = UUID.randomUUID(),
            displayName = "Test",
            preferredLanguage = "en",
            person = null,
            addresses = emptyList(),
            mandateRule = null,
            createdBy = actor.actorId,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            rowVersion = 0,
        )
    private val file = StoredDocument(byteArrayOf(1), "application/pdf")
    private val guard =
        mock<MemberPermissionGuard> {
            on { branchVisibility(any(), any(), any()) } doReturn
                MemberBranchVisibility.TenantWide
        }
    private val members =
        mock<MemberStore> { on { find(any(), any(), anyOrNull()) } doReturn member }
    private val auditService = mock<AuditService>()

    private fun service(
        type: MemberDocumentType,
        audit: AuditService = auditService,
    ): Pair<MemberDocumentQueryService, UUID> {
        val document =
            MemberDocument(
                UUID.randomUUID(),
                type,
                UUID.randomUUID(),
                null,
                null,
                Instant.EPOCH,
            )
        val documents =
            mock<MemberDocumentStore> {
                on { current(any(), any()) } doReturn listOf(document)
            }
        val files = mock<DocumentStore> { on { read(any(), any()) } doReturn file }
        return MemberDocumentQueryService(guard, members, documents, files, audit) to document.id
    }

    @Test
    fun `an opening that cannot be recorded reads nothing out`() {
        val failing =
            mock<AuditService> {
                on { recordIndependently(any()) } doThrow IllegalStateException("audit down")
            }
        val (service, id) = service(MemberDocumentType.ID_SCAN, failing)

        assertFailsWith<IllegalStateException> { service.content(actor, member.id, id) }
    }

    @Test
    fun `a photo is opened without a record`() {
        val (service, id) = service(MemberDocumentType.PHOTO)

        assertSame(file, service.content(actor, member.id, id))
        verify(auditService, never()).recordIndependently(any())
    }
}

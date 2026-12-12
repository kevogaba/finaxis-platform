package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** A `PATCH` is checked, then locked, then read, then amended as a whole (#52). */
class ManualJournalDraftPatchServiceTests {
    private val journals: ManualJournalStore = mock()
    private val amendments: ManualJournalService = mock()
    private val permissions: AccountingPermissionGuard = mock()
    private val controls: AccountingControls = mock()
    private val service =
        ManualJournalDraftPatchService(journals, amendments, permissions, controls)
    private val organisationId = uuidV7()
    private val actorId = uuidV7()
    private val branchId = uuidV7()
    private val context = AccountingContext(organisationId, null, actorId)
    private val current =
        ManualJournal(
            id = uuidV7(),
            organisationId = organisationId,
            branchId = branchId,
            title = "Stored title",
            externalReference = "DOC-1",
            narrative = "Stored narrative",
            status = ManualJournalStatus.DRAFT,
            statusReason = null,
            transactionDate = LocalDate.of(2027, 1, 1),
            valueDate = LocalDate.of(2027, 1, 2),
            postingDate = LocalDate.of(2027, 1, 3),
            journalEntryId = null,
            createdBy = actorId,
            rowVersion = 3,
        )
    private val storedLines =
        listOf(
            ManualJournalLine(1, uuidV7(), PostingSide.DEBIT, BigDecimal("5"), "KES", null),
            ManualJournalLine(2, uuidV7(), PostingSide.CREDIT, BigDecimal("5"), "KES", null),
        )

    @Test
    fun `a caller without create_manual is refused before anything is read or locked`() {
        doThrow(MissingPermissionException(AccountingPermissions.JOURNAL_CREATE_MANUAL))
            .whenever(permissions)
            .requireTenantPermission(
                actorId,
                organisationId,
                AccountingPermissions.JOURNAL_CREATE_MANUAL,
            )

        assertFailsWith<MissingPermissionException> { service.patch(command()) }

        verifyNoInteractions(journals)
        verifyNoInteractions(amendments)
    }

    @Test
    fun `absent fields are carried over from the locked draft and its stored lines`() {
        stubDraft()

        service.patch(command())

        val amend = argumentCaptor<AmendManualJournalCommand>()
        verify(amendments).amend(amend.capture())
        with(amend.firstValue) {
            assertEquals(3L, expectedRowVersion)
            assertEquals(current.id, journalId)
            assertEquals("Stored title", content.title)
            assertEquals("Stored narrative", content.narrative)
            assertEquals("DOC-1", content.externalReference)
            assertEquals(branchId, content.branchId)
            assertEquals(LocalDate.of(2027, 1, 3), content.postingDate)
            assertEquals(storedLines, content.lines)
        }
        inOrder(journals, amendments) {
            verify(journals).lockForStateChange(organisationId, current.id)
            verify(amendments).amend(amend.firstValue)
        }
    }

    @Test
    fun `named fields replace the stored ones and an explicit null clears a clearable one`() {
        stubDraft()
        val newLines = storedLines.map { it.copy(narrative = "n") }

        service.patch(
            command(
                title = "New title",
                lines = newLines,
                externalReference = Patch.Set(null),
                branchId = Patch.Set(null),
                postingDate = Patch.Set(LocalDate.of(2027, 6, 1)),
            ),
        )

        val amend = argumentCaptor<AmendManualJournalCommand>()
        verify(amendments).amend(amend.capture())
        with(amend.firstValue.content) {
            assertEquals("New title", title)
            assertEquals("Stored narrative", narrative)
            assertNull(externalReference)
            assertNull(branchId)
            assertEquals(LocalDate.of(2027, 6, 1), postingDate)
            assertEquals(LocalDate.of(2027, 1, 1), transactionDate)
            assertEquals(newLines, lines)
        }
    }

    @Test
    fun `an unknown draft is a 404 and is not amended`() {
        doReturn(null).whenever(journals).lockForStateChange(organisationId, current.id)

        assertFailsWith<ResourceNotFoundException> { service.patch(command()) }

        verifyNoInteractions(amendments)
    }

    private fun stubDraft() {
        doReturn(current).whenever(journals).lockForStateChange(organisationId, current.id)
        doReturn(storedLines).whenever(journals).findLines(organisationId, current.id)
    }

    private fun command(
        title: String? = null,
        lines: List<ManualJournalLine>? = null,
        externalReference: Patch<String?> = Patch.Unchanged,
        branchId: Patch<UUID?> = Patch.Unchanged,
        postingDate: Patch<LocalDate?> = Patch.Unchanged,
    ) = PatchManualJournalCommand(
        context = context,
        journalId = current.id,
        expectedRowVersion = 3,
        title = title,
        lines = lines,
        externalReference = externalReference,
        branchId = branchId,
        postingDate = postingDate,
    )
}

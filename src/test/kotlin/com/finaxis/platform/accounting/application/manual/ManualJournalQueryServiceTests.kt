package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The manual-journal list asks the permission guard first and bounds every page (#52). */
class ManualJournalQueryServiceTests {
    private val listing: ManualJournalListing = mock()
    private val permissions: AccountingPermissionGuard = mock()
    private val service =
        ManualJournalQueryService(listing, permissions, PaginationProperties(25, 50))
    private val organisationId = uuidV7()
    private val actorId = uuidV7()

    @Test
    fun `a caller without the view is refused before the store is touched`() {
        doThrow(MissingPermissionException(AccountingPermissions.JOURNAL_VIEW))
            .whenever(permissions)
            .requireTenantPermission(actorId, organisationId, AccountingPermissions.JOURNAL_VIEW)

        assertFailsWith<MissingPermissionException> {
            service.list(ListManualJournalsQuery(organisationId, actorId))
        }
        verifyNoInteractions(listing)
    }

    @Test
    fun `the default page size applies and a short page is the last`() {
        val journal = journal()
        doReturn(listOf(journal))
            .whenever(listing)
            .list(organisationId, ManualJournalStatus.DRAFT, null, 25)

        val page =
            service.list(
                ListManualJournalsQuery(organisationId, actorId, ManualJournalStatus.DRAFT),
            )

        assertEquals(25, page.pageSize)
        assertEquals(listOf(journal), page.items)
        assertNull(page.nextId)
    }

    @Test
    fun `a full page carries the last id as its cursor and resumes before a given one`() {
        val items = listOf(journal(), journal())
        val before = uuidV7()
        doReturn(items).whenever(listing).list(organisationId, null, before, 2)

        val page =
            service.list(ListManualJournalsQuery(organisationId, actorId, null, before, 2))

        assertEquals(items.last().id, page.nextId)
    }

    @Test
    fun `a posting date range is passed to the listing, either bound alone`() {
        val journal = journal()
        val from = LocalDate.of(2027, 1, 1)
        val to = LocalDate.of(2027, 1, 31)
        doReturn(listOf(journal)).whenever(listing).list(organisationId, null, null, 25, from, to)
        doReturn(emptyList<ManualJournal>())
            .whenever(listing)
            .list(organisationId, null, null, 25, from, null)

        val both =
            service.list(
                ListManualJournalsQuery(organisationId, actorId, null, null, null, from, to),
            )
        val fromOnly =
            service.list(
                ListManualJournalsQuery(organisationId, actorId, fromDate = from),
            )

        assertEquals(listOf(journal), both.items)
        assertEquals(emptyList(), fromOnly.items)
    }

    @Test
    fun `a range that ends before it starts is a named refusal and nothing is read`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                service.list(
                    ListManualJournalsQuery(
                        organisationId,
                        actorId,
                        fromDate = LocalDate.of(2027, 2, 1),
                        toDate = LocalDate.of(2027, 1, 31),
                    ),
                )
            }
        assertEquals(PostingErrorCodes.REPORT_RANGE_INVALID, failure.code)
        verifyNoInteractions(listing)
    }

    @Test
    fun `a page size outside the bounds is an invalid_parameter 400 and nothing is read`() {
        listOf(0, -1, 51).forEach { size ->
            val failure =
                assertFailsWith<InvalidRequestException> {
                    service.list(ListManualJournalsQuery(organisationId, actorId, pageSize = size))
                }
            assertEquals("invalid_parameter", failure.code)
        }
        verifyNoInteractions(listing)
        verify(permissions, org.mockito.kotlin.times(3))
            .requireTenantPermission(actorId, organisationId, AccountingPermissions.JOURNAL_VIEW)
    }

    private fun journal() =
        ManualJournal(
            id = uuidV7(),
            organisationId = organisationId,
            branchId = null,
            title = "T",
            externalReference = null,
            narrative = "N",
            status = ManualJournalStatus.DRAFT,
            statusReason = null,
            transactionDate = null,
            valueDate = null,
            postingDate = null,
            journalEntryId = null,
            createdBy = actorId,
        )
}

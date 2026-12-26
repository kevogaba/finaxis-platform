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
            .list(organisationId, DRAFTS, null, 25)

        val page =
            service.list(
                ListManualJournalsQuery(organisationId, actorId, DRAFTS),
            )

        assertEquals(25, page.pageSize)
        assertEquals(listOf(journal), page.items)
        assertNull(page.nextId)
    }

    @Test
    fun `a full page carries the last id as its cursor and resumes before a given one`() {
        val items = listOf(journal(), journal())
        val before = uuidV7()
        doReturn(items).whenever(listing).list(organisationId, ManualJournalFilter(), before, 2)

        val page =
            service.list(
                ListManualJournalsQuery(
                    organisationId,
                    actorId,
                    beforeId = before,
                    pageSize = 2,
                ),
            )

        assertEquals(items.last().id, page.nextId)
    }

    @Test
    fun `the filter is passed to the listing with its search text trimmed`() {
        val journal = journal()
        val filter =
            ManualJournalFilter(
                fromDate = LocalDate.of(2027, 1, 1),
                toDate = LocalDate.of(2027, 1, 31),
                branchId = uuidV7(),
                search = "rent",
            )
        doReturn(listOf(journal)).whenever(listing).list(organisationId, filter, null, 25)

        val page =
            service.list(
                ListManualJournalsQuery(organisationId, actorId, filter.copy(search = " rent ")),
            )

        assertEquals(listOf(journal), page.items)
        listOf(" ", "x".repeat(101)).forEach { text ->
            val refused =
                assertFailsWith<InvalidRequestException> {
                    service.list(
                        ListManualJournalsQuery(
                            organisationId,
                            actorId,
                            ManualJournalFilter(search = text),
                        ),
                    )
                }
            assertEquals("invalid_parameter", refused.code)
        }
    }

    @Test
    fun `a range that ends before it starts is a named refusal and nothing is read`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                service.list(
                    ListManualJournalsQuery(
                        organisationId,
                        actorId,
                        ManualJournalFilter(
                            fromDate = LocalDate.of(2027, 2, 1),
                            toDate = LocalDate.of(2027, 1, 31),
                        ),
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

    private companion object {
        val DRAFTS = ManualJournalFilter(status = ManualJournalStatus.DRAFT)
    }
}

package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingBranchVisibility
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.JournalReversalOwner
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.FakeJournalReadStore
import com.finaxis.platform.accounting.support.NoRecordActors
import com.finaxis.platform.accounting.support.RecordingAccountNames
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The branch-aware journal reads (#52, ADR 0051 decision 9) at the edges a container start cannot
 * afford to visit: what the guard is asked and in which order, what a refused caller can tell
 * apart, and what the window and page bounds refuse before the store is read.
 */
class JournalQueryServiceTests {
    private val tenantWide = mutableSetOf<String>()
    private val branchGrants = mutableSetOf<UUID>()
    private val branchChecks = mutableListOf<UUID>()
    private val tenantChecks = mutableListOf<String>()
    private val visibilityAsks = mutableListOf<String>()

    private val guard =
        object : AccountingPermissionGuard {
            override fun requireTenantPermission(
                actorId: UUID,
                organisationId: UUID,
                permissionCode: String,
            ) {
                tenantChecks += permissionCode
                if (permissionCode !in tenantWide) throw MissingPermissionException(permissionCode)
            }

            override fun requireBreakGlassPermission(
                actorId: UUID,
                organisationId: UUID,
                permissionCode: String,
            ) = error("a read is never break-glass")

            override fun requireBranchPermission(
                actorId: UUID,
                organisationId: UUID,
                branchId: UUID,
                permissionCode: String,
            ) {
                branchChecks += branchId
                val allowed = permissionCode in tenantWide || branchId in branchGrants
                if (!allowed) throw MissingPermissionException(permissionCode)
            }

            override fun branchVisibility(
                actorId: UUID,
                organisationId: UUID,
                permissionCode: String,
            ): AccountingBranchVisibility {
                visibilityAsks += permissionCode
                return if (permissionCode in tenantWide) {
                    AccountingBranchVisibility.TenantWide
                } else {
                    AccountingBranchVisibility.Branches(branchGrants.toSet())
                }
            }
        }

    private val reads = FakeJournalReadStore()
    private val search = RecordingSearchStore()
    private val tenants: AccountingTenantLookup = mock()
    private val bounds = PaginationProperties(defaultPageSize = 2, maxPageSize = 3)
    private val access = JournalAccess(guard, search, reads)
    private val names = RecordingAccountNames()
    private val shares =
        object : JournalReversalOwner {
            override val sourceModule = "shares"
        }
    private val ownership = JournalReversalOwnership(listOf(shares), reads)
    private val posted = PostedJournalAssembler(reads, names, NoRecordActors, ownership)
    private val service = JournalQueryService(access, posted, search, guard, tenants, bounds)

    private val organisation = uuidV7()
    private val actor = uuidV7()
    private val ownBranch = uuidV7()
    private val otherBranch = uuidV7()

    @Test
    fun `a tenant-wide reader sees any journal and learns an unknown id is unknown`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        val journal = seed(branch = otherBranch)

        assertEquals(journal.id, service.get(organisation, journal.id, actor).header.id)
        val missing =
            assertFailsWith<ResourceNotFoundException> {
                service.get(
                    organisation,
                    uuidV7(),
                    actor,
                )
            }
        assertEquals(PostingErrorCodes.JOURNAL_NOT_FOUND, missing.code)
        assertTrue(branchChecks.isEmpty(), "a tenant-wide grant never asks about a branch")
        assertEquals(listOf<Set<UUID>?>(null, null), search.visibleAsked)
    }

    @Test
    fun `the accounts of a journal are named in one read, whatever its line count`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        val journal = seed(branch = ownBranch)
        val accounts = List(3) { uuidV7() }
        reads.putLines(journal.id, accounts.mapIndexed { index, id -> line(index + 1, id) })

        val read = service.get(organisation, journal.id, actor)

        assertEquals(accounts.toSet(), read.accountNames.keys)
        assertEquals(listOf(organisation to accounts.toSet()), names.asked)
    }

    @Test
    fun `a journal names the others of its posting, as far as the reader may see them`() {
        val request = uuidV7()
        val origin = seed(branch = ownBranch, number = 1, request = request)
        val counterpart = seed(branch = otherBranch, number = 2, request = request)
        seed(branch = ownBranch, number = 3)

        branchGrants += ownBranch
        val scoped = service.get(organisation, origin.id, actor)
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        val whole = service.getByNumber(organisation, 2, actor)

        assertEquals(listOf(origin.id), scoped.posting?.map { it.id })
        assertEquals(listOf(origin.id, counterpart.id), whole.posting?.map { it.id })
    }

    @Test
    fun `a journal of a module that reverses its own says which`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        val ordinary = seed(branch = ownBranch, number = 1)
        val owned = seed(branch = ownBranch, number = 2)
        reads.putLines(ordinary.id, listOf(line(1, uuidV7())))
        reads.putLines(owned.id, listOf(line(1, uuidV7()).copy(sourceModule = "shares")))

        assertEquals(null, service.get(organisation, ordinary.id, actor).reversedOnlyBy)
        assertEquals("shares", service.get(organisation, owned.id, actor).reversedOnlyBy)
    }

    @Test
    fun `a branch-scoped reader sees its own branch and gets one 403 for everything else`() {
        branchGrants += ownBranch
        val mine = seed(branch = ownBranch, number = 1)
        val theirs = seed(branch = otherBranch, number = 2)
        val branchless = seed(branch = null, number = 3)

        assertEquals(mine.id, service.get(organisation, mine.id, actor).header.id)
        assertEquals(mine.id, service.getByNumber(organisation, 1, actor).header.id)
        val refusals =
            listOf(
                { service.get(organisation, theirs.id, actor) },
                { service.get(organisation, branchless.id, actor) },
                { service.get(organisation, uuidV7(), actor) },
                { service.getByNumber(organisation, 2, actor) },
                { service.getByNumber(organisation, 99, actor) },
            ).map { read -> assertFailsWith<MissingPermissionException> { read() } }

        assertEquals(
            setOf("Missing permission: ${AccountingPermissions.JOURNAL_VIEW}."),
            refusals.map { it.message }.toSet(),
            "an unknown id, a foreign branch and a branchless journal are one answer",
        )
    }

    @Test
    fun `a caller who holds the view nowhere is refused before any store read`() {
        // The guard owns "a branch grant counts only while the branch is ACTIVE" (#242): a branch
        // it no longer lists leaves the caller with an empty visible set.
        val journal = seed(branch = ownBranch, number = 1)

        listOf(
            { service.get(organisation, journal.id, actor) },
            { service.getByNumber(organisation, 1, actor) },
        ).forEach { read ->
            val refusal = assertFailsWith<MissingPermissionException> { read() }
            assertEquals(
                "Missing permission: ${AccountingPermissions.JOURNAL_VIEW}.",
                refusal.message,
            )
        }

        assertTrue(search.lookups.isEmpty(), "no journal was looked up for a caller with no view")
    }

    @Test
    fun `a branch-scoped lookup is restricted to the visible branches in the store itself`() {
        branchGrants += ownBranch
        val mine = seed(branch = ownBranch, number = 1)

        service.get(organisation, mine.id, actor)

        assertEquals(listOf<Set<UUID>?>(setOf(ownBranch)), search.visibleAsked)
    }

    @Test
    fun `a search with a branch asks the guard at that branch before the branch is looked up`() {
        branchGrants += ownBranch
        whenever(tenants.branchBelongsTo(organisation, otherBranch)).thenReturn(false)

        assertFailsWith<MissingPermissionException> {
            service.search(query(branch = otherBranch))
        }

        assertEquals(listOf(otherBranch), branchChecks)
        assertTrue(search.pages.isEmpty())
    }

    @Test
    fun `a tenant-wide reader naming an unknown branch gets the named 422`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        whenever(tenants.branchBelongsTo(organisation, otherBranch)).thenReturn(false)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                service.search(query(branch = otherBranch))
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, refusal.code)
        assertTrue(search.pages.isEmpty())
    }

    @Test
    fun `a search without a branch needs the view tenant-wide, which a branch grant is not`() {
        branchGrants += ownBranch

        assertFailsWith<MissingPermissionException> { service.search(query()) }

        assertEquals(listOf(AccountingPermissions.JOURNAL_VIEW), tenantChecks)
        assertTrue(search.pages.isEmpty(), "refused before the store is read")
    }

    @Test
    fun `a window past 366 days or reversed is a named 422 and reads nothing`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW

        val wide =
            assertFailsWith<InvalidOperationException> {
                service.search(query(from = FROM, to = FROM.plusDays(366)))
            }
        val reversed =
            assertFailsWith<InvalidOperationException> {
                service.search(query(from = FROM, to = FROM.minusDays(1)))
            }
        service.search(query(from = FROM, to = FROM.plusDays(365)))

        assertEquals(PostingErrorCodes.REPORT_RANGE_TOO_WIDE, wide.code)
        assertEquals(PostingErrorCodes.REPORT_RANGE_INVALID, reversed.code)
        assertEquals(1, search.pages.size, "only the legal window reached the store")
    }

    @Test
    fun `a page size outside the bounds is a 400 invalid_parameter`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW

        listOf(0, -1, 4).forEach { size ->
            val failure =
                assertFailsWith<InvalidRequestException> { service.search(query(size = size)) }
            assertEquals("invalid_parameter", failure.code)
        }
        assertTrue(search.pages.isEmpty())
    }

    @Test
    fun `a page asks for one row more than it returns and the last row is its cursor`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW
        val rows = (1..3).map { seed(branch = null, number = it.toLong()) }
        search.rows = rows

        val page = service.search(query(size = 2))

        assertEquals(3, search.pages.single().limit)
        assertEquals(rows.take(2), page.items)
        assertEquals(JournalSearchCursor(rows[1].postingDate, rows[1].id), page.next)
        assertEquals(2, page.pageSize)

        search.rows = rows.take(2)
        assertNull(service.search(query(size = 2)).next, "a full page with nothing after it")
    }

    @Test
    fun `the default size applies`() {
        tenantWide += AccountingPermissions.JOURNAL_VIEW

        service.search(query())

        assertEquals(bounds.defaultPageSize + 1, search.pages.single().limit)
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun query(
        branch: UUID? = null,
        from: LocalDate = FROM,
        to: LocalDate = FROM.plusDays(30),
        size: Int? = null,
    ) = JournalSearchQuery(
        organisationId = organisation,
        actorId = actor,
        fromDate = from,
        toDate = to,
        branchId = branch,
        pageSize = size,
    )

    private fun seed(
        branch: UUID?,
        number: Long = 1,
        request: UUID = uuidV7(),
    ): JournalEntryView {
        val journal =
            JournalEntryView(
                id = uuidV7(),
                organisationId = organisation,
                branchId = branch,
                postingRequestId = request,
                fiscalPeriodId = uuidV7(),
                entryNumber = number,
                entryType = JournalEntryType.STANDARD,
                reversesJournalEntryId = null,
                postingDate = FROM,
                businessDate = FROM,
                currencyCode = "KES",
                functionalCurrencyCode = "KES",
                totalDebitFunctional = BigDecimal("10.000000"),
                lineCount = 2,
                narrative = null,
                postedAt = Instant.parse("2027-01-15T09:00:00Z"),
                postedBy = actor,
            )
        reads.addJournal(journal)
        search.known += journal
        return journal
    }

    private fun line(
        number: Int,
        accountId: UUID,
    ) = JournalLineView(
        lineNumber = number,
        accountId = accountId,
        side = PostingSide.DEBIT,
        amount = BigDecimal.ONE,
        currencyCode = "KES",
        functionalAmount = BigDecimal.ONE,
        exchangeRate = BigDecimal.ONE,
        narrative = null,
        subledgerReference = null,
        sourceModule = "accounting",
    )

    /** One search as the store was asked for it. */
    private data class SearchCall(
        val limit: Int,
    )

    private class RecordingSearchStore : JournalSearchStore {
        val pages = mutableListOf<SearchCall>()
        val known = mutableListOf<JournalEntryView>()

        /** Every by-id or by-number lookup, in order. */
        val lookups = mutableListOf<String>()

        /** The visible-branch restriction each lookup carried; null is every branch. */
        val visibleAsked = mutableListOf<Set<UUID>?>()
        var rows: List<JournalEntryView> = emptyList()

        @Suppress("LongParameterList")
        override fun search(
            organisationId: UUID,
            fromDate: LocalDate,
            toDate: LocalDate,
            branchId: UUID?,
            fiscalPeriodId: UUID?,
            entryType: JournalEntryType?,
            after: JournalSearchCursor?,
            limit: Int,
        ): List<JournalEntryView> {
            pages += SearchCall(limit)
            return rows
        }

        override fun findVisibleJournal(
            organisationId: UUID,
            journalEntryId: UUID,
            visibleBranchIds: Set<UUID>?,
        ): JournalEntryView? =
            lookup("id", visibleBranchIds) {
                it.organisationId == organisationId && it.id == journalEntryId
            }

        override fun findVisibleJournalByNumber(
            organisationId: UUID,
            entryNumber: Long,
            visibleBranchIds: Set<UUID>?,
        ): JournalEntryView? =
            lookup("number", visibleBranchIds) {
                it.organisationId == organisationId && it.entryNumber == entryNumber
            }

        /** As the adapter's `WHERE`: a branch set admits only those branches, never none. */
        private fun lookup(
            kind: String,
            visibleBranchIds: Set<UUID>?,
            matches: (JournalEntryView) -> Boolean,
        ): JournalEntryView? {
            lookups += kind
            visibleAsked += visibleBranchIds
            return known.firstOrNull {
                matches(it) && (visibleBranchIds == null || it.branchId in visibleBranchIds)
            }
        }
    }

    private companion object {
        val FROM: LocalDate = LocalDate.parse("2027-01-01")
    }
}

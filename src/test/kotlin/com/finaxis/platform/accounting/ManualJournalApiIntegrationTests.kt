package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqManualJournalStore
import com.finaxis.platform.accounting.application.ledger.PostingRetryPolicy
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The manual-journal REST surface over HTTP (#52, ADR 0051): the real security chain, the
 * idempotency filter and `SERIALIZABLE` boundary, the services and PostgreSQL.
 *
 * The token carries the coarse authority each route's `@PreAuthorize` reads; what a caller may
 * actually do is the database's grants, which the services check. Every tenant gets a fresh maker
 * ([ManualJournalFixture.newUser]), never the seeded bootstrap administrator.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class ManualJournalApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    manual: ManualJournalService,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    /**
     * Spied so one test can make approval lose every serialization race. The store is a plain
     * component (no transaction advice), unlike the service, whose `MANDATORY` method a spy over
     * its proxy would be refused before the stub ran.
     */
    @MockitoSpyBean
    private lateinit var store: JooqManualJournalStore

    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val json = JsonMapper.builder().build()

    @Test
    fun `a journal is drafted, amended, submitted and approved by a second person, posting once`() {
        val tenant = tenant("api-flow")
        val created =
            create(tenant, tenant.maker, lines(tenant, "100.00"), reference = "DOC-1")
                .andExpect { status { isCreated() } }
                .body()
        val id = created.id()
        assertEquals("DRAFT", created.text("status"))
        assertEquals(0, created.node("row_version").asInt())
        assertEquals("DOC-1", created.text("external_reference"))
        assertEquals("100.000000", created.node("lines").get(0).text("amount"))
        // A functional-currency line is stored at par: rate 1 and its own amount.
        assertEquals("1.0000000000", created.node("lines").get(0).text("functional_per_unit_rate"))
        assertEquals("100.000000", created.node("lines").get(0).text("functional_amount"))
        assertEquals(
            1,
            created
                .node("lines")
                .get(0)
                .get("line_number")
                .asInt(),
        )

        val amended =
            patch(
                tenant,
                tenant.maker,
                id,
                """{"row_version":0,"title":"Reviewed","external_reference":null,""" +
                    """"lines":${lines(tenant, "250.50")}}""",
            ).andExpect { status { isOk() } }.body()
        assertEquals(1, amended.node("row_version").asInt())
        assertEquals("Reviewed", amended.text("title"))
        assertNull(amended.optText("external_reference"), "an explicit null clears it")
        assertEquals("Correct a mis-posting", amended.text("narrative"), "absent is kept")
        assertEquals("250.500000", amended.node("lines").get(1).text("amount"))

        act(tenant, tenant.maker, id, "submit", "{}").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING_APPROVAL") }
        }
        val approved =
            act(tenant, tenant.checker, id, "approve", """{"reason":"Reviewed"}""")
                .andExpect { status { isOk() } }
                .body()

        val entry = approved.text("journal_entry_id")
        assertPostedOnce(tenant, id, approved)
        val maker = tenant.maker.toString()
        val checker = tenant.checker.toString()
        assertEquals(listOf(maker, null, null), people(created.root))
        assertEquals(listOf(maker, maker, checker), people(approved.node("manual_journal")))

        get(tenant, "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id").also {
            assertEquals(listOf(maker, maker, checker), people(it.root))
            assertEquals("POSTED", it.text("status"))
            assertEquals(entry, it.text("journal_entry_id"))
        }
    }

    /** The ids of who created, last submitted and approved a journal. */
    private fun people(journal: JsonNode): List<String?> =
        listOf("created_by", "submitted_by", "approved_by").map { field ->
            journal
                .get(field)
                .takeUnless { it.isNull }
                ?.get("id")
                ?.asString()
        }

    @Test
    fun `a maker approving their own submission is a named 403, DENIED, and posts nothing`() {
        val tenant = tenant("api-self")
        val id = create(tenant, tenant.maker, lines(tenant, "75.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }

        act(tenant, tenant.maker, id, "approve", "{}").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_SELF_APPROVAL) }
        }

        assertEquals(1, denied(tenant, "journal.approve"))
        assertEquals("PENDING_APPROVAL", statusOf(id))
        assertEquals(0, fx.journalCount(tenant))
    }

    @Test
    fun `a draft is amended by its maker only, from its current version, and not once submitted`() {
        val tenant = tenant("api-amend")
        val id = create(tenant, tenant.maker, lines(tenant, "10.00")).body().id()
        patch(tenant, tenant.maker, id, """{"row_version":0,"title":"One"}""")
            .andExpect { status { isOk() } }

        patch(tenant, tenant.maker, id, """{"row_version":0,"title":"Stale"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_STALE) }
        }
        patch(tenant, tenant.checker, id, """{"row_version":1,"title":"Mine"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_NOT_THE_MAKER) }
        }
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }
        patch(tenant, tenant.maker, id, """{"row_version":1,"title":"Late"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_NOT_EDITABLE) }
        }

        assertEquals("One", get(tenant, "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id").text("title"))
    }

    @Test
    fun `a draft and its revisions name each account as it is called now, to any journal reader`() {
        val tenant = tenant("api-names")
        val id = create(tenant, tenant.maker, lines(tenant, "10.00")).body().id()
        patch(tenant, tenant.maker, id, """{"row_version":0,"title":"Second"}""")
            .andExpect { status { isOk() } }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_NAME, "Cash at bank")
            .where(GL_ACCOUNT.ID.eq(tenant.cashAccountId))
            .execute()
        val reader = fx.newUser("api-names-reader")
        tenants.grantTenantPermissionsExactly(tenant.organisationId, reader, "journal.view")

        val path = "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id"
        val detail = getRaw(tenant, reader, path).body().node("lines")
        val revision = getRaw(tenant, reader, "$path/revisions").body().node("items").get(0)
        listOf(detail, revision.get("lines")).forEach { lines ->
            assertEquals(listOf("5010", "1010"), lines.values().map { it.text("account_code") })
            assertEquals("Cash at bank", lines.get(1).text("account_name"))
        }
    }

    @Test
    fun `an amendment keeps the version it replaced, readable under revisions`() {
        val tenant = tenant("api-revisions")
        val id =
            create(tenant, tenant.maker, lines(tenant, "10.00"), title = "First", reference = "R-1")
                .body()
                .id()
        val path = "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/revisions"
        assertEquals(0, get(tenant, path).node("items").size(), "never amended is an empty page")

        patch(
            tenant,
            tenant.maker,
            id,
            """{"row_version":0,"title":"Second","lines":${lines(tenant, "20.00")}}""",
        ).andExpect { status { isOk() } }
        patch(tenant, tenant.maker, id, """{"row_version":1,"narrative":"Changed"}""")
            .andExpect { status { isOk() } }

        val page = get(tenant, path)
        val items = page.node("items").values().toList()
        assertEquals(listOf(1, 2), items.map { it.get("revision_number").asInt() })
        assertEquals(listOf(0, 1), items.map { it.get("replaced_row_version").asInt() })
        assertEquals("First", items[0].text("title"))
        assertEquals("R-1", items[0].text("external_reference"))
        assertEquals("10.000000", items[0].get("lines").get(0).text("amount"))
        assertEquals("Second", items[1].text("title"))
        assertEquals("20.000000", items[1].get("lines").get(0).text("amount"))
        assertEquals(2, page.node("page").get("total_items").asInt())
        assertEquals(1, get(tenant, "$path?page=1&size=1").node("items").size())
        listOf("size=0", "page=-1").forEach { query ->
            getRaw(tenant, tenant.maker, "$path?$query").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
        getRaw(tenant, tenant.maker, "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${uuidV7()}/revisions")
            .andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND) }
            }
    }

    @Test
    fun `a rejected journal returns to draft and a draft can be cancelled by its maker`() {
        val tenant = tenant("api-reject")
        val id = create(tenant, tenant.maker, lines(tenant, "30.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }

        act(tenant, tenant.checker, id, "reject", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED) }
        }
        act(tenant, tenant.checker, id, "reject", """{"reason":"Wrong accounts"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("DRAFT") }
            jsonPath("$.status_reason") { value("Wrong accounts") }
        }
        act(tenant, tenant.checker, id, "cancel", "{}").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_NOT_THE_MAKER) }
        }
        act(tenant, tenant.maker, id, "cancel", """{"reason":"Superseded"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }
        act(tenant, tenant.maker, id, "submit", "{}").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED) }
        }

        assertEquals(
            listOf("SUBMIT", "REJECT", "CANCEL"),
            fx.transitionNames(tenant, UUID.fromString(id)),
        )
        assertEquals(0, fx.journalCount(tenant))
    }

    @Test
    fun `an administrator cancels a stranded draft with a reason and nobody else may`() {
        val tenant = tenant("api-stranded")
        val admin = fx.newAdministrator(tenant, "api-stranded-admin")
        val plain = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, plain, "journal.view")
        val id = create(tenant, tenant.maker, lines(tenant, "40.00")).body().id()

        act(tenant, plain, id, "cancel-stranded", """{"reason":"Left"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: accounting_draft.cancel.") }
        }
        act(tenant, admin, id, "cancel-stranded", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED) }
        }
        assertEquals(1, denied(tenant, "journal.cancel_stranded", "forbidden"))
        assertEquals(
            1,
            denied(
                tenant,
                "journal.cancel_stranded",
                PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED,
            ),
        )
        assertEquals("DRAFT", statusOf(id))

        act(tenant, admin, id, "cancel-stranded", """{"reason":"The maker left"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
        }
        act(tenant, admin, id, "cancel-stranded", """{"reason":"Again"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED) }
        }
        assertEquals(listOf("CANCEL"), fx.transitionNames(tenant, UUID.fromString(id)))
    }

    @Test
    fun `the list is a newest-first keyset walk, filters by status and stays in its tenant`() {
        val tenant = tenant("api-list")
        val other = tenant("api-list-other")
        fx.create(other, other.maker, "5.00")
        val drafts = (1..5).map { fx.create(tenant, tenant.maker, "$it.00").id }
        fx.submit(tenant, tenant.maker, drafts[0])
        fx.submit(tenant, tenant.maker, drafts[1])
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS
        val expected =
            dsl
                .select(MANUAL_JOURNAL.ID)
                .from(MANUAL_JOURNAL)
                .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(MANUAL_JOURNAL.ID.desc())
                .fetch(MANUAL_JOURNAL.ID)
                .map { it.toString() }
        assertEquals(5, expected.size)

        val seen = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val query = "size=2" + cursor?.let { "&cursor=$it" }.orEmpty()
            val page = get(tenant, "$base?$query")
            assertEquals(2, page.node("page_size").asInt())
            seen += page.node("items").values().map { it.text("id") }
            cursor = page.optText("next_cursor")
            pages++
        } while (cursor != null && pages < 10)
        assertEquals(expected, seen)
        assertEquals(3, pages, "5 rows at 2 a page: a short last page ends the walk")
        assertEquals(0, get(tenant, "$base?size=2&cursor=${expected.last()}").node("items").size())

        val pending = get(tenant, "$base?status=PENDING_APPROVAL")
        assertEquals(
            setOf(drafts[0].toString(), drafts[1].toString()),
            pending
                .node("items")
                .values()
                .map { it.text("id") }
                .toSet(),
        )
        assertTrue(pending.node("items").values().all { it.text("status") == "PENDING_APPROVAL" })
        assertTrue(pending.node("items").get(0).get("lines") == null, "summaries carry no lines")
        assertEquals(3, get(tenant, "$base?status=DRAFT").node("items").size())
        assertEquals(0, get(tenant, "$base?status=POSTED").node("items").size())
    }

    @Test
    fun `the list filters by branch and by the text of a title or a reference`() {
        val tenant = tenant("api-textfilter")
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS
        val lines = lines(tenant, "10.00")

        fun created(
            title: String,
            reference: String?,
        ) = create(tenant, tenant.maker, lines, title, reference).body().id()
        val rent = created("Rent accrual 100%", "INV-7")
        val stock = created("Stock write-off", "RENT-1")
        val fees = created("Fees_due", null)
        dsl
            .update(MANUAL_JOURNAL)
            .setNull(MANUAL_JOURNAL.BRANCH_ID)
            .where(MANUAL_JOURNAL.ID.eq(UUID.fromString(fees)))
            .execute()

        fun ids(query: String) =
            get(tenant, "$base?$query")
                .node("items")
                .values()
                .map { it.text("id") }

        assertEquals(listOf(stock, rent), ids("q=rent"), "newest first, any case")
        assertEquals(listOf(rent), ids("q=accr"), "any part of a title")
        assertEquals(emptyList(), ids("q=NV-7"), "only the start of a reference")
        assertEquals(listOf(rent), ids("q=0%"), "a wildcard is an ordinary character")
        assertEquals(listOf(fees), ids("q=s_d"))
        assertEquals(listOf(stock, rent), ids("branch_id=${tenant.branchId}"))
        assertEquals(emptyList(), ids("branch_id=${UUID.randomUUID()}"))
        assertEquals(emptyList(), ids("q=rent&status=POSTED"), "the filters combine")
    }

    @Test
    fun `the list filters by posting date, inclusively, excluding undated drafts, in its tenant`() {
        val tenant = tenant("api-datefilter")
        val other = tenant("api-datefilter-other")
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        // The create route takes no posting date, so a draft is dated by a direct update.
        fun dated(
            owner: ManualJournalFixture.Tenant,
            date: LocalDate?,
            amount: String,
        ): String {
            val id = fx.create(owner, owner.maker, amount).id
            if (date != null) {
                dsl
                    .update(MANUAL_JOURNAL)
                    .set(MANUAL_JOURNAL.POSTING_DATE, date)
                    .where(MANUAL_JOURNAL.ID.eq(id))
                    .execute()
            }
            return id.toString()
        }
        val early = dated(tenant, LocalDate.of(2027, 1, 10), "1.00")
        val mid = dated(tenant, LocalDate.of(2027, 1, 20), "2.00")
        val late = dated(tenant, LocalDate.of(2027, 2, 10), "3.00")
        val undated = dated(tenant, null, "4.00")
        dated(other, LocalDate.of(2027, 1, 20), "5.00")
        fx.submit(tenant, tenant.maker, UUID.fromString(late))

        fun ids(query: String) =
            get(tenant, "$base?$query")
                .node("items")
                .values()
                .map { it.text("id") }
                .toSet()

        assertEquals(setOf(early, mid, late, undated), ids("size=50"))
        assertEquals(setOf(mid), ids("from=15-01-2027&to=31-01-2027"))
        assertEquals(setOf(early, mid), ids("from=10-01-2027&to=20-01-2027"), "inclusive")
        assertEquals(setOf(mid, late), ids("from=20-01-2027"))
        assertEquals(setOf(early, mid), ids("to=20-01-2027"))
        assertEquals(setOf(mid), ids("from=20-01-2027&to=20-01-2027"))
        assertEquals(emptySet(), ids("from=01-03-2027"))
        assertEquals(setOf(mid), ids("from=15-01-2027&status=DRAFT"), "late is pending")
        assertEquals(setOf(late), ids("from=15-01-2027&status=PENDING_APPROVAL"))
        assertEquals(setOf(early, mid), ids("from=01-01-2027&status=DRAFT"))
        assertEquals(
            setOf(mid),
            ids("from=01-01-2027&to=31-01-2027&size=1"),
            "newest first, bounded",
        )
        val first = get(tenant, "$base?from=01-01-2027&size=2")
        assertEquals(listOf(late, mid), first.node("items").values().map { it.text("id") })
        val second =
            get(tenant, "$base?from=01-01-2027&size=2&cursor=${first.optText("next_cursor")}")
        assertEquals(listOf(early), second.node("items").values().map { it.text("id") })
        assertEquals(null, second.optText("next_cursor"), "a short page ends the walk")

        getRaw(tenant, tenant.maker, "$base?from=31-01-2027&to=01-01-2027").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.report_range_invalid") }
        }
        listOf("from=2027-01-15", "to=15%2F01%2F2027", "from=32-01-2027", "to=").forEach { query ->
            getRaw(tenant, tenant.maker, "$base?$query").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
    }

    @Test
    fun `another tenant's journal is a 404 on every id route and stays unchanged`() {
        val mine = tenant("api-mine")
        val theirs = tenant("api-theirs")
        val admin = fx.newAdministrator(mine, "api-mine-admin")
        val foreign = fx.create(theirs, theirs.maker, "9.00").id.toString()
        val before = snapshot(foreign)
        val notFound = PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        listOf("", "/revisions").forEach { suffix ->
            getRaw(mine, mine.maker, "$base/$foreign$suffix").andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(notFound) }
            }
        }
        patch(mine, mine.maker, foreign, """{"row_version":0,"title":"Hijacked"}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value(notFound) }
        }
        listOf("submit", "cancel").forEach { act ->
            act(mine, mine.maker, foreign, act, "{}").andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(notFound) }
            }
        }
        listOf("approve", "reject", "cancel-stranded").forEach { act ->
            act(mine, admin, foreign, act, """{"reason":"x"}""").andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(notFound) }
            }
        }

        assertEquals(before, snapshot(foreign), "another tenant's row must not move")
        assertEquals(0, fx.journalCount(theirs))
    }

    @Test
    fun `a caller without the permission gets the named 403 and nothing is written`() {
        val tenant = tenant("api-403")
        val viewer = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, viewer, "journal.view")
        val id = create(tenant, tenant.maker, lines(tenant, "20.00")).body().id()
        val before = snapshot(id)
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        create(tenant, viewer, lines(tenant, "1.00")).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: journal.create_manual.") }
        }
        patch(tenant, viewer, id, """{"row_version":0,"title":"x"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: journal.create_manual.") }
        }
        mapOf(
            "submit" to "journal.submit",
            "approve" to "journal.approve",
            "reject" to "journal.approve",
            "cancel" to "journal.create_manual",
            "cancel-stranded" to "accounting_draft.cancel",
        ).forEach { (act, code) ->
            act(tenant, viewer, id, act, """{"reason":"x"}""").andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: $code.") }
            }
        }
        // Held: the view, so the reads are answered.
        getRaw(tenant, viewer, "$base/$id").andExpect { status { isOk() } }
        getRaw(tenant, viewer, base).andExpect { status { isOk() } }

        assertEquals(before, snapshot(id))
        assertEquals(1, draftCount(tenant.organisationId))
    }

    @Test
    fun `a caller without the view is refused every read, naming the view`() {
        val tenant = tenant("api-noview")
        val blind = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, blind, "gl_account.view")
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        listOf(base, "$base/${uuidV7()}", "$base/${uuidV7()}/revisions").forEach { path ->
            getRaw(tenant, blind, path).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: journal.view.") }
            }
        }
    }

    @Test
    fun `the PLATFORM organisation is refused on reads and writes over the real stack`() {
        val platform =
            tenant("api-root-org").copy(organisationId = PlatformOrganisation.ID)
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        getRaw(platform, platform.maker, base).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }
        create(platform, platform.maker, lines(platform, "1.00")).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }
        act(platform, platform.maker, uuidV7().toString(), "approve", "{}").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }

        assertEquals(0, draftCount(PlatformOrganisation.ID))
    }

    @Test
    fun `an approval replayed with the same key returns the same journal and posts once`() {
        val tenant = tenant("api-replay")
        val id = create(tenant, tenant.maker, lines(tenant, "60.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }
        val key = uuidV7().toString()
        val path = "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/approve"

        val first = postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response
        val second = postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response

        assertEquals(200, first.status)
        assertEquals(200, second.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertNull(first.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(1, fx.journalCount(tenant), "the journal was posted once")
        assertEquals(listOf("SUBMIT", "APPROVE"), fx.transitionNames(tenant, UUID.fromString(id)))

        act(tenant, tenant.checker, id, "approve", "{}").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED) }
        }
        assertEquals(1, fx.journalCount(tenant), "a fresh key does not post it again")
    }

    @Test
    fun `a create replayed with the same key is one draft, and the key cannot carry a new body`() {
        val tenant = tenant("api-create-replay")
        val key = uuidV7().toString()
        val body = createBody(tenant, lines(tenant, "11.00"))
        val path = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        val first = postRaw(tenant, tenant.maker, path, body, key).andReturn().response
        val second = postRaw(tenant, tenant.maker, path, body, key).andReturn().response

        assertEquals(201, first.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals(first.getHeader("Location"), second.getHeader("Location"))
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(1, draftCount(tenant.organisationId))

        postRaw(tenant, tenant.maker, path, createBody(tenant, lines(tenant, "12.00")), key)
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("idempotency_key_reused") }
            }
        assertEquals(1, draftCount(tenant.organisationId))
    }

    @Test
    fun `malformed ids, cursors, pages and bodies are exact 400s, never 500s`() {
        val tenant = tenant("api-malformed")
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS
        val good = lines(tenant, "1.00")

        listOf("$base/not-a-uuid", "$base/not-a-uuid/revisions").forEach { path ->
            getRaw(tenant, tenant.maker, path).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
        listOf("submit", "approve", "reject", "cancel", "cancel-stranded").forEach { act ->
            postRaw(tenant, tenant.maker, "$base/not-a-uuid/$act", "{}").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("invalid_parameter") }
            }
        }
        listOf("size=0", "size=101", "size=x", "cursor=%20", "cursor=a%2Fb", "status=NOPE")
            .forEach { query ->
                getRaw(tenant, tenant.maker, "$base?$query").andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
            }
        val head = """"title":"T","narrative":"N""""
        mapOf(
            """{$head}""" to "validation_failed",
            """{"narrative":"N","lines":$good}""" to "validation_failed",
            """{"title":"${"t".repeat(201)}","narrative":"N","lines":$good}""" to
                "validation_failed",
            """{$head,"lines":null}""" to "validation_failed",
            """{$head,"lines":[]}""" to "validation_failed",
            """{$head,"lines":$good,"external_reference":"${"x".repeat(101)}"}""" to
                "validation_failed",
            """{$head,"lines":[null]}""" to "invalid_json",
            """{$head,"lines":[{"side":"DEBIT"}]}""" to "validation_failed",
            """{$head,"lines":${good.replace("1.00", "1.0000001")}}""" to "validation_failed",
            """{$head,"lines":${good.replace("1.00", "abc")}}""" to "validation_failed",
            """{$head,"lines":${good.replace("KES", "kes")}}""" to "validation_failed",
            """{$head,"lines":$good,"posting_date":"2027-01-15"}""" to "invalid_json",
            """{$head,"lines":$good,"organisation_id":"${uuidV7()}"}""" to "invalid_json",
            """{$head,"lines":$good,"created_by":"${uuidV7()}"}""" to "invalid_json",
            """{$head,"lines":$good,"status":"POSTED"}""" to "invalid_json",
            "not json" to "invalid_json",
        ).forEach { (body, code) ->
            postRaw(tenant, tenant.maker, base, body).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(code) }
            }
        }
        assertEquals(0, draftCount(tenant.organisationId))
    }

    @Test
    fun `malformed patch bodies are exact 400s and move nothing`() {
        val tenant = tenant("api-malformed-patch")
        val id = create(tenant, tenant.maker, lines(tenant, "1.00")).body().id()
        mapOf(
            "{}" to "validation_failed",
            """{"row_version":0}""" to "validation_failed",
            """{"title":"x"}""" to "validation_failed",
            """{"row_version":-1,"title":"x"}""" to "validation_failed",
            """{"row_version":0,"title":null}""" to "invalid_json",
            """{"row_version":0,"narrative":null}""" to "invalid_json",
            """{"row_version":0,"lines":null}""" to "invalid_json",
            """{"row_version":0,"lines":[null]}""" to "invalid_json",
            """{"row_version":0,"lines":[]}""" to "validation_failed",
            """{"row_version":0,"external_reference":"${"x".repeat(101)}"}""" to
                "validation_failed",
        ).forEach { (body, code) ->
            patch(tenant, tenant.maker, id, body).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(code) }
            }
        }
        assertEquals(1, draftCount(tenant.organisationId))
        assertEquals(0, snapshot(id)?.get(1)?.toString()?.toInt())
    }

    @Test
    fun `a foreign draft line waits for its conversion, which submission requires`() {
        val tenant = tenant("api-fx-draft")
        val (created, _) = bareForeignDraft(tenant)
        val usdLine = created.node("lines").get(0)
        assertTrue(usdLine.get("functional_per_unit_rate").isNull, "a draft foreign line has none")
        assertTrue(usdLine.get("functional_amount").isNull)
        // A functional-currency line comes back at par: rate 1 and its own amount.
        val kesLine = created.node("lines").get(1)
        val rate = BigDecimal(kesLine.text("functional_per_unit_rate"))
        assertEquals(0, BigDecimal.ONE.compareTo(rate))
        assertEquals(0, BigDecimal(kesLine.text("amount")).compareTo(functionalAmount(kesLine)))

        act(tenant, tenant.maker, created.id(), "submit", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.EXCHANGE_RATE_REQUIRED) }
        }
    }

    @Test
    fun `an amendment adds the conversion, which revisions keep, and approval posts the rate`() {
        val tenant = tenant("api-fx-amend")
        val (created, usdCash) = bareForeignDraft(tenant)
        val id = created.id()
        val converted = convertedLine("DEBIT", usdCash, "100.00", "USD", "129.5", "12950.00")
        val kes = line("CREDIT", tenant.cashAccountId, "12950.00")

        val amended =
            patch(tenant, tenant.maker, id, """{"row_version":0,"lines":[$converted,$kes]}""")
                .andExpect { status { isOk() } }
                .body()
        val usdLine = amended.node("lines").get(0)
        assertEquals(0, BigDecimal("129.5").compareTo(BigDecimal(usdLine.text(RATE_FIELD))))
        // A PATCH that leaves the lines alone carries the conversion over.
        val renamed =
            patch(tenant, tenant.maker, id, """{"row_version":1,"title":"Renamed"}""")
                .andExpect { status { isOk() } }
                .body()
        assertEquals("12950.000000", renamed.node("lines").get(0).text("functional_amount"))
        val items =
            get(tenant, "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/revisions").node("items")
        assertTrue(
            items
                .get(0)
                .get("lines")
                .get(0)
                .get("functional_amount")
                .isNull,
        )
        val replaced = items.get(1).get("lines").get(0)
        assertEquals("129.5000000000", replaced.text(RATE_FIELD))

        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }
        val approved =
            act(tenant, tenant.checker, id, "approve", """{"reason":"Reviewed"}""")
                .andExpect { status { isOk() } }
                .body()

        assertEquals("POSTED", approved.node("manual_journal").text("status"))
        val posted =
            dsl
                .select(JOURNAL_LINE.CURRENCY_CODE, JOURNAL_LINE.EXCHANGE_RATE)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch()
        assertEquals(listOf("USD", "KES"), posted.map { it.value1()?.trim() })
        assertEquals(0, BigDecimal("129.5").compareTo(posted[0].value2()))
        assertEquals(0, BigDecimal.ONE.compareTo(posted[1].value2()))
    }

    @Test
    fun `a conversion that disagrees or is half given is a named 422, a malformed one a 400`() {
        val tenant = tenant("api-fx-refused")
        val usdCash = fx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val kes = line("CREDIT", tenant.cashAccountId, "12950.00")

        fun refused(
            usd: String,
            status: Int,
            code: String,
        ) {
            val response =
                postRaw(
                    tenant,
                    tenant.maker,
                    ApiPaths.ACCOUNTING_MANUAL_JOURNALS,
                    createBody(tenant, "[$usd,$kes]"),
                ).andReturn().response
            assertEquals(status, response.status, response.contentAsString)
            assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
        }
        // 100.00 x 129.5 is 12950.00: the amount, the rate and the functional amount disagree.
        refused(
            convertedLine("DEBIT", usdCash, "100.00", "USD", "129.5", "12000.00"),
            422,
            PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH,
        )
        // The rate written the other way round is refused the same way.
        refused(
            convertedLine("DEBIT", usdCash, "100.00", "USD", "0.0077", "12950.00"),
            422,
            PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH,
        )
        refused(
            convertedLine("DEBIT", usdCash, "100.00", "USD", "129.5", null),
            422,
            PostingErrorCodes.EXCHANGE_RATE_REQUIRED,
        )
        refused(
            convertedLine("DEBIT", usdCash, "100.00", "USD", null, "12950.00"),
            422,
            PostingErrorCodes.EXCHANGE_RATE_REQUIRED,
        )
        listOf("0", "-1", "1e3", "129,5", "12345678901", "1.12345678901", "").forEach { rate ->
            refused(
                convertedLine("DEBIT", usdCash, "100.00", "USD", rate, "12950.00"),
                400,
                "validation_failed",
            )
        }
        listOf("0", "-12950.00", "12950.0000001", "x").forEach { functional ->
            refused(
                convertedLine("DEBIT", usdCash, "100.00", "USD", "129.5", functional),
                400,
                "validation_failed",
            )
        }
        // A line in a currency its account does not hold, whatever it declares.
        refused(
            convertedLine("DEBIT", usdCash, "100.00", "USD", "129.5", "12950.00")
                .replace("USD", "KES"),
            422,
            PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY,
        )
        assertEquals(0, draftCount(tenant.organisationId))
    }

    @Test
    fun `a domain defect in a draft is a named 4xx, never a 500`() {
        val tenant = tenant("api-defects")
        val theirs = tenant("api-defects-theirs")
        val base = ApiPaths.ACCOUNTING_MANUAL_JOURNALS

        fun refused(
            body: String,
            status: Int,
            code: String,
        ) {
            val response = postRaw(tenant, tenant.maker, base, body).andReturn().response
            assertEquals(status, response.status, response.contentAsString)
            assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
        }
        val debit = line("DEBIT", tenant.expenseAccountId, "100.00")
        val credit = line("CREDIT", tenant.cashAccountId, "100.00")

        refused(
            createBody(tenant, "[$debit,${line("CREDIT", tenant.cashAccountId, "90.00")}]"),
            422,
            PostingErrorCodes.UNBALANCED_POSTING,
        )
        refused(createBody(tenant, "[$debit]"), 422, PostingErrorCodes.MANUAL_JOURNAL_LINES_INVALID)
        refused(
            createBody(tenant, "[$debit,${line("CREDIT", uuidV7(), "100.00")}]"),
            422,
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
        )
        refused(
            createBody(
                tenant,
                "[${line("DEBIT", tenant.expenseAccountId, "0")}," +
                    "${line("CREDIT", tenant.cashAccountId, "0")}]",
            ),
            422,
            MoneyPolicy.AMOUNT_NOT_POSITIVE,
        )
        refused(
            createBody(
                tenant,
                "[${line("DEBIT", tenant.expenseAccountId, "1.00", "ZZZ")}," +
                    "${line("CREDIT", tenant.cashAccountId, "1.00", "ZZZ")}]",
            ),
            422,
            MoneyPolicy.CURRENCY_INVALID,
        )
        refused(
            createBody(tenant, "[$debit,$credit]", branchId = theirs.branchId.toString()),
            422,
            PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
        )
        refused(
            createBody(tenant, "[$debit,$credit]", title = " "),
            422,
            PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED,
        )
        refused(
            createBody(tenant, "[$debit,$credit]", reference = " "),
            422,
            PostingErrorCodes.MANUAL_JOURNAL_EXTERNAL_REFERENCE_INVALID,
        )

        assertEquals(1, denied(tenant, "journal.create_manual"), "the blank title is recorded")
        assertEquals(0, draftCount(tenant.organisationId))
    }

    @Test
    fun `an HTTP approval that fails at commit leaves none of its effects, key included`() {
        val tenant = tenant("api-atomic")
        val id = create(tenant, tenant.maker, lines(tenant, "75.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }
        val draft = UUID.fromString(id)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.idempotencyRecordRows(tenant.organisationId),
                    FoundationAtomicityProbes.manualJournalStatus(draft),
                    FoundationAtomicityProbes.manualJournalTransitionLogRows(tenant.organisationId),
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        "journal.approve",
                        "SUCCESS",
                    ),
                ),
            )
        val before = harness.snapshot()
        val key = uuidV7().toString()
        val path = "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/approve"

        val failed =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = "journal_entry",
                    whenSql = "NEW.organisation_id = '${tenant.organisationId}'",
                ).use { postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response }

        assertEquals(500, failed.status, "the planted commit failure, not an earlier refusal")
        assertEquals(before, harness.snapshot(), "every effect, the key too, rolled back")
        assertEquals("PENDING_APPROVAL", statusOf(id))

        val retried = postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response
        assertEquals(200, retried.status, "the key was not left stuck")
        assertNull(retried.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        val after = harness.snapshot()
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one approval: $before -> $after",
        )
    }

    @Test
    fun `an approval that loses every serialization race is a 409 and leaves the key free`() {
        val tenant = tenant("api-retries")
        val id = create(tenant, tenant.maker, lines(tenant, "15.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }
        val key = uuidV7().toString()
        val path = "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/approve"
        doThrow(PessimisticLockingFailureException("simulated 40001"))
            .whenever(store)
            .lockForStateChange(any(), any())
        clearInvocations(store)

        val exhausted =
            try {
                postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response.also {
                    verify(store, times(PostingRetryPolicy.MAX_ATTEMPTS))
                        .lockForStateChange(any(), any())
                }
            } finally {
                reset(store)
            }

        assertEquals(409, exhausted.status)
        assertEquals(
            PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
            json.readTree(exhausted.contentAsString).get("code").asString(),
        )
        assertEquals("PENDING_APPROVAL", statusOf(id))
        assertEquals(0, fx.journalCount(tenant))
        val retried = postRaw(tenant, tenant.checker, path, "{}", key).andReturn().response
        assertEquals(200, retried.status)
        assertEquals(1, fx.journalCount(tenant))
    }

    @Test
    fun `a branch journal is approved only from its own branch, a branchless one from anywhere`() {
        val tenant = tenant("api-branch-approval")
        val id = create(tenant, tenant.maker, lines(tenant, "55.00")).body().id()
        act(tenant, tenant.maker, id, "submit", "{}").andExpect { status { isOk() } }

        listOf<UUID?>(null, uuidV7()).forEach { selected ->
            act(tenant, tenant.checker, id, "approve", "{}", branchId = selected).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value(PostingErrorCodes.MANUAL_JOURNAL_BRANCH_MISMATCH) }
            }
        }
        assertEquals("PENDING_APPROVAL", statusOf(id))
        assertEquals(0, fx.journalCount(tenant))

        val branchless =
            postRaw(
                tenant,
                tenant.maker,
                ApiPaths.ACCOUNTING_MANUAL_JOURNALS,
                """{"title":"T","narrative":"N","lines":${lines(tenant, "5.00")}}""",
                branchId = null,
            ).body().id()
        act(tenant, tenant.maker, branchless, "submit", "{}").andExpect { status { isOk() } }
        act(tenant, tenant.checker, branchless, "approve", "{}", branchId = null)
            .andExpect { status { isOk() } }
        assertEquals("POSTED", statusOf(branchless))
        assertEquals(1, fx.journalCount(tenant))
        assertEquals("PENDING_APPROVAL", statusOf(id))
    }

    @Test
    fun `an amendment naming a branch outside the tenant is a 422 and changes nothing`() {
        val tenant = tenant("api-patch-branch")
        val theirs = tenant("api-patch-branch-theirs")
        val id = create(tenant, tenant.maker, lines(tenant, "5.00")).body().id()

        patch(
            tenant,
            tenant.maker,
            id,
            """{"row_version":0,"branch_id":"${theirs.branchId}"}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION) }
        }
        assertEquals(0, snapshot(id)?.get(1)?.toString()?.toInt())
    }

    private fun assertPostedOnce(
        tenant: ManualJournalFixture.Tenant,
        id: String,
        approved: ApiResult,
    ) {
        val entry = approved.text("journal_entry_id")
        assertEquals("POSTED", approved.node("manual_journal").text("status"))
        assertEquals(entry, approved.node("manual_journal").text("journal_entry_id"))
        assertEquals(2, approved.node("line_count").asInt())
        assertEquals(tenant.businessDate, approved.date("business_date"))
        assertEquals(1, fx.journalCount(tenant))
        val posted =
            dsl
                .select(JOURNAL_ENTRY.ID, JOURNAL_ENTRY.ENTRY_NUMBER)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .fetchSingle()
        assertEquals(entry, posted.get(JOURNAL_ENTRY.ID).toString())
        assertEquals(
            approved.text("entry_number"),
            posted.get(JOURNAL_ENTRY.ENTRY_NUMBER).toString(),
        )
        assertEquals(
            2,
            dsl.fetchCount(JOURNAL_LINE, JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId)),
        )
        assertEquals(
            listOf("SUBMIT", "APPROVE"),
            fx.transitionNames(tenant, UUID.fromString(id)),
        )
        listOf("request_fingerprint", "posting_request_id", "fingerprint").forEach {
            assertTrue(approved.root.get(it) == null, "$it must not be exposed")
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    /** A draft with a USD debit that has no conversion yet and a KES credit; its USD account. */
    private fun bareForeignDraft(tenant: ManualJournalFixture.Tenant): Pair<ApiResult, UUID> {
        val usdCash = fx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val lines =
            "[${line("DEBIT", usdCash, "100.00", "USD")}," +
                "${line("CREDIT", tenant.cashAccountId, "12950.00")}]"
        return create(tenant, tenant.maker, lines).body() to usdCash
    }

    private fun functionalAmount(line: JsonNode) = BigDecimal(line.text("functional_amount"))

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun convertedLine(
        side: String,
        account: UUID,
        amount: String,
        currency: String,
        rate: String?,
        functionalAmount: String?,
    ): String {
        val declared =
            listOfNotNull(
                rate?.let { ""","functional_per_unit_rate":"$it"""" },
                functionalAmount?.let { ""","functional_amount":"$it"""" },
            ).joinToString("")
        return """{"side":"$side","account_id":"$account","amount":"$amount",""" +
            """"currency_code":"$currency","narrative":"n"$declared}"""
    }

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    private fun line(
        side: String,
        account: UUID,
        amount: String,
        currency: String = "KES",
    ) = """{"side":"$side","account_id":"$account","amount":"$amount",""" +
        """"currency_code":"$currency","narrative":"n"}"""

    /** A balanced two-line array: expense debit, cash credit. */
    private fun lines(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
    ) = "[${line("DEBIT", tenant.expenseAccountId, amount)}," +
        "${line("CREDIT", tenant.cashAccountId, amount)}]"

    private fun createBody(
        tenant: ManualJournalFixture.Tenant,
        lines: String,
        title: String = "Adjustment",
        reference: String? = null,
        branchId: String = tenant.branchId.toString(),
    ): String {
        val ref = reference?.let { ""","external_reference":"$it"""" }.orEmpty()
        return """{"title":"$title","narrative":"Correct a mis-posting",""" +
            """"branch_id":"$branchId"$ref,"lines":$lines}"""
    }

    private fun create(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        lines: String,
        title: String = "Adjustment",
        reference: String? = null,
    ): ResultActionsDsl =
        postRaw(
            tenant,
            actor,
            ApiPaths.ACCOUNTING_MANUAL_JOURNALS,
            createBody(tenant, lines, title, reference),
        )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun act(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        id: String,
        act: String,
        body: String,
        branchId: UUID? = tenant.branchId,
    ): ResultActionsDsl =
        postRaw(
            tenant,
            actor,
            "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/$act",
            body,
            branchId = branchId,
        )

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun postRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
        body: String,
        key: String = uuidV7().toString(),
        branchId: UUID? = tenant.branchId,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, actor, branchId)))
        }

    private fun patch(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        id: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.patch("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(tenant, actor)))
        }

    private fun getRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token(tenant, actor))) }

    private fun get(
        tenant: ManualJournalFixture.Tenant,
        path: String,
    ): ApiResult = getRaw(tenant, tenant.maker, path).andExpect { status { isOk() } }.body()

    private fun ResultActionsDsl.body(): ApiResult {
        val response = andReturn().response
        assertTrue(response.status in 200..299, "${response.status} ${response.contentAsString}")
        return ApiResult(json.readTree(response.contentAsString))
    }

    private fun token(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        branchId: UUID? = tenant.branchId,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            // Approval posts under the journal's branch, which the engine accepts only from a
            // session selected on that branch (a tenant-wide session is `context_mismatch`).
            branchId = branchId,
            email = "$actor@manual-journal-api.test",
            fullName = "Manual journal API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun statusOf(id: String): String? =
        dsl
            .select(MANUAL_JOURNAL.STATUS)
            .from(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ID.eq(UUID.fromString(id)))
            .fetchOne(MANUAL_JOURNAL.STATUS)

    /** The status, row version, title and journal entry, which any write to the row would move. */
    private fun snapshot(id: Any) =
        dsl
            .select(
                MANUAL_JOURNAL.STATUS,
                MANUAL_JOURNAL.ROW_VERSION,
                MANUAL_JOURNAL.TITLE,
                MANUAL_JOURNAL.JOURNAL_ENTRY_ID,
            ).from(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ID.eq(UUID.fromString(id.toString())))
            .fetchOne()
            ?.intoList()

    /** The tenant's refused attempts at [action], by refusal code when one is named. */
    private fun denied(
        tenant: ManualJournalFixture.Tenant,
        action: String,
        code: String? = null,
    ): Int =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .count { code == null || it?.data()?.contains(code) == true }

    private fun draftCount(organisationId: UUID) =
        dsl.fetchCount(MANUAL_JOURNAL, MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))

    private fun seedUser(): UUID = fx.newUser("api-seed")

    private class ApiResult(
        val root: JsonNode,
    ) {
        fun node(field: String): JsonNode = root.get(field)

        fun text(field: String): String = root.get(field).asString()

        fun optText(field: String): String? = root.get(field)?.takeUnless { it.isNull }?.asString()

        fun id(): String = text("id")

        fun date(field: String): java.time.LocalDate =
            java.time.LocalDate.parse(
                text(field),
                java.time.format.DateTimeFormatter
                    .ofPattern("dd-MM-yyyy"),
            )
    }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private companion object {
        const val RATE_FIELD = "functional_per_unit_rate"
        val AUTHORITIES =
            setOf(
                "journal.view",
                "journal.create_manual",
                "journal.submit",
                "journal.approve",
                "accounting_draft.cancel",
            )
    }
}

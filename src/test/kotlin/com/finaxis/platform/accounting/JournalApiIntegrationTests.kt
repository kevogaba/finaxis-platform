package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.adapter.outbound.persistence.PostgresJournalReversalLock
import com.finaxis.platform.accounting.application.ledger.PostingRetryPolicy
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The posted-journal REST surface over HTTP (#52, ADR 0051): search, detail, by-number, lineage
 * and reversal, through the real security chain, the idempotency filter and `SERIALIZABLE`
 * boundary, the services and PostgreSQL.
 *
 * Journals are posted by the manual-journal path (a maker's draft, a checker's approval), and every
 * tenant gets fresh users ([ManualJournalFixture.newUser]), never the seeded bootstrap
 * administrator.
 * The reads carry no coarse authority gate (ADR 0030 point 5), so what a caller may see is the
 * database's grants, which the branch tests set per user.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class JournalApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val manual: ManualJournalService,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    /** Spied so one test can make a reversal lose every serialization race. */
    @MockitoSpyBean
    private lateinit var reversalLock: PostgresJournalReversalLock

    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a posted journal reads as plain strings through search, detail, number and lineage`() {
        val tenant = tenant("jrn-read")
        val id = post(tenant, "100.00")
        val reader = tenant.checker

        val detail = get(tenant, reader, "$BASE/$id")
        assertEquals(id.toString(), detail.text("id"))
        assertEquals("MANUAL", detail.text("entry_type"))
        assertEquals("100.000000", detail.text("total_functional_amount"))
        assertEquals(tenant.businessDate, detail.date("posting_date"))
        assertEquals(2, detail.node("lines").size())
        detail.node("lines").values().forEach { line ->
            listOf("amount", "functional_amount", "functional_per_unit_rate").forEach {
                assertTrue(line.get(it).isString, "$it is a JSON string, never a number")
            }
            assertEquals("100.000000", line.text("amount"))
            assertEquals("KES", line.text("currency_code"))
            assertEquals("KES", line.text("functional_currency_code"))
            val rate = BigDecimal(line.text("functional_per_unit_rate"))
            assertEquals(0, BigDecimal.ONE.compareTo(rate))
        }
        val sides = detail.node("lines").values().map { it.text("side") }
        assertEquals(listOf("DEBIT", "CREDIT"), sides)
        assertNull(detail.optText("reversed_by_journal_entry_id"))
        assertNoInternals(detail)

        val number = detail.text("entry_number")
        assertEquals(id.toString(), get(tenant, reader, "$BASE/by-number/$number").text("id"))

        val page = get(tenant, reader, search(tenant))
        assertEquals(listOf(id.toString()), page.node("items").values().map { it.text("id") })
        assertEquals(number, page.node("items").get(0).text("entry_number"))
        assertNull(page.optText("next_cursor"))
        assertEquals("100.000000", page.node("items").get(0).text("total_functional_amount"))
        assertNoInternals(page)

        val lineage = get(tenant, reader, "$BASE/$id/lineage")
        assertEquals("accounting", lineage.node("posting_request").text("source_module"))
        assertEquals(id.toString(), lineage.node("journal").text("id"))
        assertEquals(2, lineage.node("journal").get("lines").size())
        assertNoInternals(lineage)
    }

    @Test
    fun `every read of a journal names the account of each line as it is called now`() {
        val tenant = tenant("jrn-names")
        val id = post(tenant, "40.00")
        renameAccount(tenant.cashAccountId, "Cash at bank")
        val reader = fx.newUser("jrn-names-reader")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            reader,
            "journal.view",
        )

        val detail = get(tenant, reader, "$BASE/$id")
        val number = detail.text("entry_number")
        val reads =
            listOf(
                detail.node("lines"),
                get(tenant, reader, "$BASE/by-number/$number").node("lines"),
                get(tenant, reader, "$BASE/$id/lineage").node("journal").get("lines"),
            )
        reads.forEach { lines ->
            assertEquals(listOf("5010", "1010"), lines.values().map { it.text("account_code") })
            assertEquals("Cash at bank", lines.get(1).text("account_name"))
        }

        val reverser = fx.newAdministrator(tenant, "jrn-names-admin")
        val reversal =
            reverse(tenant, reverser, id, """{"reason":"Mis-keyed"}""")
                .andReturn()
                .response
                .let { json.readTree(it.contentAsString).get("reversal") }
        assertEquals("Cash at bank", reversal.get("lines").get(1).text("account_name"))
    }

    @Test
    fun `a journal from a manual journal names its poster, preparer and submitter`() {
        val tenant = tenant("jrn-people")
        listOf(tenant.maker to "Maker", tenant.checker to "Checker").forEach { (user, name) ->
            dsl
                .update(USER_ACCOUNT)
                .set(USER_ACCOUNT.DISPLAY_NAME, name)
                .where(USER_ACCOUNT.ID.eq(user))
                .execute()
        }
        val id = post(tenant, "40.00")

        fun people(journal: JsonNode) =
            listOf("posted_by", "prepared_by", "submitted_by").map { field ->
                journal.get(field).takeUnless { it.isNull }?.text("display_name")
            }

        val listed = get(tenant, tenant.checker, search(tenant)).node("items").get(0)
        val detail = get(tenant, tenant.checker, "$BASE/$id").root
        val lineage = get(tenant, tenant.checker, "$BASE/$id/lineage").node("journal")
        listOf(listed, detail, lineage).forEach {
            assertEquals(listOf("Checker", "Maker", "Maker"), people(it))
        }
        assertEquals(tenant.maker.toString(), detail.get("prepared_by").text("id"))
        assertEquals(
            listOf(id.toString()),
            detail.get("posting_journals").values().map { it.text("journal_entry_id") },
            "the only journal of its posting",
        )
        assertTrue(detail.get("reversed_only_by").isNull, "no module owns a manual journal")

        val reverser = fx.newAdministrator(tenant, "jrn-people-admin")
        val reversal =
            json
                .readTree(
                    reverse(tenant, reverser, id, """{"reason":"Mis-keyed"}""")
                        .andReturn()
                        .response
                        .contentAsString,
                ).get("reversal")
        assertEquals(
            listOf("Manual Journal Checker", null, null),
            people(reversal),
            "a reversal has a poster and no preparer",
        )
    }

    @Test
    fun `a two-currency journal shows each line's own currency and declared rate`() {
        val tenant = tenant("jrn-fx")
        val usdCash = fx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val draft =
            fx.createLines(
                tenant,
                tenant.maker,
                listOf(
                    ManualJournalLine(
                        1,
                        usdCash,
                        PostingSide.DEBIT,
                        BigDecimal("100.00"),
                        "USD",
                        null,
                        functionalPerUnitRate = BigDecimal("129.5"),
                        functionalAmount = BigDecimal("12950.00"),
                    ),
                    ManualJournalLine(
                        2,
                        tenant.cashAccountId,
                        PostingSide.CREDIT,
                        BigDecimal("12950.00"),
                        "KES",
                        null,
                    ),
                ),
            )
        fx.submit(tenant, tenant.maker, draft.id)
        val approved =
            postRaw(
                tenant,
                tenant.checker,
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${draft.id}/approve",
                """{"reason":"Reviewed"}""",
                authorities = setOf("journal.approve", "journal.view"),
            ).andReturn().response
        assertEquals(200, approved.status, approved.contentAsString)
        val id = json.readTree(approved.contentAsString).text("journal_entry_id")

        val detail = get(tenant, tenant.checker, "$BASE/$id")
        assertEquals("KES", detail.text("functional_currency_code"))
        val usd = detail.node("lines").get(0)
        assertEquals("USD", usd.text("currency_code"))
        assertEquals("100.000000", usd.text("amount"))
        assertEquals("129.5000000000", usd.text("functional_per_unit_rate"))
        assertEquals("12950.000000", usd.text("functional_amount"))
        assertEquals("KES", usd.text("functional_currency_code"))
        val kes = detail.node("lines").get(1)
        assertEquals("KES", kes.text("currency_code"))
        assertEquals(0, BigDecimal.ONE.compareTo(BigDecimal(kes.text("functional_per_unit_rate"))))
        assertEquals("12950.000000", kes.text("functional_amount"))
        assertEquals("12950.000000", detail.text("total_functional_amount"))
    }

    @Test
    fun `the published schemas type every money and rate field as a string`() {
        val body =
            mockMvc
                .get("/v3/api-docs")
                .andReturn()
                .response.contentAsString
        val schemas = json.readTree(body).get("components").get("schemas")
        val money =
            mapOf(
                "JournalLineResponse" to
                    listOf("amount", "functional_amount", "functional_per_unit_rate"),
                "PostingLegResponse" to listOf("functional_per_unit_rate", "functional_amount"),
                "ManualJournalLineResponse" to
                    listOf("functional_per_unit_rate", "functional_amount"),
                "FinancialFactRequest" to listOf("functional_per_unit_rate"),
                "ManualJournalLineRequest" to
                    listOf("functional_per_unit_rate", "functional_amount"),
                "JournalSummaryResponse" to listOf("total_functional_amount"),
                "JournalResponse" to listOf("total_functional_amount"),
            )
        money.forEach { (schema, fields) ->
            fields.forEach { field ->
                val type =
                    schemas
                        .get(schema)
                        .get("properties")
                        .get(field)
                        .get("type")
                // A nullable field is published as ["string", "null"].
                val types =
                    if (type.isArray) {
                        type.values().map { it.asString() }
                    } else {
                        listOf(type.asString())
                    }
                assertEquals("string", types.single { it != "null" }, "$schema.$field is a string")
            }
        }
        assertFalse(body.contains("request_fingerprint"), "the fingerprint is not published")
    }

    @Test
    fun `the search is a newest-first keyset walk across dates, within its window and tenant`() {
        val tenant = withBusinessDateOnTheThird(tenant("jrn-search"))
        val other = tenant("jrn-search-other")
        post(other, "5.00")
        val d0 = tenant.businessDate
        val d1 = d0.minusDays(1)
        val d2 = d0.minusDays(2)
        // Posted out of date order, so the page order is the keyset's and not the insertion's.
        val ids =
            listOf(d1, d0, d2, d0, d1).mapIndexed { i, date -> post(tenant, "${i + 1}.00", date) }
        val expected =
            dsl
                .select(JOURNAL_ENTRY.ID, JOURNAL_ENTRY.POSTING_DATE)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(JOURNAL_ENTRY.POSTING_DATE.desc(), JOURNAL_ENTRY.ID.desc())
                .fetch()
        assertEquals(ids.toSet(), expected.map { it.value1() }.toSet())
        assertEquals(listOf(d0, d0, d1, d1, d2), expected.map { it.value2() })
        val expectedIds = expected.map { it.value1().toString() }

        // Size 2 puts both page boundaries between dates; size 3 puts one inside a date.
        listOf(2, 3).forEach { size ->
            val seen = mutableListOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = get(tenant, tenant.checker, search(tenant, "size=$size", cursor))
                assertEquals(size, page.node("page_size").asInt())
                seen += page.node("items").values().map { it.text("id") }
                cursor = page.optText("next_cursor")
                pages++
            } while (cursor != null && pages < 10)
            assertEquals(expectedIds, seen, "size $size: newest date first, id descending within")
            assertEquals(if (size == 2) 3 else 2, pages, "a short last page ends the walk")
        }

        val exact = get(tenant, tenant.checker, search(tenant, "size=5"))
        assertNull(exact.optText("next_cursor"), "a full page with nothing after it has no cursor")

        val first = get(tenant, tenant.checker, search(tenant, "size=1"))
        val cursor = first.text("next_cursor")
        assertEquals("$d0.${expectedIds[0]}", cursor, "the cursor is the last row's date and id")

        // A cursor outside [from, to] is a position, never a filter that widens the window. One
        // dated after `to` leaves every row of the window after it, so the answer is the window's
        // first page; one dated before `from` leaves none, so the answer is empty.
        fun window(
            from: LocalDate,
            to: LocalDate,
            cursor: String,
        ) = get(
            tenant,
            tenant.checker,
            "$BASE?from=${format(from)}&to=${format(to)}&cursor=$cursor",
        ).node("items").values().map { it.text("id") }
        assertEquals(expectedIds.drop(2), window(d2, d1, cursor), "after `to`: the first page")
        assertEquals(
            emptyList(),
            window(d0, d0, "$d1.${expectedIds[0]}"),
            "before `from`: nothing follows it inside the window",
        )
        assertEquals(
            emptyList(),
            window(d2, d2, "$d2.${UUID(0, 0)}"),
            "a cursor at the window's own start, with the lowest id, has nothing after it",
        )

        val byPeriod = search(tenant, "fiscal_period_id=${tenant.periodId}")
        assertEquals(5, get(tenant, tenant.checker, byPeriod).node("items").size())
        val foreignPeriod = search(tenant, "fiscal_period_id=${other.periodId}")
        assertEquals(0, get(tenant, tenant.checker, foreignPeriod).node("items").size())
        val byBranch = search(tenant, "branch_id=${tenant.branchId}")
        assertEquals(5, get(tenant, tenant.checker, byBranch).node("items").size())
        val emptyWindow = "$BASE?from=01-01-2001&to=31-01-2001"
        assertEquals(0, get(tenant, tenant.checker, emptyWindow).node("items").size())
    }

    @Test
    fun `the search keeps the journals of one entry type`() {
        val tenant = tenant("jrn-entry-type")
        val ids = listOf("1.00", "2.00").map { post(tenant, it).toString() }

        fun found(entryType: String) =
            get(tenant, tenant.checker, search(tenant, "entry_type=$entryType"))
                .node("items")
                .values()
                .map { it.text("id") }
        assertEquals(ids.toSet(), found("MANUAL").toSet())
        assertEquals(emptyList(), found("CLOSING"))
    }

    @Test
    fun `a malformed or unbounded search is a named 4xx and never a 500`() {
        val tenant = tenant("jrn-bounds")
        val ok = "from=01-01-2027&to=31-01-2027"

        fun refused(
            query: String,
            status: Int,
            code: String,
        ) {
            val response =
                getRaw(tenant, tenant.checker, "$BASE?$query").andReturn().response
            assertEquals(status, response.status, "$query: ${response.contentAsString}")
            assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
        }
        refused("from=31-02-2026&to=01-03-2026", 400, "invalid_parameter")
        refused("from=2027-01-01&to=2027-01-31", 400, "invalid_parameter")
        refused("from=1-1-2027&to=31-01-2027", 400, "invalid_parameter")
        refused("from=01-01-2027", 400, "missing_parameter")
        refused("to=01-01-2027", 400, "missing_parameter")
        refused("$ok&branch_id=not-a-uuid", 400, "invalid_parameter")
        refused("$ok&fiscal_period_id=nope", 400, "invalid_parameter")
        refused("$ok&size=0", 400, "invalid_parameter")
        refused("$ok&size=101", 400, "invalid_parameter")
        refused("$ok&size=abc", 400, "invalid_parameter")
        refused("$ok&cursor=garbage", 400, "invalid_parameter")
        refused("$ok&cursor=2027-01-01.1-1-1-1-1", 400, "invalid_parameter")
        refused("$ok&cursor=2027-13-45.${uuidV7()}", 400, "invalid_parameter")
        refused("from=01-01-2027&to=02-01-2028", 422, PostingErrorCodes.REPORT_RANGE_TOO_WIDE)
        refused("from=31-01-2027&to=01-01-2027", 422, PostingErrorCodes.REPORT_RANGE_INVALID)
        refused("$ok&branch_id=${uuidV7()}", 422, PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION)
        val widest = getRaw(tenant, tenant.checker, "$BASE?from=01-01-2027&to=02-01-2028")
        assertEquals(422, widest.andReturn().response.status, "367 days both ends included")
        getRaw(tenant, tenant.checker, "$BASE?from=01-01-2027&to=01-01-2028")
            .andExpect { status { isOk() } }
        getRaw(tenant, tenant.checker, "$BASE/not-a-uuid")
            .andExpect { status { isBadRequest() } }
        getRaw(tenant, tenant.checker, "$BASE/by-number/abc")
            .andExpect { status { isBadRequest() } }
        getRaw(tenant, tenant.checker, "$BASE/by-number/99999999999999999999")
            .andExpect { status { isBadRequest() } }
    }

    @Test
    fun `a tenant-wide reader gets 404 for an unknown or foreign journal`() {
        val tenant = tenant("jrn-404")
        val theirs = tenant("jrn-404-theirs")
        val foreign = post(theirs, "9.00")
        val foreignNumber = fx.journalCount(theirs)

        listOf(
            "$BASE/${uuidV7()}",
            "$BASE/$foreign",
            "$BASE/${uuidV7()}/lineage",
            "$BASE/$foreign/lineage",
            "$BASE/by-number/$foreignNumber",
            "$BASE/by-number/424242",
        ).forEach { path ->
            getRaw(tenant, tenant.checker, path).andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value(PostingErrorCodes.JOURNAL_NOT_FOUND) }
            }
        }
        val stranger = fx.newUser("jrn-404-stranger")
        getRaw(tenant, stranger, "$BASE/${uuidV7()}").andExpect { status { isForbidden() } }
    }

    @Test
    fun `reads are branch-aware, one identical 403 for what a branch-scoped reader may not see`() {
        val tenant = tenant("jrn-branch")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        val atSecond = tenant.copy(branchId = second)
        val mine = post(tenant, "10.00")
        val theirs = post(atSecond, "20.00")
        val scoped = fx.newUser("jrn-branch-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "journal.view",
        )
        val myNumber = get(tenant, tenant.checker, "$BASE/$mine").text("entry_number")
        val theirNumber = get(tenant, tenant.checker, "$BASE/$theirs").text("entry_number")

        // Own branch: every read works.
        assertEquals(mine.toString(), get(tenant, scoped, "$BASE/$mine").text("id"))
        assertEquals(mine.toString(), get(tenant, scoped, "$BASE/by-number/$myNumber").text("id"))
        assertEquals(
            mine.toString(),
            get(tenant, scoped, "$BASE/$mine/lineage").node("journal").text("id"),
        )
        val own = get(tenant, scoped, search(tenant, "branch_id=${tenant.branchId}"))
        assertEquals(listOf(mine.toString()), own.node("items").values().map { it.text("id") })

        // Another branch's journal, an unknown id and a number that does not exist: one answer.
        val refusals =
            listOf(
                "$BASE/$theirs",
                "$BASE/${uuidV7()}",
                "$BASE/by-number/$theirNumber",
                "$BASE/by-number/424242",
                "$BASE/$theirs/lineage",
                "$BASE/${uuidV7()}/lineage",
                search(tenant, "branch_id=$second"),
                search(tenant, "branch_id=${uuidV7()}"),
                search(tenant),
            ).map { path ->
                val response = getRaw(tenant, scoped, path).andReturn().response
                assertEquals(403, response.status, "$path: ${response.contentAsString}")
                json.readTree(response.contentAsString).let { it.text("code") to it.text("detail") }
            }.toSet()
        assertEquals(
            setOf("forbidden" to "Missing permission: journal.view."),
            refusals,
            "an unknown id, a foreign branch and the unfiltered search are indistinguishable",
        )

        // The tenant-wide reader sees both, and learns the truth about an unknown branch.
        val all = get(tenant, tenant.checker, search(tenant))
        assertEquals(
            setOf(mine.toString(), theirs.toString()),
            all
                .node("items")
                .values()
                .map { it.text("id") }
                .toSet(),
        )
        getRaw(tenant, tenant.checker, search(tenant, "branch_id=${uuidV7()}")).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION) }
        }
    }

    @Test
    fun `reads follow the grants, not the branch the session happens to be selected on`() {
        val tenant = tenant("jrn-session")
        val second = schema.insertBranch(tenant.organisationId, "SECOND")
        val mine = post(tenant, "10.00")
        val theirs = post(tenant.copy(branchId = second), "20.00")
        val scoped = fx.newUser("jrn-session-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "journal.view",
        )

        // ADR 0030 point 5: a branch-resource read asks which branches the caller holds the view
        // on, so a session selected on the other branch (or on none) still reads the granted one
        // and still cannot read the other. The docs say the same.
        listOf(second, tenant.branchId, null).forEach { selected ->
            getRaw(tenant, scoped, "$BASE/$mine", selected).andExpect {
                status { isOk() }
                jsonPath("$.id") { value(mine.toString()) }
            }
            getRaw(tenant, scoped, "$BASE/$theirs", selected).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: journal.view.") }
            }
            getRaw(tenant, scoped, search(tenant, "branch_id=${tenant.branchId}"), selected)
                .andExpect { status { isOk() } }
        }
    }

    @Test
    fun `a branch-scoped reader loses a branch that is no longer active`() {
        val tenant = tenant("jrn-suspended")
        val id = post(tenant, "10.00")
        val scoped = fx.newUser("jrn-suspended-scoped")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            tenant.branchId,
            scoped,
            "journal.view",
        )
        val number = get(tenant, scoped, "$BASE/$id").text("entry_number")

        dsl
            .update(BRANCH)
            .set(BRANCH.STATUS, "SUSPENDED")
            .where(BRANCH.ID.eq(tenant.branchId))
            .execute()

        listOf(
            "$BASE/$id",
            "$BASE/by-number/$number",
            "$BASE/$id/lineage",
            search(tenant, "branch_id=${tenant.branchId}"),
        ).forEach { path ->
            getRaw(tenant, scoped, path).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: journal.view.") }
            }
        }
        assertEquals(id.toString(), get(tenant, tenant.checker, "$BASE/$id").text("id"))
    }

    @Test
    fun `a reversal is posted once, replays on its key, and shows on the journal it reversed`() {
        val tenant = tenant("jrn-reverse")
        val original = post(tenant, "75.00")
        val reverser = fx.newAdministrator(tenant, "jrn-reverse-admin")
        val key = uuidV7().toString()
        val path = "$BASE/$original/reversal"

        val created =
            reverse(tenant, reverser, original, """{"reason":"Mis-keyed"}""", key)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response
        val body = json.readTree(created.contentAsString)
        val reversal = body.get("reversal")
        assertEquals(original.toString(), body.text("reversed_journal_entry_id"))
        assertFalse(body.get("replayed").asBoolean())
        assertEquals("REVERSAL", reversal.text("entry_type"))
        assertEquals(original.toString(), reversal.text("reverses_journal_entry_id"))
        assertEquals("Mis-keyed", reversal.text("narrative"))
        assertEquals("$BASE/${reversal.text("id")}", created.getHeader("Location"))
        assertEquals("75.000000", reversal.get("lines").get(0).text("amount"))
        assertEquals(
            listOf("CREDIT", "DEBIT"),
            reversal.get("lines").values().map { it.text("side") },
            "the original's DEBIT then CREDIT, mirrored",
        )
        assertEquals(2, fx.journalCount(tenant))

        val replay = postRaw(tenant, reverser, path, """{"reason":"Mis-keyed"}""", key)
        assertEquals(201, replay.andReturn().response.status)
        assertEquals("true", replay.andReturn().response.getHeader(REPLAYED))
        assertEquals(created.contentAsString, replay.andReturn().response.contentAsString)
        assertEquals(2, fx.journalCount(tenant), "a replayed key writes nothing")

        val again = reverse(tenant, reverser, original, """{"reason":"Mis-keyed"}""")
        assertEquals(200, again.andReturn().response.status, "the same reversal, a fresh key")
        val answered = json.readTree(again.andReturn().response.contentAsString)
        assertTrue(answered.get("replayed").asBoolean())
        assertEquals(reversal.text("id"), answered.get("reversal").text("id"))
        assertEquals(2, fx.journalCount(tenant), "the engine answered with the original receipt")

        assertEquals(
            reversal.text("id"),
            get(tenant, tenant.checker, "$BASE/$original").text("reversed_by_journal_entry_id"),
        )
        val lineage = get(tenant, tenant.checker, "$BASE/$original/lineage")
        assertEquals(reversal.text("id"), lineage.text("reversed_by_journal_entry_id"))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq("journal.reverse"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
            ),
        )
    }

    @Test
    @Suppress("LongMethod") // One sequence of refusals over one journal, each a named code.
    fun `every refusal of a reversal is a named 4xx and writes nothing`() {
        val tenant = tenant("jrn-refuse")
        val original = post(tenant, "30.00")
        val reverser = fx.newAdministrator(tenant, "jrn-refuse-admin")
        val before = fx.journalCount(tenant)

        fun refused(
            actor: UUID,
            id: UUID,
            body: String?,
            status: Int,
            code: String,
            branchId: UUID? = tenant.branchId,
        ) {
            val response =
                postRaw(
                    tenant,
                    actor,
                    "$BASE/$id/reversal",
                    body,
                    branchId = branchId,
                ).andReturn().response
            assertEquals(status, response.status, response.contentAsString)
            assertEquals(code, json.readTree(response.contentAsString).get("code").asString())
        }
        refused(reverser, original, null, 422, PostingErrorCodes.REVERSAL_REASON_REQUIRED)
        refused(reverser, original, "{}", 422, PostingErrorCodes.REVERSAL_REASON_REQUIRED)
        val blank = PostingErrorCodes.REVERSAL_REASON_REQUIRED
        refused(reverser, original, """{"reason":" "}""", 422, blank)
        refused(
            reverser,
            original,
            """{"reason":"${"x".repeat(501)}"}""",
            422,
            PostingErrorCodes.REVERSAL_REASON_TOO_LONG,
        )
        refused(
            tenant.checker,
            original,
            """{"reason":"Mine"}""",
            403,
            PostingErrorCodes.JOURNAL_SELF_REVERSAL,
        )
        refused(
            reverser,
            original,
            """{"reason":"Wrong branch"}""",
            403,
            PostingErrorCodes.REVERSAL_BRANCH_MISMATCH,
            branchId = null,
        )
        refused(
            reverser,
            original,
            """{"reason":"Early","posting_date":"${format(tenant.businessDate.minusDays(1))}"}""",
            422,
            PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL,
        )
        val missing = PostingErrorCodes.JOURNAL_NOT_FOUND
        refused(reverser, uuidV7(), """{"reason":"Nobody"}""", 404, missing)
        val iso = """{"reason":"x","posting_date":"2027-01-15"}"""
        refused(reverser, original, iso, 400, "invalid_json")
        val bad = """{"reason":"x","posting_date":"31-02-2027"}"""
        refused(reverser, original, bad, 400, "invalid_json")

        assertEquals(before, fx.journalCount(tenant), "no refusal wrote a journal")
        assertEquals(
            5,
            deniedCount(tenant, "journal.reverse"),
            "three blank reasons, one over-long and one self-reversal are recorded DENIED",
        )

        val reversal =
            reverse(tenant, reverser, original, """{"reason":"Fine"}""")
                .andReturn()
                .response
                .let { json.readTree(it.contentAsString).get("reversal").text("id") }
        refused(
            reverser,
            UUID.fromString(reversal),
            """{"reason":"Again"}""",
            422,
            PostingErrorCodes.REVERSAL_NOT_REVERSIBLE,
        )
        val unauthorised = fx.newUser("jrn-refuse-plain")
        tenants.grantTenantPermissionsExactly(tenant.organisationId, unauthorised, "journal.view")
        postRaw(
            tenant,
            unauthorised,
            "$BASE/$original/reversal",
            """{"reason":"No"}""",
            authorities = setOf("journal.view"),
        ).andExpect { status { isForbidden() } }
    }

    @Test
    fun `a reversal body naming an identity or a tolerance is refused, not obeyed`() {
        val tenant = tenant("jrn-identity")
        val original = post(tenant, "12.00")
        val reverser = fx.newAdministrator(tenant, "jrn-identity-admin")

        listOf("actor_id", "organisation_id", "requested_by", "tolerance").forEach { field ->
            val response =
                reverse(
                    tenant,
                    reverser,
                    original,
                    """{"reason":"Mis-keyed","$field":"${tenant.checker}"}""",
                ).andReturn().response

            assertEquals(400, response.status, "$field: ${response.contentAsString}")
            assertEquals(
                "invalid_json",
                json.readTree(response.contentAsString).get("code").asString(),
            )
        }
        assertEquals(1, fx.journalCount(tenant), "nothing was reversed")
    }

    @Test
    fun `an HTTP reversal that fails at commit leaves none of its effects, key included`() {
        val tenant = tenant("jrn-atomic")
        val original = post(tenant, "55.00")
        val reverser = fx.newAdministrator(tenant, "jrn-atomic-admin")
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.idempotencyRecordRows(tenant.organisationId),
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        "journal.reverse",
                        "SUCCESS",
                    ),
                ),
            )
        val before = harness.snapshot()
        val key = uuidV7().toString()

        val failed =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = "journal_entry",
                    whenSql = "NEW.organisation_id = '${tenant.organisationId}'",
                ).use { attempt(tenant, reverser, original, """{"reason":"Atomic"}""", key) }

        assertEquals(500, failed.status, "the planted commit failure, not an earlier refusal")
        assertEquals(before, harness.snapshot(), "every effect, the key too, rolled back")

        val retried = attempt(tenant, reverser, original, """{"reason":"Atomic"}""", key)
        assertEquals(201, retried.status, "the key was not left stuck")
        assertNull(retried.getHeader(REPLAYED))
        val after = harness.snapshot()
        assertTrue(
            before.all { (probe, value) -> after.getValue(probe) > value },
            "every probe advanced on the one reversal: $before -> $after",
        )
    }

    @Test
    fun `a reversal that loses every serialization race is a 409 and leaves the key free`() {
        val tenant = tenant("jrn-retries")
        val original = post(tenant, "15.00")
        val reverser = fx.newAdministrator(tenant, "jrn-retries-admin")
        val key = uuidV7().toString()
        doThrow(PessimisticLockingFailureException("simulated 40001"))
            .whenever(reversalLock)
            .lockForReversal(any(), any())
        clearInvocations(reversalLock)

        val exhausted =
            try {
                reverse(tenant, reverser, original, """{"reason":"Race"}""", key)
                    .andReturn()
                    .response
                    .also {
                        verify(reversalLock, times(PostingRetryPolicy.MAX_ATTEMPTS))
                            .lockForReversal(any(), any())
                    }
            } finally {
                reset(reversalLock)
            }

        assertEquals(409, exhausted.status)
        assertEquals(
            PostingErrorCodes.POSTING_RETRIES_EXHAUSTED,
            json.readTree(exhausted.contentAsString).get("code").asString(),
        )
        assertEquals(1, fx.journalCount(tenant))
        val retried = attempt(tenant, reverser, original, """{"reason":"Race"}""", key)
        assertEquals(201, retried.status)
        assertEquals(2, fx.journalCount(tenant))
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun renameAccount(
        accountId: UUID,
        name: String,
    ) = dsl
        .update(GL_ACCOUNT)
        .set(GL_ACCOUNT.ACCOUNT_NAME, name)
        .where(GL_ACCOUNT.ID.eq(accountId))
        .execute()

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    /**
     * Moves a fresh tenant's business date to the 3rd of its month, so two earlier days of the
     * open period (the business date's calendar month) can be backdated onto on any day the
     * suite runs, the 1st and 2nd included, rather than skipping the test then.
     */
    private fun withBusinessDateOnTheThird(
        tenant: ManualJournalFixture.Tenant,
    ): ManualJournalFixture.Tenant {
        val third = tenant.businessDate.withDayOfMonth(3)
        val updated =
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, third)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                .execute()
        assertEquals(1, updated, "the tenant has one business-date row")
        return tenant.copy(businessDate = third)
    }

    /** Drafts, submits and approves one balanced manual journal and returns the journal's id. */
    private fun post(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
        postingDate: LocalDate? = null,
    ): UUID {
        val draft =
            if (postingDate == null) {
                fx.create(tenant, tenant.maker, amount)
            } else {
                fx.inContext(tenant, tenant.maker) {
                    manual.create(
                        CreateManualJournalCommand(
                            fx.context(tenant, tenant.maker),
                            fx.content(tenant, amount).copy(postingDate = postingDate),
                        ),
                    )
                }
            }
        fx.submit(tenant, tenant.maker, draft.id)
        val response =
            postRaw(
                tenant,
                tenant.checker,
                "${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/${draft.id}/approve",
                """{"reason":"Reviewed"}""",
                authorities = setOf("journal.approve", "journal.view"),
            ).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return UUID.fromString(json.readTree(response.contentAsString).text("journal_entry_id"))
    }

    private fun search(
        tenant: ManualJournalFixture.Tenant,
        extra: String? = null,
        cursor: String? = null,
    ): String {
        val from = format(tenant.businessDate.minusDays(30))
        val to = format(tenant.businessDate.plusDays(30))
        val more = listOfNotNull(extra, cursor?.let { "cursor=$it" }).joinToString("&")
        return "$BASE?from=$from&to=$to" + if (more.isEmpty()) "" else "&$more"
    }

    private fun format(date: LocalDate): String = date.format(DATE)

    private fun reverse(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        id: UUID,
        body: String,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl = postRaw(tenant, actor, "$BASE/$id/reversal", body, key)

    private fun attempt(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        id: UUID,
        body: String,
        key: String,
    ): MockHttpServletResponse = reverse(tenant, actor, id, body, key).andReturn().response

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun postRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
        body: String?,
        key: String = uuidV7().toString(),
        branchId: UUID? = tenant.branchId,
        authorities: Set<String> = WRITE_AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(token(tenant, actor, branchId, authorities)))
        }

    private fun getRaw(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
        selectedBranch: UUID? = null,
    ): ResultActionsDsl =
        mockMvc.get(path) {
            with(authentication(token(tenant, actor, selectedBranch, WRITE_AUTHORITIES)))
        }

    private fun get(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        path: String,
    ): ApiResult {
        val response: MockHttpServletResponse = getRaw(tenant, actor, path).andReturn().response
        assertEquals(200, response.status, "$path: ${response.contentAsString}")
        return ApiResult(json.readTree(response.contentAsString))
    }

    private fun token(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        branchId: UUID?,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = branchId,
            email = "$actor@journal-api.test",
            fullName = "Journal API actor",
            permissions = authorities,
        ),
    )

    private fun deniedCount(
        tenant: ManualJournalFixture.Tenant,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(tenant.organisationId)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
        )

    /** No fingerprint, no facts and no posting-request id may appear anywhere in a body. */
    private fun assertNoInternals(result: ApiResult) {
        val text = result.root.toString()
        listOf("fingerprint", "facts", "request_fingerprint").forEach {
            assertFalse(text.contains(it), "$it must not be exposed: $text")
        }
    }

    private class ApiResult(
        val root: JsonNode,
    ) {
        fun node(field: String): JsonNode = root.get(field)

        fun text(field: String): String = root.get(field).asString()

        fun optText(field: String): String? = root.get(field)?.takeUnless { it.isNull }?.asString()

        fun date(field: String): LocalDate = LocalDate.parse(text(field), DATE)
    }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private companion object {
        const val BASE = ApiPaths.ACCOUNTING_JOURNALS
        const val REPLAYED = IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        val WRITE_AUTHORITIES = setOf("journal.view", "journal.reverse")
    }
}

package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The opening-balance REST surface over HTTP (#520, ADR 0061 D4, B4): the real security chain, the
 * idempotency filter and the SERIALIZABLE boundary, the services and PostgreSQL. The token carries
 * the coarse authority each route's `@PreAuthorize` reads; what a caller may do is the database's
 * grants, which the services check, so a service refusal is given to a token that holds every
 * authority and to a user the database does not grant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// The test wires the MockMvc, the services and the database it drives, one each.
@Suppress("LongParameterList")
class OpeningBalanceApiIntegrationTests(
    private val mockMvc: MockMvc,
    dsl: DSLContext,
    manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val json = JsonMapper.builder().build()

    @Test
    fun `a batch is drafted, amended, lined, returned and resubmitted over HTTP`() {
        val t = tenant("returned")
        val id =
            post(t, t.maker, BATCHES, """{"description":"Go-live"}""")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("DRAFT") }
                    jsonPath("$.functional_currency_code") { value("KES") }
                }.body()
                .text("id")
        val amended =
            patch(
                t,
                t.maker,
                "$BATCHES/$id",
                """{"row_version":0,"description":"Go-live balances"}""",
            ).andExpect { status { isOk() } }
                .body()
        assertEquals("Go-live balances", amended.text("description"))

        put(t, t.maker, "$BATCHES/$id/lines", lines(amended.long("row_version"), t))
            .andExpect { status { isOk() } }
        post(t, t.maker, "$BATCHES/$id/submit", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING_APPROVAL") }
        }
        val pending = get(t, t.checker, "$BATCHES/$id").long("row_version")
        listOf("approve", "reject").forEach { act ->
            val stale = """{"reason":"Read earlier","row_version":${pending - 1}}"""
            post(t, t.checker, "$BATCHES/$id/$act", stale).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value(PostingErrorCodes.OPENING_BATCH_STALE) }
            }
        }
        post(t, t.checker, "$BATCHES/$id/reject", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_REJECT_REASON_REQUIRED) }
        }
        post(t, t.checker, "$BATCHES/$id/reject", """{"reason":"Check the equity line"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("DRAFT") }
            }
        val returned = get(t, t.maker, "$BATCHES/$id").long("row_version")
        post(t, t.maker, "$BATCHES/$id/submit", """{"row_version":${returned - 1}}""")
            .andExpect { status { isConflict() } }
        post(t, t.maker, "$BATCHES/$id/submit", """{"row_version":$returned}""")
            .andExpect { status { isOk() } }

        val detail = get(t, t.maker, "$BATCHES/$id")
        assertEquals(2, detail.get("line_count").asInt())
        // A returned batch names no decision, so only its maker is left to name.
        val people = detail.get("people").toList().map { it.text("id") }
        assertEquals(listOf(t.maker.toString()), people)
        val listed = get(t, t.maker, BATCHES).get("items").single()
        assertEquals(detail.get("people"), listed.get("people"))
        val lineTotal = get(t, t.maker, "$BATCHES/$id/lines").get("page").get("total_items")
        assertEquals(2, lineTotal.asInt())
    }

    @Test
    fun `a waiting batch is withdrawn to a draft by its maker alone`() {
        val t = tenant("withdrawn")
        val id = draft(t)
        post(t, t.maker, "$BATCHES/$id/withdraw", null).andExpect {
            status { isConflict() }
            jsonPath("$.code") {
                value(PostingErrorCodes.OPENING_BATCH_TRANSITION_NOT_ALLOWED)
            }
        }
        put(t, t.maker, "$BATCHES/$id/lines", lines(0, t)).andExpect { status { isOk() } }
        val submitted =
            post(t, t.maker, "$BATCHES/$id/submit", null)
                .andExpect { status { isOk() } }
                .body()
                .long("row_version")
        val other = fx.newAdministrator(t.tenant, "other")
        post(t, other, "$BATCHES/$id/withdraw", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_BATCH_NOT_THE_MAKER) }
        }
        post(t, t.maker, "$BATCHES/$id/withdraw", """{"row_version":${submitted - 1}}""")
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value(PostingErrorCodes.OPENING_BATCH_STALE) }
            }
        post(t, t.maker, "$BATCHES/$id/withdraw", """{"row_version":$submitted}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("DRAFT") }
                jsonPath("$.submitted_by") { value(null) }
            }
        // Nobody approves what its maker took back, and the maker may send it again.
        post(t, t.checker, "$BATCHES/$id/approve", null).andExpect { status { isConflict() } }
        post(t, t.maker, "$BATCHES/$id/submit", null).andExpect { status { isOk() } }
    }

    @Test
    fun `readiness says everything a submission would refuse, and changes nothing`() {
        val t = tenant("readiness")
        val id = draft(t)
        val empty = get(t, t.checker, "$BATCHES/$id/readiness")
        assertEquals(false, empty.get("ready").asBoolean())
        assertEquals(listOf(PostingErrorCodes.OPENING_BATCH_EMPTY), problems(empty))

        // One line at a branch, the other at head office, and the two do not balance.
        val unbalanced = lines(0, t, credit = "900.00", creditBranch = t.tenant.branchId)
        val version =
            put(t, t.maker, "$BATCHES/$id/lines", unbalanced)
                .andExpect { status { isOk() } }
                .body()
                .long("row_version")
        assertEquals(
            listOf(
                PostingErrorCodes.OPENING_BATCH_UNBALANCED,
                PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING,
            ),
            problems(get(t, t.checker, "$BATCHES/$id/readiness")),
        )

        put(t, t.maker, "$BATCHES/$id/lines", lines(version, t))
            .andExpect { status { isOk() } }
        val ready = get(t, t.checker, "$BATCHES/$id/readiness")
        assertEquals(true, ready.get("ready").asBoolean())
        assertEquals("DRAFT", get(t, t.maker, "$BATCHES/$id").text("status"))

        // A batch that is cancelled has nothing left to be ready for.
        post(t, t.maker, "$BATCHES/$id/cancel", null).andExpect { status { isOk() } }
        getAs(t, t.maker, "$BATCHES/$id/readiness", AUTHORITIES)
            .andExpect { status { isConflict() } }
    }

    @Test
    fun `an approved batch posts one journal, and only its reversal by another person undoes it`() {
        val t = tenant("reversed")
        val (id, journalId) = approved(t)
        val journals = get(t, t.checker, "$BATCHES/$id").get("journals")
        assertEquals(listOf(journalId), journals.toList().map { it.text("journal_entry_id") })
        val line = get(t, t.checker, "$BATCHES/$id/lines").get("items").get(0)
        assertEquals("1010", line.text("account_code"))
        assertTrue(line.text("account_name").isNotBlank())

        assertEquals(
            1,
            get(t, t.checker, "$BATCHES?status=POSTED").get("page").get("total_items").asInt(),
        )
        val reverser = fx.newAdministrator(t.tenant, "reverser")
        // The generic reversal route refuses an opening journal while the batch stands posted.
        post(
            t,
            reverser,
            "${ApiPaths.ACCOUNTING_JOURNALS}/$journalId/reversal",
            """{"reason":"The generic route"}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_JOURNAL_NOT_REVERSIBLE) }
        }
        post(t, t.checker, "$BATCHES/$id/reverse", """{"reason":"Restart"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_BATCH_SELF_REVERSAL) }
        }
        post(t, reverser, "$BATCHES/$id/reverse", """{"reason":"Migration restarted"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REVERSED") }
                jsonPath("$.journals.length()") { value(1) }
            }
        post(t, t.maker, BATCHES, """{"description":"Second go-live"}""")
            .andExpect { status { isCreated() } }
    }

    @Test
    fun `an approval and an import replayed with the same key act once`() {
        val t = tenant("replay")
        val id = draft(t)
        val csv = "$CSV_HEADER\n1010,,KES,DEBIT,1500.00,,\n3010,,KES,CREDIT,1500.00,,\n"
        val key = uuidV7()
        val first =
            postWithKey(t, t.maker, "$BATCHES/$id/import", importJson(0, csv), key)
                .andExpect { status { isOk() } }
                .body()
        val replay =
            postWithKey(t, t.maker, "$BATCHES/$id/import", importJson(0, csv), key)
                .andExpect { status { isOk() } }
                .body()
        assertEquals(first.get("row_version").asLong(), replay.get("row_version").asLong())
        assertEquals(1L, replay.get("row_version").asLong())

        post(t, t.maker, "$BATCHES/$id/submit", null).andExpect { status { isOk() } }
        val before = fx.journalCount(t.tenant)
        val approvalKey = uuidV7()
        val approved =
            postWithKey(t, t.checker, "$BATCHES/$id/approve", null, approvalKey)
                .andExpect { status { isOk() } }
                .body()
        val replayed =
            postWithKey(t, t.checker, "$BATCHES/$id/approve", null, approvalKey)
                .andExpect { status { isOk() } }
                .body()
        assertEquals(
            approved.get("journals").get(0).text("journal_entry_id"),
            replayed.get("journals").get(0).text("journal_entry_id"),
        )
        assertEquals(before + 1, fx.journalCount(t.tenant))
    }

    @Test
    fun `a bad CSV row refuses the file by row number, and a 2,001-line file is too large`() {
        val t = tenant("csv")
        val id = draft(t)
        post(
            t,
            t.maker,
            "$BATCHES/$id/import",
            importJson(0, "$CSV_HEADER\n1010,,KES,DEBIT,x,,\n"),
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_IMPORT_INVALID) }
            jsonPath("$.detail") { value("Row 2: number_invalid.") }
        }

        val many = "1010,,KES,DEBIT,1.00,,\n".repeat(OVER_LIMIT)
        post(
            t,
            t.maker,
            "$BATCHES/$id/import",
            importJson(0, "$CSV_HEADER\n$many"),
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_BATCH_TOO_LARGE) }
        }

        val rows =
            (1..OVER_LIMIT).joinToString(",") {
                """{"account_id":"${t.equity}","currency":"KES","side":"CREDIT","amount":"1.00"}"""
            }
        put(t, t.maker, "$BATCHES/$id/lines", """{"row_version":0,"lines":[$rows]}""")
            .andExpect { status { isBadRequest() } }
    }

    @Test
    fun `every route refuses a caller without its authority and a stranger the database`() {
        val t = tenant("authority")
        val id = draft(t)
        val none = emptySet<String>()
        val viewOnly = setOf(VIEW)
        // Reads need the view code: a caller holding nothing is refused each of them.
        getAs(t, t.maker, BATCHES, none).andExpect { status { isForbidden() } }
        getAs(t, t.maker, "$BATCHES/$id", none).andExpect { status { isForbidden() } }
        getAs(t, t.maker, "$BATCHES/$id/lines", none).andExpect { status { isForbidden() } }
        getAs(t, t.maker, "$BATCHES/$id/readiness", none).andExpect { status { isForbidden() } }
        // Preparation needs the prepare code: a view-only caller is refused every one of them.
        post(t, t.maker, BATCHES, null, authorities = none).andExpect {
            status { isForbidden() }
        }
        patch(t, t.maker, "$BATCHES/$id", """{"row_version":0,"description":"x"}""", viewOnly)
            .andExpect { status { isForbidden() } }
        put(t, t.maker, "$BATCHES/$id/lines", lines(0, t), viewOnly)
            .andExpect { status { isForbidden() } }
        post(t, t.maker, "$BATCHES/$id/import", importJson(0, "x"), viewOnly)
            .andExpect { status { isForbidden() } }
        post(t, t.maker, "$BATCHES/$id/submit", null, viewOnly)
            .andExpect { status { isForbidden() } }
        post(t, t.maker, "$BATCHES/$id/withdraw", null, viewOnly)
            .andExpect { status { isForbidden() } }
        post(t, t.maker, "$BATCHES/$id/cancel", null, viewOnly)
            .andExpect { status { isForbidden() } }
        // Decisions: approve and reject need the approve code; stranded cancellation and reversal
        // need their own break-glass codes.
        post(t, t.checker, "$BATCHES/$id/approve", null, authorities = viewOnly).andExpect {
            status { isForbidden() }
        }
        post(t, t.checker, "$BATCHES/$id/reject", """{"reason":"x"}""", viewOnly).andExpect {
            status { isForbidden() }
        }
        post(t, t.checker, "$BATCHES/$id/cancel-stranded", """{"reason":"x"}""", viewOnly)
            .andExpect {
                status { isForbidden() }
            }
        post(t, t.checker, "$BATCHES/$id/reverse", """{"reason":"x"}""", authorities = viewOnly)
            .andExpect { status { isForbidden() } }

        val stranger = fx.newUser("opening-stranger")
        post(t, stranger, BATCHES, null).andExpect { status { isForbidden() } }
    }

    @Test
    fun `another tenant's branch and account are unknown to a batch`() {
        val t = tenant("foreign")
        val other = fx.provisionTenant("opening-api-other", fx.newUser("opening-api-other"))
        val id = draft(t)
        put(
            t,
            t.maker,
            "$BATCHES/$id/lines",
            """{"row_version":0,"lines":[
                {"branch_id":"${other.branchId}","account_id":"${t.equity}","currency":"KES",
                 "side":"CREDIT","amount":"1.00"},
                {"account_id":"${t.tenant.cashAccountId}","currency":"KES","side":"DEBIT",
                 "amount":"1.00"}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_LINES_INVALID) }
            jsonPath("$.detail") { value("Row 1: branch_unknown.") }
        }
        put(
            t,
            t.maker,
            "$BATCHES/$id/lines",
            """{"row_version":0,"lines":[
                {"account_id":"${other.cashAccountId}","currency":"KES","side":"DEBIT",
                 "amount":"1.00"}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_LINES_INVALID) }
            jsonPath("$.detail") { value("Row 1: account_unknown.") }
        }
    }

    @Test
    fun `a rate of eleven digits is a 400 over JSON and a derived amount too large a 422`() {
        val t = tenant("json-overflow")
        val usd = fx.manualAccount(t.tenant.organisationId, "1051", "ASSET", "USD")
        val id = draft(t)
        // The body's own pattern caps a rate at ten integer digits, before the rules run.
        put(
            t,
            t.maker,
            "$BATCHES/$id/lines",
            """{"row_version":0,"lines":[
                {"account_id":"$usd","currency":"USD","side":"DEBIT",
                 "amount":"1.00","exchange_rate":"99999999999"},
                {"account_id":"${t.equity}","currency":"KES","side":"CREDIT","amount":"1.00"}]}""",
        ).andExpect { status { isBadRequest() } }
        // Each input is valid alone; the functional amount they derive is not. Its row is named.
        put(
            t,
            t.maker,
            "$BATCHES/$id/lines",
            """{"row_version":0,"lines":[
                {"account_id":"$usd","currency":"USD","side":"DEBIT",
                 "amount":"10000000000000000","exchange_rate":"1000"},
                {"account_id":"${t.equity}","currency":"KES","side":"CREDIT","amount":"1.00"}]}""",
        ).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.OPENING_LINES_INVALID) }
            jsonPath("$.detail") { value("Row 1: amount_invalid.") }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** A tenant, its equity account, and the maker and checker holding the opening codes. */
    private class Books(
        val tenant: ManualJournalFixture.Tenant,
        val equity: UUID,
    ) {
        val organisationId: UUID get() = tenant.organisationId
        val maker: UUID get() = tenant.maker
        val checker: UUID get() = tenant.checker
    }

    private fun tenant(label: String): Books {
        val maker = fx.newUser("opening-api-maker-$label")
        val tenant = fx.provisionTenant("opening-api-$label", maker)
        val equity = fx.manualAccount(tenant.organisationId, "3010", "EQUITY")
        fx.grantDirectly(
            tenant.organisationId,
            maker,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
        )
        fx.grantDirectly(
            tenant.organisationId,
            tenant.checker,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
        )
        return Books(tenant, equity)
    }

    /** A batch drafted, lined, submitted and approved by the checker: its id and journal. */
    private fun approved(t: Books): Pair<String, String> {
        val id = draft(t)
        put(t, t.maker, "$BATCHES/$id/lines", lines(0, t)).andExpect { status { isOk() } }
        post(t, t.maker, "$BATCHES/$id/submit", null).andExpect { status { isOk() } }
        val posted =
            post(t, t.checker, "$BATCHES/$id/approve", null)
                .andExpect { status { isOk() } }
                .body()
        return id to posted.get("journals").get(0).text("journal_entry_id")
    }

    /** One draft of the maker's, with a single line, so the batch is open for the test. */
    private fun draft(t: Books): String =
        post(t, t.maker, BATCHES, """{"description":"Draft"}""")
            .andExpect {
                status { isCreated() }
            }.body()
            .text("id")

    private fun lines(
        rowVersion: Long,
        t: Books,
        credit: String = "1500.00",
        creditBranch: UUID? = null,
    ): String {
        val branch = creditBranch?.let { """"branch_id":"$it",""" }.orEmpty()
        return """{"row_version":$rowVersion,"lines":[
            {"account_id":"${t.tenant.cashAccountId}","currency":"KES","side":"DEBIT",
             "amount":"1500.00"},
            {$branch"account_id":"${t.equity}","currency":"KES","side":"CREDIT",
             "amount":"$credit"}]}"""
    }

    private fun problems(readiness: JsonNode): List<String> =
        readiness.get("problems").toList().map { it.text("code") }

    private fun importJson(
        rowVersion: Long,
        csv: String,
    ): String = json.writeValueAsString(mapOf("row_version" to rowVersion, "csv" to csv))

    private fun post(
        t: Books,
        actor: UUID,
        path: String,
        body: String?,
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl = postWithKey(t, actor, path, body, uuidV7(), authorities)

    private fun postWithKey(
        t: Books,
        actor: UUID,
        path: String,
        body: String?,
        key: UUID,
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(token(t, actor, authorities)))
        }

    private fun patch(
        t: Books,
        actor: UUID,
        path: String,
        body: String,
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.patch(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(t, actor, authorities)))
        }

    private fun put(
        t: Books,
        actor: UUID,
        path: String,
        body: String,
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.put(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token(t, actor, authorities)))
        }

    /** A read as [actor] holding exactly [authorities]; the caller checks the answer. */
    private fun getAs(
        t: Books,
        actor: UUID,
        path: String,
        authorities: Set<String>,
    ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token(t, actor, authorities))) }

    private fun get(
        t: Books,
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(t, actor, AUTHORITIES))) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { json.readTree(it) }

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun JsonNode.long(field: String): Long = get(field).asLong()

    private fun token(
        t: Books,
        actor: UUID,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = t.organisationId,
            membershipId = uuidV7(),
            branchId = t.tenant.branchId,
            email = "$actor@opening-api.test",
            fullName = "Opening API actor",
            permissions = authorities,
        ),
    )

    private companion object {
        const val BATCHES = ApiPaths.ACCOUNTING_OPENING_BALANCES
        const val VIEW = "opening_balance.view"
        const val CSV_HEADER =
            "account_code,branch_code,currency,direction,amount,exchange_rate," +
                "subledger_item_count"
        const val OVER_LIMIT = 2001

        /** The coarse authorities every opening route reads, held by the tenant's people. */
        val AUTHORITIES =
            setOf(
                "opening_balance.view",
                "opening_balance.prepare",
                "opening_balance.approve",
                "opening_balance.reverse",
                "accounting_draft.cancel",
                "journal.reverse",
                "gl_account.view",
                "journal.view",
            )
    }
}

package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.request
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The surplus-appropriation REST surface over HTTP (#524): the real security chain, the
 * idempotency filter and the SERIALIZABLE boundary. The token carries the coarse authority each
 * route's `@PreAuthorize` reads; the database's grants decide what a caller may do.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// The test wires the MockMvc, the services and the database it drives, one each.
@Suppress("LongParameterList")
class SurplusAppropriationApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
    context: ApplicationContext,
) {
    private val fx = AppropriationFixture(dsl, database.ownerDsl, jdbcTemplate, context)
    private val json = JsonMapper.builder().build()

    @Test
    fun `an appropriation is drafted, amended, submitted, returned, approved and reversed`() {
        val s = fx.closedYear("saapi-flow")
        val created =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400"))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("DRAFT") }
                    jsonPath("$.net_surplus") { value("5000.000000") }
                    jsonPath("$.year_end_date") { value(date(s.yearEnd)) }
                    jsonPath("$.lines.length()") { value(2) }
                    jsonPath("$.minimum_percent") { value(null as Any?) }
                }.body()
        val path = "$BASE/${created.text("id")}"
        val limits = get(s, s.maker, path).get("limits")
        assertEquals("20", limits.text("minimum_percent"))
        assertEquals(0, BigDecimal("1000").compareTo(BigDecimal(limits.text("minimum_reserve"))))
        assertEquals(0, BigDecimal("5000").compareTo(BigDecimal(limits.text("retained_earnings"))))
        send(s, s.maker, HttpMethod.PUT, path, body(s, "1000", "500", version = 0))
            .andExpect { status { isOk() } }
        send(s, s.maker, HttpMethod.POST, "$path/submit", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING_APPROVAL") }
        }
        send(s, s.checker, HttpMethod.POST, "$path/reject", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") {
                value(PostingErrorCodes.APPROPRIATION_REJECT_REASON_REQUIRED)
            }
        }
        send(s, s.checker, HttpMethod.POST, "$path/reject", """{"reason":"Check it"}""")
            .andExpect { jsonPath("$.status") { value("DRAFT") } }
        send(s, s.maker, HttpMethod.POST, "$path/submit", null).andExpect { status { isOk() } }

        val key = uuidV7()
        repeat(2) {
            send(s, s.checker, HttpMethod.POST, "$path/approve", null, key).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("POSTED") }
                jsonPath("$.minimum_percent") { value("20") }
                jsonPath("$.journal.journal_entry_id") { exists() }
            }
        }
        assertEquals(1, journals(s, "APPROPRIATION"))

        val posted = get(s, s.maker, path)
        assertTrue(posted.get("journal").text("journal_entry_id").isNotBlank())
        assertTrue(posted.get("limits").isNull, "a posted one is measured against nothing")
        assertTrue(posted.get("lines").toList().all { it.text("account_code").isNotBlank() })

        reverseTwice(s, path)
        val detail = get(s, s.maker, path)
        assertEquals(posted.get("journal"), detail.get("journal"), "still what it posted")
        assertEquals(2, detail.get("lines").size())
        assertEquals(
            1,
            get(s, s.maker, "$BASE?status=REVERSED")
                .get("page")
                .get("total_items")
                .asInt(),
        )
    }

    @Test
    fun `a decision that names an older version of the draft is refused`() {
        val s = fx.closedYear("saapi-stale")
        val id =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400")).body().text("id")
        val path = "$BASE/$id"
        send(s, s.maker, HttpMethod.POST, "$path/submit", null).andExpect { status { isOk() } }
        listOf("approve", "reject").forEach { act ->
            val stale = """{"reason":"Read earlier","row_version":0}"""
            send(s, s.checker, HttpMethod.POST, "$path/$act", stale).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.appropriation_stale") }
            }
        }
    }

    /** The third person reverses, and a replay of the same key posts nothing more. */
    private fun reverseTwice(
        s: AppropriationFixture.Scenario,
        path: String,
    ) {
        val reversalKey = uuidV7()
        repeat(2) {
            send(
                s,
                s.third,
                HttpMethod.POST,
                "$path/reverse",
                """{"reason":"Wrong"}""",
                reversalKey,
            ).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REVERSED") }
            }
        }
        assertEquals(1, journals(s, "REVERSAL"))
    }

    @Test
    fun `a draft is cancelled, and a body that is not one is refused`() {
        val s = fx.closedYear("saapi-cancel")
        val id =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400"))
                .body()
                .text("id")
        send(s, s.maker, HttpMethod.POST, "$BASE/$id/cancel", null)
            .andExpect { jsonPath("$.status") { value("CANCELLED") } }
        listOf(
            "{}",
            body(s, "-1", "400"),
            body(s, "1000.0000001", "400"),
            body(s, "1000", "400").replace("\"LEDGER\"", "\"SOMETHING\""),
        ).forEach { bad ->
            send(s, s.maker, HttpMethod.POST, BASE, bad).andExpect { status { isBadRequest() } }
        }
        send(s, s.maker, HttpMethod.GET, "$BASE/${uuidV7()}", null).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value(PostingErrorCodes.APPROPRIATION_NOT_FOUND) }
        }
    }

    @Test
    fun `a draft its maker left is cancelled by an administrator, with a reason`() {
        val s = fx.closedYear("saapi-stranded")
        val id =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400")).body().text("id")
        val path = "$BASE/$id/cancel-stranded"
        val why = """{"reason":"The maker left"}"""
        val administrator = setOf(AccountingPermissions.ACCOUNTING_DRAFT_CANCEL)
        send(s, s.checker, HttpMethod.POST, path, why).andExpect { status { isForbidden() } }
        send(s, s.checker, HttpMethod.POST, path, "{}", authorities = administrator)
            .andExpect { status { isUnprocessableContent() } }
        send(s, s.checker, HttpMethod.POST, path, why, authorities = administrator).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
            jsonPath("$.status_reason") { value("The maker left") }
        }
        send(s, s.checker, HttpMethod.POST, path, why, authorities = administrator).andExpect {
            status { isConflict() }
            jsonPath("$.code") {
                value(PostingErrorCodes.APPROPRIATION_TRANSITION_NOT_ALLOWED)
            }
        }
    }

    @Test
    fun `a draft's least transfer follows the ledger when its year is closed again`() {
        val s = fx.closedYear("saapi-reclosed")
        val id =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400")).body().text("id")
        fx.reopen(s)
        fx.post(s, s.income, PostingSide.CREDIT, "100")
        fx.close(s)

        val draft = get(s, s.maker, "$BASE/$id")

        assertEquals(0, BigDecimal("5000").compareTo(BigDecimal(draft.text("net_surplus"))))
        val least = draft.get("limits").text("minimum_reserve")
        assertEquals(0, BigDecimal("1020").compareTo(BigDecimal(least)))
        send(s, s.maker, HttpMethod.POST, "$BASE/$id/submit", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value(PostingErrorCodes.RESERVE_TRANSFER_BELOW_MINIMUM) }
        }
    }

    @Test
    fun `each route wants its authority, and the database its grant`() {
        val s = fx.closedYear("saapi-authority")
        val id =
            send(s, s.maker, HttpMethod.POST, BASE, body(s, "1000", "400")).body().text("id")
        listOf(
            HttpMethod.GET to BASE,
            HttpMethod.POST to BASE,
            HttpMethod.POST to "$BASE/$id/submit",
            HttpMethod.POST to "$BASE/$id/approve",
            HttpMethod.POST to "$BASE/$id/reverse",
        ).forEach { (method, path) ->
            val content = body(s, "1000", "400").takeIf { path == BASE && method != HttpMethod.GET }
            send(s, s.maker, method, path, content, authorities = emptySet())
                .andExpect { status { isForbidden() } }
        }
        val stranger = fx.reversalFixture.newChecker("saapi-stranger-${uuidV7()}")
        send(s, stranger, HttpMethod.GET, BASE, null).andExpect { status { isForbidden() } }
    }

    private fun body(
        s: AppropriationFixture.Scenario,
        statutory: String,
        transfer: String,
        version: Long? = null,
    ): String =
        """
        {${version?.let { "\"row_version\":$it," }.orEmpty()}
        "year_end_date":"${date(s.yearEnd)}","agm_date":"${date(s.agm)}",
        "posting_date":"${date(s.postingDate)}","surplus_source":"LEDGER",
        "statutory_reserve_amount":"$statutory",
        "transfers":[{"gl_account_id":"${s.general}","amount":"$transfer"}]}
        """.trimIndent()

    private fun date(value: java.time.LocalDate): String = DATE.format(value)

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun send(
        s: AppropriationFixture.Scenario,
        actor: UUID,
        method: HttpMethod,
        path: String,
        body: String?,
        key: UUID = uuidV7(),
        authorities: Set<String> = AUTHORITIES,
    ): ResultActionsDsl =
        mockMvc.request(method, path) {
            if (method != HttpMethod.GET) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
            }
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(token(s, actor, authorities)))
        }

    private fun get(
        s: AppropriationFixture.Scenario,
        actor: UUID,
        path: String,
    ): JsonNode = send(s, actor, HttpMethod.GET, path, null).andExpect { status { isOk() } }.body()

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun journals(
        s: AppropriationFixture.Scenario,
        entryType: String,
    ): Int =
        dsl.fetchCount(
            JOURNAL_ENTRY,
            JOURNAL_ENTRY.ORGANISATION_ID
                .eq(s.organisationId)
                .and(JOURNAL_ENTRY.ENTRY_TYPE.eq(entryType)),
        )

    private fun token(
        s: AppropriationFixture.Scenario,
        actor: UUID,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = s.organisationId,
            membershipId = uuidV7(),
            branchId = s.tenant.branchId,
            email = "$actor@appropriation-api.test",
            fullName = "Appropriation API actor",
            permissions = authorities,
        ),
    )

    private companion object {
        const val BASE = ApiPaths.ACCOUNTING_SURPLUS_APPROPRIATIONS
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        val AUTHORITIES =
            setOf(
                AccountingPermissions.APPROPRIATION_VIEW,
                AccountingPermissions.APPROPRIATION_PREPARE,
                AccountingPermissions.APPROPRIATION_APPROVE,
                AccountingPermissions.JOURNAL_REVERSE,
            )
    }
}

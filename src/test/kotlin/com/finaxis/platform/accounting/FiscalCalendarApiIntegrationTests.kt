package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.adapter.outbound.persistence.FiscalCalendarFixture
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.CreateOrUpdateTenantSettingCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.TenantSettingsService
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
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
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fiscal calendar and period-close REST surface over HTTP (#52, ADR 0051): the real security
 * chain, the idempotency filter and SERIALIZABLE boundary, the services and PostgreSQL.
 *
 * The token carries the coarse authority each route's `@PreAuthorize` reads; what a caller may
 * actually do is the database's grants, which the services check. A test that proves a service
 * refusal therefore gives the token the authority and the database role less. Both of a tenant's
 * actors are tenant administrators, so they hold every fiscal-period code, break-glass included.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class FiscalCalendarApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val settings: TenantSettingsService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val calendar = FiscalCalendarFixture(dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a calendar-months year is created with twelve future periods and one is opened`() {
        val tenant = tenant("months")

        val year =
            createYear(
                tenant,
                """{"code":"FY2027","name":"Financial year 2027","layout":""" +
                    """{"kind":"CALENDAR_MONTHS","start_year":2027,"start_month":1}}""",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.code") { value("FY2027") }
                jsonPath("$.start_date") { value("01-01-2027") }
                jsonPath("$.end_date") { value("31-12-2027") }
                jsonPath("$.status.period_count") { value(12) }
                jsonPath("$.status.fully_divided") { value(true) }
            }.body()
        val yearId = year.text("id")

        val periods =
            get(tenant, "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?fiscal_year_id=$yearId&size=50")
        assertEquals(12, periods.node("items").size())
        assertEquals(12, periods.node("page").get("total_items").asInt())
        assertEquals("01-01-2027", periods.node("items").get(0).text("start_date"))
        assertEquals("FUTURE", periods.node("items").get(0).text("status"))
        val january = periods.node("items").get(0).text("id")

        postAs(tenant, tenant.maker, "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$january/open", null)
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("OPEN") }
            }

        assertEquals(
            1,
            get(tenant, "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?status=OPEN").node("items").size(),
        )
        assertEquals("OPEN", periodStatus(january))
        assertEquals(yearId, get(tenant, "${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId").text("id"))
        assertEquals(1, get(tenant, ApiPaths.ACCOUNTING_FISCAL_YEARS).node("items").size())
    }

    @Test
    fun `an undivided year is tiled period by period and a gap is refused`() {
        val tenant = tenant("undivided")
        val yearId =
            createYear(
                tenant,
                """{"code":"U","name":"Undivided","layout":{"kind":"UNDIVIDED",""" +
                    """"start_date":"01-01-2027","end_date":"31-12-2027"}}""",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.status.period_count") { value(0) }
            }.body()
                .text("id")

        addPeriod(tenant, yearId, "01-02-2027", "28-02-2027").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.fiscal_period_not_contiguous") }
        }
        addPeriod(tenant, yearId, "01-01-2027", "31-01-2027").andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("FUTURE") }
            jsonPath("$.start_date") { value("01-01-2027") }
        }

        assertEquals(1, periodCount(tenant.organisationId))
    }

    @Test
    fun `an explicit layout and a week pattern are created from their own fields`() {
        val tenant = tenant("layouts")

        createYear(
            tenant,
            """{"code":"E","name":"Short","layout":{"kind":"EXPLICIT","periods":[""" +
                """{"start_date":"01-10-2027","end_date":"31-10-2027","name":"Oct"},""" +
                """{"start_date":"01-11-2027","end_date":"31-12-2027"}]}}""",
        ).andExpect {
            status { isCreated() }
            jsonPath("$.status.period_count") { value(2) }
        }
        createYear(
            tenant,
            """{"code":"R","name":"Retail","layout":{"kind":"WEEK_PATTERN",""" +
                """"start_date":"03-01-2028","pattern":"THIRTEEN_FOUR_WEEK"}}""",
        ).andExpect {
            status { isCreated() }
            jsonPath("$.status.period_count") { value(13) }
        }
    }

    @Test
    fun `a direct close needs a reason, and reopen and lock need a second person`() {
        val tenant = tenant("close")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val id = period.fiscalPeriodId.toString()
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$id"
        mockMvc
            .get("$base/close-evidence") { with(authentication(token(tenant, tenant.maker))) }
            .andExpect { status { isNoContent() } }

        postAs(tenant, tenant.maker, "$base/close", """{"reason":" "}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.fiscal_period_reason_required") }
        }
        assertEquals("OPEN", periodStatus(id))

        postAs(tenant, tenant.maker, "$base/close", """{"reason":"August close"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CLOSED") }
        }
        get(tenant, "$base/close-evidence").also {
            assertEquals(0, java.math.BigDecimal(it.text("debit_total")).signum())
            assertEquals(0, java.math.BigDecimal(it.text("credit_total")).signum())
            assertEquals(0, it.node("accounts_moved").asInt())
            assertTrue(Regex("""\d{2}-\d{2}-\d{4}""").matches(it.text("business_date")))
        }

        postAs(tenant, tenant.maker, "$base/reopen", """{"reason":"Correction"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.fiscal_period_self_approval") }
        }
        postAs(tenant, tenant.checker, "$base/reopen", """{"reason":"Correction"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("OPEN") }
        }
        postAs(tenant, tenant.maker, "$base/close", """{"reason":"Again"}""")
            .andExpect { status { isOk() } }
        postAs(tenant, tenant.maker, "$base/lock", """{"reason":"Audited"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.fiscal_period_self_approval") }
        }
        postAs(tenant, tenant.checker, "$base/lock", """{"reason":"Audited"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("LOCKED") }
        }
        assertEquals("LOCKED", periodStatus(id))
    }

    @Test
    fun `reopen and lock without the break-glass grant are the named 403`() {
        val tenant = tenant("breakglass")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${period.fiscalPeriodId}"
        postAs(tenant, tenant.maker, "$base/close", """{"reason":"Close"}""")
            .andExpect { status { isOk() } }
        val limited = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, limited, "fiscal_period.view")

        listOf("reopen" to "fiscal_period.reopen", "lock" to "fiscal_period.lock").forEach {
            postAs(tenant, limited, "$base/${it.first}", """{"reason":"x"}""").andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: ${it.second}.") }
            }
        }
        assertEquals("CLOSED", periodStatus(period.fiscalPeriodId.toString()))
    }

    @Test
    fun `a close request is approved by a second person and never by its requester`() {
        val tenant = tenant("approve")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val id = period.fiscalPeriodId.toString()
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$id"

        val request =
            postAs(tenant, tenant.maker, "$base/close-requests", """{"reason":"Month end"}""")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("PENDING") }
                    jsonPath("$.requested_by") { value(tenant.maker.toString()) }
                }.body()
        val requestId = request.text("id")
        val decide = "${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/$requestId"
        val read = get(tenant, decide)
        assertEquals(id, read.text("fiscal_period_id"))
        assertEquals("Month end", read.text("request_reason"))

        postAs(tenant, tenant.maker, "$base/close", """{"reason":"Direct"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.fiscal_period_close_request_pending") }
        }
        postAs(tenant, tenant.maker, "$decide/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.fiscal_period_close_self_approval") }
        }
        assertEquals("OPEN", periodStatus(id))

        postAs(tenant, tenant.checker, "$decide/approve", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CLOSED") }
        }

        assertEquals("CLOSED", periodStatus(id))
        val listed = get(tenant, "$base/close-requests")
        assertEquals(1, listed.node("items").size())
        assertEquals("APPROVED", listed.node("items").get(0).text("status"))
        assertEquals(
            tenant.checker.toString(),
            listed.node("items").get(0).text("decided_by"),
        )
        val closer = get(tenant, base).node("closed_by")
        assertEquals(tenant.checker.toString(), closer.text("id"), "the approval is the close")
    }

    @Test
    fun `a request is rejected by a second person and withdrawn only by its requester`() {
        val tenant = tenant("reject")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${period.fiscalPeriodId}"
        val first = requestClose(tenant, base)

        postAs(tenant, tenant.maker, "${decideBase(first)}/reject", """{"reason":"No"}""")
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("accounting.fiscal_period_close_self_approval") }
            }
        postAs(tenant, tenant.checker, "${decideBase(first)}/reject", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.fiscal_period_reason_required") }
        }
        postAs(tenant, tenant.checker, "${decideBase(first)}/reject", """{"reason":"Not ready"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
                jsonPath("$.decision_reason") { value("Not ready") }
                jsonPath("$.decided_by") { value(tenant.checker.toString()) }
            }
        postAs(tenant, tenant.checker, "${decideBase(first)}/withdraw", null).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.fiscal_period_close_request_not_pending") }
        }

        val second = requestClose(tenant, base)
        postAs(tenant, tenant.checker, "${decideBase(second)}/withdraw", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.fiscal_period_close_not_the_requester") }
        }
        postAs(tenant, tenant.maker, "${decideBase(second)}/withdraw", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("WITHDRAWN") }
        }
        assertEquals("OPEN", periodStatus(period.fiscalPeriodId.toString()))
        assertEquals(2, requestCount(period.fiscalPeriodId))
    }

    @Test
    fun `with maker-checker on, the direct close is refused and the request path closes`() {
        val tenant = tenant("switch")
        withRequestContext {
            settings.createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId = tenant.organisationId,
                    key = TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY,
                    value = "true",
                    actorId = tenant.maker,
                ),
            )
        }
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val id = period.fiscalPeriodId.toString()
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$id"

        postAs(tenant, tenant.maker, "$base/close", """{"reason":"Direct"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.fiscal_period_close_requires_approval") }
        }
        assertEquals("OPEN", periodStatus(id))

        val request = requestClose(tenant, base)
        postAs(tenant, tenant.checker, "${decideBase(request)}/approve", null)
            .andExpect { status { isOk() } }
        assertEquals("CLOSED", periodStatus(id))
    }

    @Test
    fun `another tenant's ids are a 404 on every route and nothing moves`() {
        val mine = tenant("xmine")
        val theirs = tenant("xtheirs")
        val period = calendar.createPeriod(theirs.organisationId, FiscalPeriodStatus.OPEN)
        val periodId = period.fiscalPeriodId.toString()
        val request = requestClose(theirs, "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId")
        val yearId =
            dsl
                .select(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID)
                .from(ACCOUNTING_FISCAL_PERIOD)
                .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(period.fiscalPeriodId))
                .fetchSingle(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID)
        val periods = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/$periodId"
        val years = "${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId"
        val requests = "${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/${request.text("id")}"

        listOf(years, periods, "$periods/close-evidence", "$periods/close-requests").forEach {
            mockMvc
                .get(it) { with(authentication(token(mine, mine.maker))) }
                .andExpect { status { isNotFound() } }
        }
        mockMvc
            .get("${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?fiscal_year_id=$yearId") {
                with(authentication(token(mine, mine.maker)))
            }.andExpect { status { isNotFound() } }
        listOf(
            "$periods/open",
            "$periods/close",
            "$periods/reopen",
            "$periods/lock",
            "$periods/close-requests",
            "$requests/approve",
            "$requests/reject",
            "$requests/withdraw",
        ).forEach {
            postAs(mine, mine.maker, it, """{"reason":"x"}""").andExpect { status { isNotFound() } }
        }
        addPeriod(mine, yearId.toString(), "01-01-2027", "31-01-2027")
            .andExpect { status { isNotFound() } }

        assertEquals("OPEN", periodStatus(periodId))
        assertEquals(1, requestCount(period.fiscalPeriodId))
        assertEquals(0, periodCount(mine.organisationId))
    }

    @Test
    fun `a caller without the grant gets the named 403 and nothing is written`() {
        val tenant = tenant("named")
        val viewer = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, viewer, "fiscal_period.view")

        postAs(
            tenant,
            viewer,
            ApiPaths.ACCOUNTING_FISCAL_YEARS,
            """{"code":"FY","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                """"start_year":2027,"start_month":1}}""",
        ).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: fiscal_period.open.") }
        }
        assertEquals(0, yearCount(tenant.organisationId))
    }

    @Test
    fun `the PLATFORM organisation is refused on a read and a write`() {
        val platform = Tenant(PlatformOrganisation.ID, seedUser(), seedUser())

        mockMvc
            .get(ApiPaths.ACCOUNTING_FISCAL_YEARS) {
                with(authentication(token(platform, platform.maker)))
            }.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
        createYear(
            platform,
            """{"code":"FY","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                """"start_year":2027,"start_month":1}}""",
        ).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("tenant_context_required") }
        }
        assertEquals(0, yearCount(PlatformOrganisation.ID))
    }

    @Test
    fun `a create replayed with the same key returns the same response and one year`() {
        val tenant = tenant("replay")
        val key = uuidV7().toString()
        val body =
            """{"code":"FY2027","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                """"start_year":2027,"start_month":1}}"""

        val first = createYear(tenant, body, key).andReturn().response
        val second = createYear(tenant, body, key).andReturn().response

        assertEquals(201, first.status)
        assertEquals(201, second.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals(first.getHeader("Location"), second.getHeader("Location"))
        assertNull(first.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(1, yearCount(tenant.organisationId))
        assertEquals(12, periodCount(tenant.organisationId))
    }

    @Test
    fun `a duplicate code is a 409 and malformed input is a 400, never a 500`() {
        val tenant = tenant("errors")
        val body =
            """{"code":"FY2027","name":"Year","layout":{"kind":"CALENDAR_MONTHS",""" +
                """"start_year":2027,"start_month":1}}"""
        createYear(tenant, body).andExpect { status { isCreated() } }

        createYear(tenant, body).andExpect {
            status { isConflict() }
        }
        createYear(
            tenant,
            """{"code":"FY2","name":"Year","layout":""" +
                """{"kind":"CALENDAR_MONTHS","start_year":2027}}""",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("validation_failed") }
        }
        listOf(
            "${ApiPaths.ACCOUNTING_FISCAL_YEARS}/not-a-uuid",
            "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/not-a-uuid",
            "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/not-a-uuid/close-evidence",
            "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?fiscal_year_id=x",
            "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}?status=SOFT_CLOSED",
        ).forEach {
            mockMvc
                .get(it) { with(authentication(token(tenant, tenant.maker))) }
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
        }
        postAs(tenant, tenant.maker, "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/x/close", "{}")
            .andExpect { status { isBadRequest() } }
        listOf("0", "101", "x").forEach {
            mockMvc
                .get("${ApiPaths.ACCOUNTING_FISCAL_YEARS}?size=$it") {
                    with(authentication(token(tenant, tenant.maker)))
                }.andExpect { status { is4xxClientError() } }
        }
        assertEquals(1, yearCount(tenant.organisationId))
    }

    @Test
    fun `a close replayed with the same key returns the same body and one transition`() {
        val tenant = tenant("closereplay")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val path = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${period.fiscalPeriodId}/close"
        val key = uuidV7().toString()

        val first =
            postAs(tenant, tenant.maker, path, """{"reason":"Close"}""", key)
                .andReturn()
                .response
        val second =
            postAs(tenant, tenant.maker, path, """{"reason":"Close"}""", key)
                .andReturn()
                .response

        assertEquals(200, first.status)
        assertEquals(200, second.status)
        assertEquals(first.contentAsString, second.contentAsString)
        assertEquals("true", second.getHeader(IdempotencyKeyFilter.IDEMPOTENCY_REPLAYED_HEADER))
        assertEquals(
            1,
            dsl.fetchCount(
                FISCAL_PERIOD_TRANSITION_LOG,
                FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID
                    .eq(period.fiscalPeriodId)
                    .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE")),
            ),
        )
    }

    @Test
    fun `what a close would refuse is told before anyone asks for it, and stops no request`() {
        val tenant = tenant("readiness")
        val first = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val next = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN, 1)
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${next.fiscalPeriodId}"

        val ready =
            get(
                tenant,
                "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${first.fiscalPeriodId}/close-readiness",
            )
        assertEquals(true, ready.node("ready").asBoolean())
        assertEquals(0, ready.node("problems").size())

        val blocked = get(tenant, "$base/close-readiness")
        assertEquals(false, blocked.node("ready").asBoolean())
        assertEquals(
            listOf(
                "accounting.fiscal_period_not_ended",
                "accounting.fiscal_period_previous_not_closed",
            ),
            blocked.node("problems").values().map { it.text("code") },
        )
        assertTrue(blocked.node("problems").all { it.text("detail").isNotBlank() })
        assertEquals(
            listOf("accounting.fiscal_period_previous_not_closed"),
            get(tenant, "$base/close-readiness?before_period_end=true")
                .node("problems")
                .values()
                .map { it.text("code") },
        )

        requestClose(tenant, base)
        assertEquals("OPEN", periodStatus(next.fiscalPeriodId.toString()))
    }

    @Test
    fun `only an open period of the tenant has a close to ask about`() {
        val tenant = tenant("readiness-status")
        val other = tenant("readiness-other")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.CLOSED)
        val path = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${period.fiscalPeriodId}/close-readiness"

        mockMvc
            .get(path) { with(authentication(token(tenant, tenant.maker))) }
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.fiscal_period_transition_not_allowed") }
            }
        mockMvc
            .get(path) { with(authentication(token(other, other.maker))) }
            .andExpect { status { isNotFound() } }
    }

    @Test
    fun `reads need fiscal_period view and another tenant's request is a 404`() {
        val tenant = tenant("reads")
        val other = tenant("reads2")
        val period = calendar.createPeriod(tenant.organisationId, FiscalPeriodStatus.OPEN)
        val base = "${ApiPaths.ACCOUNTING_FISCAL_PERIODS}/${period.fiscalPeriodId}"
        val request = requestClose(tenant, base)
        val blind = seedUser()
        tenants.grantTenantPermissionsExactly(tenant.organisationId, blind, "fiscal_period.open")

        listOf(
            base,
            "$base/close-evidence",
            "$base/close-readiness",
            "$base/close-requests",
        ).forEach {
            mockMvc
                .get(it) { with(authentication(token(tenant, blind))) }
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.detail") { value("Missing permission: fiscal_period.view.") }
                }
        }
        // The request read-back is the gated service's: another tenant's id is unknown to it.
        postAs(other, other.maker, "${decideBase(request)}/withdraw", null)
            .andExpect { status { isNotFound() } }
        get(tenant, base).also {
            assertEquals(8, it.node("number").asInt())
            assertEquals(period.fiscalPeriodId.toString(), it.text("id"))
        }
    }

    private fun requestClose(
        tenant: Tenant,
        periodBase: String,
    ): JsonNode =
        postAs(tenant, tenant.maker, "$periodBase/close-requests", """{"reason":"Month end"}""")
            .andExpect { status { isCreated() } }
            .body()

    private fun decideBase(request: JsonNode) =
        "${ApiPaths.ACCOUNTING_FISCAL_PERIOD_CLOSE_REQUESTS}/${request.text("id")}"

    private fun createYear(
        tenant: Tenant,
        body: String,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl = postAs(tenant, tenant.maker, ApiPaths.ACCOUNTING_FISCAL_YEARS, body, key)

    private fun addPeriod(
        tenant: Tenant,
        yearId: String,
        start: String,
        end: String,
    ): ResultActionsDsl =
        postAs(
            tenant,
            tenant.maker,
            "${ApiPaths.ACCOUNTING_FISCAL_YEARS}/$yearId/periods",
            """{"name":"Period","start_date":"$start","end_date":"$end"}""",
        )

    private fun postAs(
        tenant: Tenant,
        actor: UUID,
        path: String,
        body: String?,
        key: String = uuidV7().toString(),
    ): ResultActionsDsl =
        mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
            with(authentication(token(tenant, actor)))
        }

    private fun get(
        tenant: Tenant,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(tenant, tenant.maker))) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { json.readTree(it) }

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.node(field: String): JsonNode = get(field)

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun token(
        tenant: Tenant,
        actor: UUID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@fiscal-api.test",
            fullName = "Fiscal API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun tenant(label: String): Tenant {
        val maker = seedUser()
        val checker = seedUser()
        val organisationId = tenants.createActiveOrganisation("fiscalapi-$label", maker)
        tenants.grantTenantAdmin(organisationId, checker)
        return Tenant(organisationId, maker, checker)
    }

    private fun periodStatus(id: String): String? =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.STATUS)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(UUID.fromString(id)))
            .fetchOne(ACCOUNTING_FISCAL_PERIOD.STATUS)

    private fun periodCount(organisationId: UUID): Int =
        dsl.fetchCount(
            ACCOUNTING_FISCAL_PERIOD,
            ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId),
        )

    private fun yearCount(organisationId: UUID): Int =
        dsl.fetchCount(
            ACCOUNTING_FISCAL_YEAR,
            ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId),
        )

    private fun requestCount(periodId: UUID): Int =
        dsl.fetchCount(
            FISCAL_PERIOD_CLOSE_REQUEST,
            FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID.eq(periodId),
        )

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "fiscalapi-$id")
            .set(USER_ACCOUNT.EMAIL, "fiscalapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "fiscalapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private class Tenant(
        val organisationId: UUID,
        val maker: UUID,
        val checker: UUID,
    )

    private companion object {
        val AUTHORITIES =
            setOf(
                "fiscal_period.view",
                "fiscal_period.open",
                "fiscal_period.close",
                "fiscal_period.reopen",
                "fiscal_period.lock",
            )
    }
}

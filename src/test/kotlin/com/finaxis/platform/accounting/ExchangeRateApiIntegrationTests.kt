package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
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
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The reference exchange-rate and tolerance REST surface over HTTP (#444, ADR 0054): the real
 * security chain, the idempotency filter and SERIALIZABLE boundary, the services and PostgreSQL.
 *
 * The token carries the coarse authority each route's `@PreAuthorize` reads; what a caller may do
 * is the database's grants, which the services check. A test that proves a service refusal
 * therefore gives the token every authority and the database role less. Roles are the tenant's
 * seeded ones: the operator proposes rates, the approver approves them, and only the
 * administrators hold the tolerance codes.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("TooManyFunctions", "LargeClass")
class ExchangeRateApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a batch is proposed, listed with filters, approved by a second person and read back`() {
        val tenant = tenant("flow")
        val batch =
            post(
                tenant,
                tenant.operator,
                RATES,
                batch(rate("129.5"), rate("130.25", "01-09-2026"), rate("131", type = "CLOSING")),
            ).andExpect {
                status { isCreated() }
                jsonPath("$.items.length()") { value(3) }
                jsonPath("$.items[0].status") { value("PENDING") }
                jsonPath("$.items[0].rate") { value("129.5000000000") }
                jsonPath("$.items[0].functional_currency_code") { value("KES") }
                jsonPath("$.items[0].proposed_by") { value(tenant.operator.toString()) }
            }.body()
        val first = batch.get("items").get(0).text("id")

        post(tenant, tenant.approver, "$RATES/$first/approve", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("APPROVED") }
            jsonPath("$.decided_by") { value(tenant.approver.toString()) }
        }

        val all = get(tenant, tenant.approver, "$RATES?size=2")
        assertEquals(2, all.get("items").size())
        assertEquals(3, all.get("page").get("total_items").asInt())
        assertEquals(true, all.get("page").get("has_next").asBoolean())
        assertEquals(1, items(tenant, "status=APPROVED").size())
        assertEquals(1, items(tenant, "rate_type=CLOSING").size())
        assertEquals(3, items(tenant, "currency_code=USD").size())
        assertEquals(0, items(tenant, "currency_code=EUR").size())
        assertEquals(1, items(tenant, "from=01-09-2026&to=01-09-2026").size())
        assertEquals(2, items(tenant, "to=31-08-2026").size())
        val read = get(tenant, tenant.approver, "$RATES/$first")
        assertEquals(first, read.text("id"))
        assertEquals(
            listOf(tenant.operator, tenant.approver).map { it.toString() },
            read.get("people").toList().map { it.text("id") },
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "129.5", "130.25")
    }

    @Test
    fun `the proposer never decides and an approver never proposes, each a named 403`() {
        val tenant = tenant("duties")
        val rate = proposeOne(tenant, tenant.admin)

        post(tenant, tenant.admin, "$RATES/$rate/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_self_approval") }
        }
        post(tenant, tenant.admin, "$RATES/$rate/reject", """{"reason":"No"}""").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_self_approval") }
        }
        post(tenant, tenant.secondAdmin, "$RATES/$rate/withdraw", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_not_the_proposer") }
        }
        post(tenant, tenant.approver, RATES, batch(rate("2"))).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: exchange_rate.propose.") }
        }
        post(tenant, tenant.operator, "$RATES/$rate/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: exchange_rate.approve.") }
        }
        assertEquals("PENDING", rateStatus(rate))
        assertEquals(1, rateCount(tenant.organisationId))
    }

    @Test
    fun `a mutation without its view and a read without it are named 403s`() {
        val tenant = tenant("views")
        val proposeOnly = tenant.holding("exchange_rate.propose")
        val viewOnly = tenant.holding("exchange_rate.view")

        post(tenant, proposeOnly, RATES, batch(rate("2"))).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: exchange_rate.view.") }
        }
        post(tenant, viewOnly, RATES, batch(rate("2"))).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: exchange_rate.propose.") }
        }
        mockMvc
            .get(RATES) { with(authentication(token(tenant, proposeOnly))) }
            .andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: exchange_rate.view.") }
            }
        assertEquals(0, rateCount(tenant.organisationId))
    }

    @Test
    fun `a rejection needs a reason, is kept on the rate and ends the proposal`() {
        val tenant = tenant("reject")
        val rate = proposeOne(tenant, tenant.operator)

        post(tenant, tenant.approver, "$RATES/$rate/reject", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_reason_required") }
        }
        post(tenant, tenant.approver, "$RATES/$rate/reject", """{"reason":"Wrong fixing"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
                jsonPath("$.decision_reason") { value("Wrong fixing") }
            }
        post(tenant, tenant.approver, "$RATES/$rate/approve", null).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.exchange_rate_not_pending") }
        }
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Wrong fixing",
        )
    }

    @Test
    fun `several rates are approved at once, in the order asked, superseding a rate`() {
        val tenant = tenant("approve-many")
        val earlier = proposeOne(tenant, tenant.operator)
        approveMany(tenant, tenant.approver, earlier).andExpect { status { isOk() } }
        val ids =
            proposeAll(tenant, tenant.operator, rate("130"), rate("131", type = "CLOSING"))

        approveMany(tenant, tenant.approver, ids[1], ids[0]).andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].id") { value(ids[1]) }
            jsonPath("$.items[1].id") { value(ids[0]) }
            jsonPath("$.items[1].status") { value("APPROVED") }
            jsonPath("$.items[1].decided_by") { value(tenant.approver.toString()) }
        }
        val superseded = get(tenant, tenant.approver, "$RATES/$earlier")
        assertEquals("SUPERSEDED", superseded.text("status"))
        assertEquals(ids[0], superseded.text("superseded_by_rate_id"))
        assertEquals(3, tenant.auditCount("exchange_rate.approve", "SUCCESS"))
    }

    @Test
    fun `one refused rate refuses the whole decision and is named`() {
        val tenant = tenant("approve-none")
        val other = tenant("approve-none-other")
        val ids = proposeAll(tenant, tenant.operator, rate("130"), rate("131", type = "CLOSING"))
        val own = proposeAll(tenant, tenant.admin, rate("140", "01-09-2026")).single()
        val foreign = proposeOne(other, other.operator)

        fun refused(
            actor: UUID,
            code: String,
            vararg rateIds: String,
        ) {
            approveMany(tenant, actor, *rateIds).andExpect {
                status { is4xxClientError() }
                jsonPath("$.code") { value("accounting.$code") }
                jsonPath("$.violations[0].field") { value("rate_ids[1]") }
            }
            assertEquals("PENDING", rateStatus(ids[0]))
        }
        refused(tenant.admin, "exchange_rate_self_approval", ids[0], own)
        refused(tenant.approver, "exchange_rate_not_found", ids[0], foreign)
        refused(tenant.approver, "exchange_rate_batch_invalid", ids[0], ids[0])
        approveMany(tenant, tenant.approver, ids[1]).andExpect { status { isOk() } }
        refused(tenant.approver, "exchange_rate_not_pending", ids[0], ids[1])
        assertEquals("PENDING", rateStatus(foreign))
        assertEquals(1, tenant.denied("exchange_rate.approve", SELF_APPROVAL))
    }

    @Test
    fun `several rates are rejected at once with one reason, and the list is bounded`() {
        val tenant = tenant("reject-many")
        val ids = proposeAll(tenant, tenant.operator, rate("130"), rate("131", type = "CLOSING"))
        val both = ids.joinToString(",") { "\"$it\"" }

        post(tenant, tenant.approver, "$RATES/reject", """{"rate_ids":[$both]}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_reason_required") }
        }
        post(
            tenant,
            tenant.approver,
            "$RATES/reject",
            """{"rate_ids":[$both],"reason":"Yesterday's fixing"}""",
        ).andExpect {
            status { isOk() }
            jsonPath("$.items[0].status") { value("REJECTED") }
            jsonPath("$.items[1].decision_reason") { value("Yesterday's fixing") }
        }
        post(tenant, tenant.approver, "$RATES/approve", """{"rate_ids":[]}""")
            .andExpect { status { isBadRequest() } }
        val tooMany = List(101) { "\"${uuidV7()}\"" }.joinToString(",")
        post(tenant, tenant.approver, "$RATES/approve", """{"rate_ids":[$tooMany]}""")
            .andExpect { status { isBadRequest() } }
        approveMany(tenant, tenant.operator, ids[0]).andExpect { status { isForbidden() } }
    }

    @Test
    fun `an approved rate is revoked with a reason by someone other than its approver`() {
        val tenant = tenant("revoke")
        val id = proposeOne(tenant, tenant.operator)
        val reason = """{"reason":"Typed from the wrong column"}"""

        post(tenant, tenant.admin, "$RATES/$id/revoke", reason).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.exchange_rate_not_approved") }
        }
        post(tenant, tenant.approver, "$RATES/$id/approve", null).andExpect { status { isOk() } }
        post(tenant, tenant.admin, "$RATES/$id/revoke", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_reason_required") }
        }
        post(tenant, tenant.approver, "$RATES/$id/revoke", reason).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value(REVOKER_IS_APPROVER) }
        }
        post(tenant, tenant.admin, "$RATES/$id/revoke", reason).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("REVOKED") }
            jsonPath("$.decided_by") { value(tenant.approver.toString()) }
            jsonPath("$.revoked_by") { value(tenant.admin.toString()) }
            jsonPath("$.revocation_reason") { value("Typed from the wrong column") }
        }

        assertEquals(1, tenant.denied("exchange_rate.revoke", REVOKER_IS_APPROVER))
        assertEquals(1, tenant.auditCount("exchange_rate.revoke", "SUCCESS"))
        assertEquals(1, items(tenant, "status=REVOKED").size())
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Typed from the wrong column",
        )
        val again = proposeOne(tenant, tenant.operator)
        post(tenant, tenant.approver, "$RATES/$again/approve", null)
            .andExpect { status { isOk() } }
    }

    @Test
    fun `a malformed proposal is a 400 or 422, never a 500, and a duplicate pending is a 409`() {
        val tenant = tenant("invalid")

        post(tenant, tenant.operator, RATES, """{"rates":[]}""")
            .andExpect { status { isBadRequest() } }
        post(tenant, tenant.operator, RATES, batch(rate("0")))
            .andExpect { status { isBadRequest() } }
        post(tenant, tenant.operator, RATES, batch(rate("2", currency = "KES"))).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_currency_functional") }
            jsonPath("$.violations[0].field") { value("rates[0]") }
        }
        post(tenant, tenant.operator, RATES, batch(rate("2"), rate("3"))).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_batch_invalid") }
            jsonPath("$.violations[0].field") { value("rates[1]") }
        }
        assertEquals(0, rateCount(tenant.organisationId))

        proposeOne(tenant, tenant.operator)
        post(tenant, tenant.operator, RATES, batch(rate("2"))).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.exchange_rate_pending") }
            jsonPath("$.violations[0].field") { value("rates[0]") }
        }
        assertEquals(1, rateCount(tenant.organisationId))
    }

    @Test
    fun `a proposal replayed with the same key returns the same body and writes one rate`() {
        val tenant = tenant("replay")
        val key = uuidV7().toString()

        val first = post(tenant, tenant.operator, RATES, batch(rate("2")), key).body()
        val second =
            post(tenant, tenant.operator, RATES, batch(rate("2")), key)
                .andExpect { status { isCreated() } }
                .body()

        assertEquals(first, second)
        assertEquals(1, rateCount(tenant.organisationId))
    }

    @Test
    fun `a decision replayed with the same key returns the same body`() {
        val tenant = tenant("replay-decision")
        val rate = proposeOne(tenant, tenant.operator)
        val key = uuidV7().toString()

        val first = post(tenant, tenant.approver, "$RATES/$rate/approve", null, key).body()
        val second =
            post(tenant, tenant.approver, "$RATES/$rate/approve", null, key)
                .andExpect { status { isOk() } }
                .body()

        assertEquals(first, second)
    }

    @Test
    fun `a malformed list filter is a 400 invalid_parameter, never a 500`() {
        val tenant = tenant("bad-filters")
        listOf("rate_type=BOGUS", "status=BOGUS", "from=not-a-date").forEach { query ->
            mockMvc
                .get("$RATES?$query") { with(authentication(token(tenant, tenant.approver))) }
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
        }
    }

    @Test
    fun `a page is bounded and another tenant's rates are invisible and untouchable`() {
        val tenant = tenant("page")
        val other = tenant("other")
        val rate = proposeOne(tenant, tenant.operator)

        listOf("size=0", "size=101", "page=-1").forEach { query ->
            mockMvc
                .get("$RATES?$query") { with(authentication(token(tenant, tenant.approver))) }
                .andExpect { status { is4xxClientError() } }
        }
        mockMvc
            .get("$RATES?from=02-09-2026&to=01-09-2026") {
                with(authentication(token(tenant, tenant.approver)))
            }.andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("accounting.report_range_invalid") }
            }

        assertEquals(0, get(other, other.approver, RATES).get("items").size())
        mockMvc
            .get("$RATES/$rate") { with(authentication(token(other, other.approver))) }
            .andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("accounting.exchange_rate_not_found") }
            }
        post(other, other.approver, "$RATES/$rate/approve", null)
            .andExpect { status { isNotFound() } }
        post(other, other.approver, "$RATES/$rate/reject", """{"reason":"No"}""")
            .andExpect { status { isNotFound() } }
        post(other, other.operator, "$RATES/$rate/withdraw", null)
            .andExpect { status { isNotFound() } }
        assertEquals("PENDING", rateStatus(rate))
    }

    @Test
    fun `the PLATFORM organisation is refused on a read and a write`() {
        val platform = tenant("reserved-org")
        val principal = token(platform, platform.admin, PlatformOrganisation.ID)

        mockMvc
            .get(RATES) { with(authentication(principal)) }
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("tenant_context_required") }
            }
        mockMvc
            .post(RATES) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = batch(rate("2"))
                with(authentication(principal))
            }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `a tolerance is proposed by an administrator, approved by another and read back`() {
        val tenant = tenant("tolerance")

        val id =
            post(
                tenant,
                tenant.admin,
                TOLERANCES,
                """{"band_bps":250,"max_rate_age_days":3}""",
            ).andExpect {
                status { isCreated() }
                jsonPath("$.currency_code") { value(null) }
                jsonPath("$.band_bps") { value(250) }
                jsonPath("$.status") { value("PENDING") }
            }.body()
                .text("id")

        post(tenant, tenant.admin, "$TOLERANCES/$id/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_self_approval") }
        }
        post(tenant, tenant.secondAdmin, "$TOLERANCES/$id/approve", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("APPROVED") }
            jsonPath("$.decided_by") { value(tenant.secondAdmin.toString()) }
        }

        assertEquals(id, get(tenant, tenant.approver, "$TOLERANCES/$id").text("id"))
        val approved = get(tenant, tenant.approver, "$TOLERANCES?status=APPROVED")
        assertEquals(1, approved.get("items").size())
        assertEquals(1, approved.get("page").get("total_items").asInt())
        assertEquals(
            0,
            get(tenant, tenant.approver, "$TOLERANCES?status=PENDING").get("items").size(),
        )
        // A band is a number a row's own uuids and timestamps can spell by chance, so it is not
        // fed to the substring scan: no audit fact may hold it, whole, instead.
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
        AccountingAuditScan.rows(dsl, tenant.organisationId).forEach { row ->
            assertTrue(
                row.metadata.values.none { it.toString() == "250" },
                "${row.action} stores the band as a fact",
            )
        }
    }

    @Test
    fun `an approved band is retired by someone other than its approver`() {
        val tenant = tenant("retire")
        val id =
            proposeTolerance(tenant, tenant.admin, """{"currency_code":"USD","band_bps":5}""")
        post(tenant, tenant.secondAdmin, "$TOLERANCES/$id/approve", null)
            .andExpect { status { isOk() } }

        val reason = """{"reason":"The band is no longer needed"}"""
        post(tenant, tenant.admin, "$TOLERANCES/$id/retire", null).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_reason_required") }
        }
        post(tenant, tenant.secondAdmin, "$TOLERANCES/$id/retire", reason).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_retirer_is_approver") }
        }
        post(tenant, tenant.admin, "$TOLERANCES/$id/retire", reason).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("RETIRED") }
            jsonPath("$.retired_by") { value(tenant.admin.toString()) }
            jsonPath("$.retirement_reason") { value("The band is no longer needed") }
        }
        post(tenant, tenant.admin, "$TOLERANCES/$id/retire", reason).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_not_approved") }
        }
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "The band is no longer needed",
        )
    }

    @Test
    fun `a tolerance is rejected with a reason and withdrawn only by its proposer`() {
        val tenant = tenant("tolerance-decisions")
        val first =
            proposeTolerance(tenant, tenant.admin, """{"currency_code":"USD","band_bps":5}""")

        post(tenant, tenant.secondAdmin, "$TOLERANCES/$first/reject", "{}").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_reason_required") }
        }
        post(tenant, tenant.secondAdmin, "$TOLERANCES/$first/withdraw", null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_not_the_proposer") }
        }
        post(tenant, tenant.secondAdmin, "$TOLERANCES/$first/reject", """{"reason":"Too wide"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.status") { value("REJECTED") }
                jsonPath("$.decision_reason") { value("Too wide") }
            }
        val second =
            proposeTolerance(tenant, tenant.admin, """{"currency_code":"USD","band_bps":6}""")
        post(tenant, tenant.admin, "$TOLERANCES/$second/withdraw", null).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("WITHDRAWN") }
        }
    }

    @Test
    fun `the tolerance codes are the administrators' and a bad band is refused`() {
        val tenant = tenant("tolerance-grants")
        val other = tenant("tolerance-other")
        val id =
            proposeTolerance(tenant, tenant.admin, """{"currency_code":"USD","band_bps":5}""")

        post(tenant, tenant.operator, TOLERANCES, """{"band_bps":1}""").andExpect {
            status { isForbidden() }
            jsonPath("$.detail") {
                value("Missing permission: exchange_rate_tolerance.propose.")
            }
        }
        post(tenant, tenant.approver, "$TOLERANCES/$id/approve", null).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") {
                value("Missing permission: exchange_rate_tolerance.approve.")
            }
        }
        post(tenant, tenant.admin, TOLERANCES, """{"band_bps":10001}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("accounting.exchange_rate_tolerance_invalid") }
        }
        post(tenant, tenant.admin, TOLERANCES, """{"currency_code":"KES","band_bps":1}""")
            .andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("accounting.exchange_rate_currency_functional") }
            }
        post(tenant, tenant.admin, TOLERANCES, """{"currency_code":"USD","band_bps":1}""")
            .andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("accounting.exchange_rate_tolerance_pending") }
            }
        assertEquals(1, toleranceCount(tenant.organisationId))

        mockMvc
            .get("$TOLERANCES/$id") { with(authentication(token(other, other.approver))) }
            .andExpect { status { isNotFound() } }
        post(other, other.secondAdmin, "$TOLERANCES/$id/approve", null)
            .andExpect { status { isNotFound() } }
        assertEquals(0, get(other, other.approver, TOLERANCES).get("items").size())
    }

    @Test
    fun `a tolerance proposal replayed with the same key writes one band`() {
        val tenant = tenant("tolerance-replay")
        val key = uuidV7().toString()

        val first = post(tenant, tenant.admin, TOLERANCES, """{"band_bps":9}""", key).body()
        val second =
            post(tenant, tenant.admin, TOLERANCES, """{"band_bps":9}""", key)
                .andExpect { status { isCreated() } }
                .body()

        assertEquals(first, second)
        assertEquals(1, toleranceCount(tenant.organisationId))
    }

    private fun proposeOne(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
    ): String =
        post(tenant, actor, RATES, batch(rate("129.5")))
            .andExpect { status { isCreated() } }
            .body()
            .get("items")
            .get(0)
            .text("id")

    private fun proposeAll(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        vararg rates: String,
    ): List<String> =
        post(tenant, actor, RATES, batch(*rates))
            .andExpect { status { isCreated() } }
            .body()
            .get("items")
            .toList()
            .map { it.text("id") }

    private fun approveMany(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        vararg rateIds: String,
    ): ResultActionsDsl =
        post(
            tenant,
            actor,
            "$RATES/approve",
            rateIds.joinToString(",", """{"rate_ids":[""", "]}") { "\"$it\"" },
        )

    private fun proposeTolerance(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        body: String,
    ): String =
        post(tenant, actor, TOLERANCES, body)
            .andExpect { status { isCreated() } }
            .body()
            .text("id")

    private fun items(
        tenant: ExchangeRateTenantFixture,
        query: String,
    ): JsonNode = get(tenant, tenant.approver, "$RATES?$query").get("items")

    private fun rate(
        value: String,
        date: String = "31-08-2026",
        type: String = "DAILY",
        currency: String = "USD",
    ) = """{"currency_code":"$currency","rate_type":"$type","rate_date":"$date","rate":"$value"}"""

    private fun batch(vararg rates: String) = """{"rates":[${rates.joinToString(",")}]}"""

    private fun post(
        tenant: ExchangeRateTenantFixture,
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
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        path: String,
    ): JsonNode =
        mockMvc
            .get(path) { with(authentication(token(tenant, actor))) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response
            .contentAsString
            .let { json.readTree(it) }

    private fun ResultActionsDsl.body(): JsonNode =
        andReturn().response.contentAsString.let { json.readTree(it) }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun token(
        tenant: ExchangeRateTenantFixture,
        actor: UUID,
        organisationId: UUID = tenant.organisationId,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = actor,
            keycloakSubject = "user-$actor",
            organisationId = organisationId,
            membershipId = uuidV7(),
            branchId = null,
            email = "$actor@rate-api.test",
            fullName = "Rate API actor",
            permissions = AUTHORITIES,
        ),
    )

    private fun tenant(label: String) =
        ExchangeRateTenantFixture(tenants, dsl, "api-$label", seedUser())

    /** A user of its own, so no tenant here joins the local administrator's organisations. */
    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "rateapi-$id")
            .set(USER_ACCOUNT.EMAIL, "rateapi-$id@seed.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "rateapi")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun ExchangeRateTenantFixture.holding(vararg codes: String): UUID =
        memberHolding(*codes)

    private fun rateStatus(id: String): String? =
        dsl
            .select(EXCHANGE_RATE.STATUS)
            .from(EXCHANGE_RATE)
            .where(EXCHANGE_RATE.ID.eq(UUID.fromString(id)))
            .fetchOne(EXCHANGE_RATE.STATUS)

    private fun rateCount(organisationId: UUID): Int =
        dsl.fetchCount(EXCHANGE_RATE, EXCHANGE_RATE.ORGANISATION_ID.eq(organisationId))

    private fun toleranceCount(organisationId: UUID): Int =
        dsl.fetchCount(
            EXCHANGE_RATE_TOLERANCE,
            EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId),
        )

    private companion object {
        const val RATES = ApiPaths.ACCOUNTING_EXCHANGE_RATES
        const val SELF_APPROVAL = "accounting.exchange_rate_self_approval"
        const val REVOKER_IS_APPROVER = "accounting.exchange_rate_revoker_is_approver"
        const val TOLERANCES = ApiPaths.ACCOUNTING_EXCHANGE_RATE_TOLERANCES

        val AUTHORITIES =
            setOf(
                "exchange_rate.view",
                "exchange_rate.propose",
                "exchange_rate.approve",
                "exchange_rate_tolerance.propose",
                "exchange_rate_tolerance.approve",
            )
    }
}

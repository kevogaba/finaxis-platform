package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarErrors
import com.finaxis.platform.lifecycle.application.calendar.CreateMarketHolidayCommand
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayService
import com.finaxis.platform.lifecycle.domain.BusinessCalendarAuditActions
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Full-stack proof of `/api/v1/tenant/business-calendar` (#507, ADR 0060 Q7 and Q8): a maker
 * proposes a closure, a second person approves, cancels or withdraws it, a branch-scoped viewer
 * sees only its branch's closures and the tenant's own, the tenant reads its market's holidays, and
 * the second-person rules answer 403 and are audited `DENIED`.
 *
 * The closure tenants are made in the market `LS` (Lesotho) with business date 1 December 2097, and
 * every closure is dated in December 2097. The holiday read uses a `KE` tenant at its default
 * business date (a later one would refuse a holiday in 2096) with KE and TZ holidays in March 2096.
 * No class here touches the `NA` tenants of the closure service test.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class BusinessCalendarApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val database: IsolatedPostgresDatabase,
        private val holidays: MarketHolidayService,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Test
        fun `a closure is proposed, approved and cancelled over HTTP`() {
            val tenant = tenant("flow")
            val maker = seedUser("flow-maker")
            val checker = seedUser("flow-checker")
            val secondChecker = seedUser("flow-second-checker")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            fixture.grantTenantPermissionsWithViews(tenant, checker, APPROVE)
            fixture.grantTenantPermissionsWithViews(tenant, secondChecker, APPROVE)

            val proposed =
                propose(
                    token(tenant, maker, PROPOSE, VIEW),
                    """{"closure_date":"24-12-2097","reason":"Staff day"}""",
                ).expect(201)
            assertEquals("PENDING", proposed.text("status"))
            assertEquals("24-12-2097", proposed.text("closure_date"))
            val id = proposed.text("id")

            val approved = act(token(tenant, checker, APPROVE, VIEW), id, "approve").expect(200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals(checker.toString(), approved.text("decided_by"))

            val cancelled =
                act(
                    token(tenant, secondChecker, APPROVE, VIEW),
                    id,
                    "cancel",
                    """{"reason":"Re-opened"}""",
                ).expect(200)
            assertEquals("CANCELLED", cancelled.text("status"))
            assertEquals("Re-opened", cancelled.text("cancellation_reason"))
        }

        @Test
        fun `a maker approving their own closure is a 403 and audited DENIED`() {
            val tenant = tenant("self")
            val maker = seedUser("self-maker")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE, APPROVE)
            val makerToken = token(tenant, maker, PROPOSE, APPROVE, VIEW)

            val id = propose(makerToken, closureBody("25-12-2097")).expect(201).text("id")

            val refused = act(makerToken, id, "approve").expect(403)
            assertEquals(BusinessCalendarErrors.CLOSURE_SELF_DECISION, refused.text("code"))
            val denied =
                dsl.fetchCount(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ACTION
                        .eq(BusinessCalendarAuditActions.CLOSURE_APPROVE)
                        .and(AUDIT_EVENT.ENTITY_ID.eq(UUID.fromString(id)))
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
                )
            assertEquals(1, denied)
        }

        @Test
        fun `the tenant reads its market's active holidays`() {
            val tenant = tenant("holidays", country = "KE", setBusinessDate = false)
            val viewer = seedUser("holiday-reader")
            fixture.grantTenantPermissionsWithViews(tenant, viewer, VIEW)
            val operator = fixture.createPlatformOperator("holiday-reader-operator")
            val caller = PlatformCaller(operator, PlatformOrganisation.ID)
            withRequestContext {
                holidays.create(holiday("KE", LocalDate.of(2096, 3, 10), "Kenyan Holiday", caller))
                holidays.create(
                    holiday("TZ", LocalDate.of(2096, 3, 11), "Tanzanian Holiday", caller),
                )
            }

            val page =
                read(
                    "/holidays?from=01-03-2096&to=31-03-2096",
                    token(tenant, viewer, VIEW),
                ).expect(200)
            assertEquals(listOf("10-03-2096"), page.dates())
            assertEquals("KE", page.path("items")[0].text("market_code"))
        }

        @Test
        fun `a branch viewer lists only its branch's and the tenant's closures`() {
            val tenant = tenant("branches")
            val maker = seedUser("branch-maker")
            val viewer = seedUser("branch-viewer")
            val branchA = branch(tenant)
            val branchB = branch(tenant)
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            fixture.grantBranchPermissionsWithViews(tenant, branchA, viewer, VIEW)
            val makerToken = token(tenant, maker, PROPOSE, VIEW)

            val tenantWide = propose(makerToken, closureBody("22-12-2097")).expect(201)
            val closureA = propose(makerToken, closureBody("23-12-2097", branchA)).expect(201)
            val closureB = propose(makerToken, closureBody("24-12-2097", branchB)).expect(201)

            val viewerToken = token(tenant, viewer, VIEW)
            val visible = read("/closures", viewerToken).expect(200)
            assertEquals(listOf(tenantWide.text("id"), closureA.text("id")), visible.ids())
            assertEquals(2, visible.path("page").path("total_items").asLong())
            read("/closures/${closureB.text("id")}", viewerToken).expect(403)
        }

        @Test
        fun `a caller without business_calendar propose in the database gets a named 403`() {
            val tenant = tenant("no-propose")
            val viewer = seedUser("no-propose-viewer")
            fixture.grantTenantPermissionsWithViews(tenant, viewer, VIEW)

            val denied =
                propose(token(tenant, viewer, PROPOSE, VIEW), closureBody("24-12-2097")).expect(403)
            assertEquals("Missing permission: business_calendar.propose.", denied.text("detail"))
        }

        @Test
        fun `a past closure date is a 422 and a duplicate pending closure a 409`() {
            val tenant = tenant("dates")
            val maker = seedUser("dates-maker")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            val makerToken = token(tenant, maker, PROPOSE, VIEW)

            val onTheBusinessDate = propose(makerToken, closureBody("01-12-2097")).expect(422)
            assertEquals(
                BusinessCalendarErrors.CLOSURE_DATE_NOT_FUTURE,
                onTheBusinessDate.text("code"),
            )

            propose(makerToken, closureBody("24-12-2097")).expect(201)
            val duplicate = propose(makerToken, closureBody("24-12-2097")).expect(409)
            assertEquals(BusinessCalendarErrors.CLOSURE_PENDING_EXISTS, duplicate.text("code"))
        }

        @Test
        fun `another tenant's closure id is a 404 for a tenant-wide holder`() {
            val owner = tenant("owner")
            val maker = seedUser("owner-maker")
            fixture.grantTenantPermissionsWithViews(owner, maker, PROPOSE)
            val id =
                propose(token(owner, maker, PROPOSE, VIEW), closureBody("24-12-2097"))
                    .expect(201)
                    .text("id")

            val other = tenant("other")
            val reader = seedUser("other-reader")
            fixture.grantTenantPermissionsWithViews(other, reader, VIEW)

            read("/closures/$id", token(other, reader, VIEW)).expect(404)
        }

        @Test
        fun `a reversed closure window and a year-10000 query date are 400s`() {
            val tenant = tenant("windows")
            val reader = seedUser("window-reader")
            fixture.grantTenantPermissionsWithViews(tenant, reader, VIEW)
            val readerToken = token(tenant, reader, VIEW)

            val reversed = read("/closures?from=28-12-2097&to=01-12-2097", readerToken).expect(400)
            assertEquals("invalid_parameter", reversed.text("code"))

            // A raw `+` in a query string is read as a space, so the signed year is sent as a
            // request parameter, which carries the sign unchanged.
            val tooLate =
                mockMvc
                    .get(CLOSURES) {
                        param("from", "01-01-+10000")
                        with(authentication(readerToken))
                    }.expect(400)
            assertEquals("invalid_parameter", tooLate.text("code"))
        }

        @Test
        fun `a year-10000 closure date is a 422 and an unknown branch a 404`() {
            val tenant = tenant("range")
            val maker = seedUser("range-maker")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            val makerToken = token(tenant, maker, PROPOSE, VIEW)

            val tooLate = propose(makerToken, closureBody("01-01-+10000")).expect(422)
            assertEquals(BusinessCalendarErrors.DATE_OUT_OF_RANGE, tooLate.text("code"))

            propose(makerToken, closureBody("24-12-2097", uuidV7())).expect(404)
        }

        @Test
        fun `a checker rejects one closure and only its proposer withdraws the other`() {
            val tenant = tenant("decisions")
            val maker = seedUser("decide-maker")
            val checker = seedUser("decide-checker")
            val stranger = seedUser("decide-stranger")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            fixture.grantTenantPermissionsWithViews(tenant, checker, APPROVE)
            fixture.grantTenantPermissionsWithViews(tenant, stranger, PROPOSE)
            val makerToken = token(tenant, maker, PROPOSE, VIEW)
            val rejectedId = propose(makerToken, closureBody("26-12-2097")).expect(201).text("id")
            val withdrawnId = propose(makerToken, closureBody("27-12-2097")).expect(201).text("id")

            val rejected =
                act(
                    token(tenant, checker, APPROVE, VIEW),
                    rejectedId,
                    "reject",
                    """{"reason":"No"}""",
                ).expect(200)
            assertEquals("REJECTED", rejected.text("status"))
            assertEquals("No", rejected.text("decision_reason"))
            assertEquals(checker.toString(), rejected.text("decided_by"))

            act(token(tenant, checker, APPROVE, VIEW), withdrawnId, "reject").expect(400)

            val refused =
                act(token(tenant, stranger, PROPOSE, VIEW), withdrawnId, "withdraw").expect(403)
            assertEquals(BusinessCalendarErrors.CLOSURE_NOT_PROPOSER, refused.text("code"))

            val withdrawn = act(makerToken, withdrawnId, "withdraw").expect(200)
            assertEquals("WITHDRAWN", withdrawn.text("status"))
        }

        @Test
        fun `the reads refuse a bad status and a reversed window and serve a branch closure`() {
            val tenant = tenant("reads")
            val maker = seedUser("read-maker")
            val viewer = seedUser("read-viewer")
            val branch = branch(tenant)
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            fixture.grantBranchPermissionsWithViews(tenant, branch, viewer, VIEW)
            val closure =
                propose(token(tenant, maker, PROPOSE, VIEW), closureBody("28-12-2097", branch))
                    .expect(201)
                    .text("id")
            val viewerToken = token(tenant, viewer, VIEW)

            val badStatus = read("/closures?status=BOGUS", viewerToken).expect(400)
            assertEquals("invalid_parameter", badStatus.text("code"))

            val reversed = read("/holidays?from=28-03-2096&to=01-03-2096", viewerToken).expect(400)
            assertEquals("invalid_parameter", reversed.text("code"))

            val own = read("/closures/$closure", viewerToken).expect(200)
            assertEquals(branch.toString(), own.text("branch_id"))
        }

        /**
         * A tenant of market [country] (the fixture makes KE). Its business date is set to 1
         * December 2097 unless [setBusinessDate] is false.
         */
        private fun tenant(
            label: String,
            country: String = "LS",
            setBusinessDate: Boolean = true,
        ): UUID {
            val admin = fixture.createPlatformOperator("$label-admin")
            val organisation = withRequestContext { fixture.createActiveOrganisation(label, admin) }
            database.ownerDsl
                .update(ORGANISATION)
                .set(ORGANISATION.COUNTRY_CODE, country)
                .where(ORGANISATION.ID.eq(organisation))
                .execute()
            if (setBusinessDate) {
                database.ownerDsl
                    .update(BUSINESS_DATE)
                    .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, LocalDate.of(2097, 12, 1))
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
                    .execute()
            }
            return organisation
        }

        private fun branch(organisation: UUID): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(BRANCH)
                .set(BRANCH.ID, id)
                .set(BRANCH.ORGANISATION_ID, organisation)
                .set(BRANCH.BRANCH_CODE, "B-$id")
                .set(BRANCH.BRANCH_NAME, "Calendar branch")
                .set(BRANCH.BRANCH_TYPE, "BRANCH")
                .set(BRANCH.STATUS, "ACTIVE")
                .set(BRANCH.TIMEZONE, "Africa/Maseru")
                .set(BRANCH.CREATED_AT, now)
                .set(BRANCH.UPDATED_AT, now)
                .execute()
            return id
        }

        private fun holiday(
            market: String,
            date: LocalDate,
            name: String,
            caller: PlatformCaller,
        ) = CreateMarketHolidayCommand(
            caller = caller,
            marketCode = market,
            holidayDate = date,
            name = name,
            sourceCitation = "Test citation",
        )

        @Test
        fun `a closure reason is bounded by code points, a 422 past 500 on propose and decision`() {
            val tenant = tenant("reason")
            val maker = seedUser("reason-maker")
            val checker = seedUser("reason-checker")
            fixture.grantTenantPermissionsWithViews(tenant, maker, PROPOSE)
            fixture.grantTenantPermissionsWithViews(tenant, checker, APPROVE)
            val makerToken = token(tenant, maker, PROPOSE, VIEW)
            val checkerToken = token(tenant, checker, APPROVE, VIEW)

            // 500 emoji are 1000 UTF-16 units but 500 code points, the service's unit: accepted.
            val id =
                propose(makerToken, closureBody("28-12-2097", reason = emoji(500)))
                    .expect(201)
                    .text("id")
            val tooLong =
                propose(makerToken, closureBody("29-12-2097", reason = emoji(501))).expect(422)
            assertEquals(BusinessCalendarErrors.REASON_TOO_LONG, tooLong.text("code"))

            val rejectTooLong =
                act(checkerToken, id, "reject", """{"reason":"${emoji(501)}"}""").expect(422)
            assertEquals(BusinessCalendarErrors.REASON_TOO_LONG, rejectTooLong.text("code"))
            val rejected =
                act(checkerToken, id, "reject", """{"reason":"${emoji(500)}"}""").expect(200)
            assertEquals("REJECTED", rejected.text("status"))
        }

        private fun emoji(count: Int): String = "\uD83D\uDE00".repeat(count)

        private fun propose(
            token: AppPrincipalAuthenticationToken,
            body: String,
        ): ResultActionsDsl =
            mockMvc.post(CLOSURES) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                json(body)
                with(authentication(token))
            }

        private fun act(
            token: AppPrincipalAuthenticationToken,
            id: String,
            action: String,
            body: String? = null,
        ): ResultActionsDsl =
            mockMvc.post("$CLOSURES/$id/$action") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) json(body)
                with(authentication(token))
            }

        private fun read(
            pathAndQuery: String,
            token: AppPrincipalAuthenticationToken,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.BUSINESS_CALENDAR}$pathAndQuery") {
                with(authentication(token))
            }

        /** Asserts the status and reads the JSON body, so a failed status names itself. */
        private fun ResultActionsDsl.expect(code: Int): JsonNode {
            val result = andReturn()
            val body = result.response.contentAsString
            assertEquals(code, result.response.status, body)
            return apiJsonCodec.mapper.readTree(body)
        }

        private fun JsonNode.text(field: String): String = path(field).asString()

        private fun JsonNode.dates(): List<String> =
            path("items").let { items -> List(items.size()) { items[it].text("holiday_date") } }

        private fun JsonNode.ids(): List<String> =
            path("items").let { items -> List(items.size()) { items[it].text("id") } }

        private fun MockHttpServletRequestDsl.json(body: String) {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

        private fun closureBody(
            date: String,
            branch: UUID? = null,
            reason: String = "Closed for the test",
        ): String {
            val branchPart = if (branch == null) "" else """"branch_id":"$branch","""
            return """{$branchPart"closure_date":"$date","reason":"$reason"}"""
        }

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@business-calendar.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        /**
         * A token for [userId] acting in [tenant], whose authorities are [permissions]. The route's
         * `@PreAuthorize` reads them; the database grants decide the service's own check, so a test
         * can hold an authority the database does not grant.
         */
        private fun token(
            tenant: UUID,
            userId: UUID,
            vararg permissions: String,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "user-$userId",
                organisationId = tenant,
                membershipId = uuidV7(),
                email = "user@business-calendar.test",
                fullName = "Business Calendar User",
                permissions = permissions.toSet(),
            ),
        )

        private companion object {
            const val VIEW = BusinessCalendarPermissions.VIEW
            const val PROPOSE = BusinessCalendarPermissions.PROPOSE
            const val APPROVE = BusinessCalendarPermissions.APPROVE
            const val CLOSURES = "${ApiPaths.BUSINESS_CALENDAR}/closures"
        }
    }

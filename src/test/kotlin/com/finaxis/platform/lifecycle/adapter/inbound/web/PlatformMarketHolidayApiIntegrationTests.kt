package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarErrors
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Full-stack proof of `/api/v1/platform/market-holidays` (#507, ADR 0060 Q7): a platform holder
 * with `market_holiday.manage` creates, renames and cancels a holiday in one step, the list is
 * filtered and paged, the date and text rules answer 400, 409 or 422, and a caller whose database
 * grants lack the mutation is refused by the service with a named 403.
 *
 * Every holiday this class makes is in 2098 (KE and TZ), so the other classes' markets and years
 * never see it, and every assertion filters by the window it created.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PlatformMarketHolidayApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Test
        fun `create, read, rename and cancel a holiday over HTTP`() {
            val operator = seedUser("holiday-crud")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)

            val created = createHoliday(token, CHRISTMAS).expect(201)
            assertEquals("KE", created.text("market_code"))
            assertEquals("25-12-2098", created.text("holiday_date"))
            assertEquals("ACTIVE", created.text("status"))
            val id = created.text("id")

            assertEquals("Christmas Day", getOne(token, id).expect(200).text("name"))

            val renamed = rename(token, id, "Christmas").expect(200)
            assertEquals("Christmas", renamed.text("name"))

            val cancelled = cancel(token, id).expect(200)
            assertEquals("CANCELLED", cancelled.text("status"))

            getOne(token, uuidV7().toString()).expect(404)
        }

        @Test
        fun `a repeated create with the same idempotency key replays the same answer`() {
            val operator = seedUser("holiday-replay")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)
            val key = uuidV7().toString()
            val body =
                """{"market_code":"KE","holiday_date":"26-12-2098","name":"Boxing Day",""" +
                    """"source_citation":"Public Holidays Act (Cap. 110)"}"""

            val first = createHoliday(token, body, key).expect(201)
            val second = createHoliday(token, body, key).expect(201)

            assertEquals(first, second)
        }

        @Test
        fun `the list filters by market, window and status and pages by date`() {
            val operator = seedUser("holiday-list")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)
            createHoliday(token, holidayBody("KE", "01-02-2098", "Founders Day")).expect(201)
            createHoliday(token, holidayBody("KE", "20-02-2098", "Heroes Day")).expect(201)
            val middle =
                createHoliday(
                    token,
                    holidayBody("KE", "10-02-2098", "Mid Day"),
                ).expect(201)
            createHoliday(token, holidayBody("TZ", "05-02-2098", "Other Market")).expect(201)
            cancel(token, middle.text("id")).expect(200)

            val window = "market_code=KE&from=01-02-2098&to=28-02-2098"
            val active = list(token, "$window&status=ACTIVE")
            assertEquals(2, active.path("page").path("total_items").asLong())
            assertEquals(
                listOf("01-02-2098", "20-02-2098"),
                active.dates(),
            )

            val secondPage = list(token, "$window&status=ACTIVE&size=1&page=1")
            assertEquals(listOf("20-02-2098"), secondPage.dates())

            val cancelled = list(token, "$window&status=CANCELLED")
            assertEquals(1, cancelled.path("page").path("total_items").asLong())
            assertEquals(listOf("10-02-2098"), cancelled.dates())
        }

        @Test
        fun `an ISO date, a reversed window and a bad body are 400s`() {
            val operator = seedUser("holiday-400")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)

            val iso = list(token, "from=2098-12-25", expected = 400)
            assertEquals("invalid_parameter", iso.text("code"))
            val reversed = list(token, "from=28-12-2098&to=01-12-2098", expected = 400)
            assertEquals("invalid_parameter", reversed.text("code"))

            val noCitation =
                createHoliday(
                    token,
                    """{"market_code":"KE","holiday_date":"27-12-2098","name":"No Citation"}""",
                ).expect(400)
            assertEquals("validation_failed", noCitation.text("code"))
        }

        @Test
        fun `a caller without market_holiday manage in the database gets a named 403`() {
            val viewer = seedUser("holiday-viewer")
            fixture.grantPlatformPermissionsExactly(viewer, VIEW)
            val token = platformToken(viewer, VIEW, MANAGE)

            val denied = createHoliday(token, CHRISTMAS).expect(403)
            assertEquals("Missing permission: market_holiday.manage.", denied.text("detail"))
            // The read still works for this holder: a 200 proves the view is not gated by the
            // mutation, so the 403 above is the manage check and not a blanket refusal.
            list(token, "market_code=KE&from=01-12-2098&to=31-12-2098")
        }

        @Test
        fun `a malformed market filter and a year outside 1 to 9999 are 400s`() {
            val operator = seedUser("holiday-filter")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)

            for (query in listOf("market_code=ke", "market_code=KEN", "market_code=")) {
                val refused = list(token, query, expected = 400)
                assertEquals("invalid_parameter", refused.text("code"))
            }
            // A `+` in a raw query string is read as a space, so the signed year is sent as a
            // request parameter, which carries the sign unchanged.
            val tooLate =
                mockMvc
                    .get(BASE) {
                        param("from", "01-01-+10000")
                        with(authentication(token))
                    }.expect(400)
            assertEquals("invalid_parameter", tooLate.text("code"))
            assertEquals(
                "The from parameter must fall in a year from 1 to 9999.",
                tooLate.text("detail"),
            )
            val yearZero = list(token, "to=01-01-0000", expected = 400)
            assertEquals(
                "The to parameter must fall in a year from 1 to 9999.",
                yearZero.text("detail"),
            )
        }

        @Test
        fun `a holiday outside years 1 to 9999 or an unknown market is a 422 and no row`() {
            val operator = seedUser("holiday-range")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)

            val tooLate =
                createHoliday(token, holidayBody("KE", "01-01-+10000", "Too Far")).expect(422)
            assertEquals(BusinessCalendarErrors.DATE_OUT_OF_RANGE, tooLate.text("code"))
            assertEquals(
                0,
                dsl.fetchCount(MARKET_PUBLIC_HOLIDAY, MARKET_PUBLIC_HOLIDAY.NAME.eq("Too Far")),
            )

            val unknownMarket =
                createHoliday(token, holidayBody("ZZ", "28-12-2098", "Zed")).expect(422)
            assertEquals("lifecycle.market_holiday_market_invalid", unknownMarket.text("code"))
        }

        @Test
        fun `a duplicate holiday is a 409 and a past date a 422`() {
            val operator = seedUser("holiday-conflict")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)
            createHoliday(token, holidayBody("TZ", "07-07-2098", "Saba Saba")).expect(201)

            val duplicate =
                createHoliday(
                    token,
                    holidayBody("TZ", "07-07-2098", "Again"),
                ).expect(409)
            assertEquals("lifecycle.market_holiday_exists", duplicate.text("code"))

            val past = createHoliday(token, holidayBody("TZ", "01-01-2020", "Past")).expect(422)
            assertEquals("lifecycle.market_holiday_date_not_future", past.text("code"))
        }

        @Test
        fun `a name, a citation and a rename are bounded by code points, a 422 past the limit`() {
            val operator = seedUser("holiday-bounds")
            fixture.grantPlatformSuperAdmin(operator)
            val token = platformToken(operator, VIEW, MANAGE)

            // 200 emoji are 400 UTF-16 units but 200 code points, the service's unit: accepted.
            val named = createHoliday(token, holidayBody("KE", "29-12-2098", emoji(200)))
            val id = named.expect(201).text("id")
            val tooLongName =
                createHoliday(token, holidayBody("KE", "30-12-2098", emoji(201))).expect(422)
            assertEquals(
                BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID,
                tooLongName.text("code"),
            )

            createHoliday(
                token,
                """{"market_code":"KE","holiday_date":"31-12-2098","name":"Year End",""" +
                    """"source_citation":"${emoji(500)}"}""",
            ).expect(201)
            val tooLongCitation =
                createHoliday(
                    token,
                    """{"market_code":"KE","holiday_date":"01-01-2099","name":"New Year",""" +
                        """"source_citation":"${emoji(501)}"}""",
                ).expect(422)
            assertEquals(
                BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID,
                tooLongCitation.text("code"),
            )

            assertEquals(
                emoji(200),
                rename(token, id, emoji(200)).expect(200).text("name"),
            )
            val tooLongRename = rename(token, id, emoji(201)).expect(422)
            assertEquals(
                BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID,
                tooLongRename.text("code"),
            )
        }

        private fun emoji(count: Int): String = "\uD83D\uDE00".repeat(count)

        private fun createHoliday(
            token: AppPrincipalAuthenticationToken,
            body: String,
            key: String = uuidV7().toString(),
        ): ResultActionsDsl =
            mockMvc.post(BASE) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key)
                json(body)
                with(authentication(token))
            }

        private fun rename(
            token: AppPrincipalAuthenticationToken,
            id: String,
            name: String,
        ): ResultActionsDsl =
            mockMvc.patch("$BASE/$id") {
                json("""{"name":"$name"}""")
                with(authentication(token))
            }

        private fun cancel(
            token: AppPrincipalAuthenticationToken,
            id: String,
        ): ResultActionsDsl =
            mockMvc.post("$BASE/$id/cancel") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                with(authentication(token))
            }

        private fun getOne(
            token: AppPrincipalAuthenticationToken,
            id: String,
        ): ResultActionsDsl =
            mockMvc.get("$BASE/$id") {
                with(authentication(token))
            }

        private fun list(
            token: AppPrincipalAuthenticationToken,
            query: String,
            expected: Int = 200,
        ): JsonNode =
            mockMvc
                .get("$BASE?$query") {
                    with(authentication(token))
                }.expect(expected)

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

        private fun MockHttpServletRequestDsl.json(body: String) {
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

        private fun holidayBody(
            market: String,
            date: String,
            name: String,
        ) = """{"market_code":"$market","holiday_date":"$date","name":"$name",""" +
            """"source_citation":"Act"}"""

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@market-holidays.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private fun platformToken(
            userId: UUID,
            vararg permissions: String,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "user-$userId",
                organisationId = PlatformOrganisation.ID,
                membershipId = uuidV7(),
                email = "user@market-holidays.test",
                fullName = "Market Holiday User",
                permissions = permissions.toSet(),
            ),
        )

        private companion object {
            const val VIEW = "business_calendar.view"
            const val MANAGE = "market_holiday.manage"
            const val BASE = ApiPaths.PLATFORM_MARKET_HOLIDAYS
            const val CHRISTMAS =
                """{"market_code":"KE","holiday_date":"25-12-2098","name":"Christmas Day",""" +
                    """"source_citation":"Public Holidays Act (Cap. 110)"}"""
        }
    }

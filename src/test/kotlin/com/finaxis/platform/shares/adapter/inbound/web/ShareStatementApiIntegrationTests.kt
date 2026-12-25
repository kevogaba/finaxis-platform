package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqGeneralLedgerPositionStatements
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The statement of a share account over the API (#439): who reads it, and how it is walked. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareStatementApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val ledger: JooqGeneralLedgerPositionStatements,
        private val database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)

        @Test
        fun `a statement carries its balance from page to page and agrees with the ledger`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            fixture.paidSince(member, society.tenant.today.minusDays(1))
            listOf("20", "30.50", "40").forEach { fixture.contribute(society, member, it) }
            val reader = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW)
            val today = society.tenant.today

            val first = society.states(reader, member, today, "&size=2").expect(200)
            assertEquals("M-0001-ORD", first.text("account_number"))
            assertEquals("1000.00", first.text("opening_balance"))
            assertEquals(listOf("20.00", "30.50"), first.lines("amount"))
            assertEquals(listOf("1020.00", "1050.50"), first.lines("balance"))
            assertEquals(listOf("CONTRIBUTION"), first.lines("movement_type").distinct())
            val second =
                society.states(reader, member, today, "&size=2", first.cursor()).expect(200)
            assertEquals("1050.50", second.text("opening_balance"))
            assertEquals(listOf("40.00"), second.lines("amount"))
            assertEquals("1090.50", second.text("closing_balance"))
            assertTrue(second.path("next_cursor").let { it.isNull || it.isMissingNode })

            val inLedger =
                ledger.openingBalanceAt(
                    SubledgerPosition(
                        society.id,
                        "shares",
                        ControlSubledgerKind.SHARE_CAPITAL,
                        "M-0001-ORD",
                    ),
                    society.branch,
                    today,
                )
            assertEquals(0, BigDecimal("-1090.50").compareTo(inLedger))
        }

        @Test
        fun `only who sees the account sees its statement`() {
            val society = fixture.society()
            val two = fixture.branch(society.id, "TWO")
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            val today = society.tenant.today
            val here =
                fixture.officer(
                    society.id,
                    SharePermissions.ACCOUNT_VIEW,
                    branch = society.branch,
                )
            val there = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW, branch = two)

            assertEquals(
                1,
                society
                    .states(here, member, today)
                    .expect(200)
                    .lines("amount")
                    .size,
            )
            society.states(there, member, today).refused(403, "forbidden")
            society.states(fixture.products.outsider(), member, today).refused(403, "forbidden")
            val other = fixture.society()
            val stranger = fixture.officer(other.id, SharePermissions.ACCOUNT_VIEW)
            other.states(stranger, member, today).refused(404, "resource_not_found")
        }

        @Test
        fun `a cursor resumes its own walk only, and not one the ledger has outrun`() {
            val society = fixture.society()
            val (member, neighbour) =
                listOf("M-0001", "M-0002").map { number ->
                    fixture.member(society, number).also { member ->
                        repeat(2) { fixture.contribute(society, member, "1000") }
                    }
                }
            val today = society.tenant.today
            val (reader, colleague) =
                List(2) { fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW) }
            val cursor = society.states(reader, member, today, "&size=1").expect(200).cursor()

            society.states(colleague, member, today, "&size=1", cursor).refused(422, INVALID)
            society.states(reader, neighbour, today, "&size=1", cursor).refused(422, INVALID)
            society.states(reader, member, today, "&size=1", "x$cursor").refused(422, INVALID)
            society.states(reader, member, today, "&size=1", cursor).expect(200)

            // A payment then recorded for the day before is behind what the walk has read.
            fixture.contribute(society, member, "5", "late")
            backdate("late", today.minusDays(1))
            val window = "from=${today.minusDays(3).query()}&to=${today.query()}"
            val walked = society.answer(reader, member, "$window&size=2").expect(200).cursor()
            fixture.contribute(society, member, "6", "later")
            backdate("later", today.minusDays(2))
            society
                .answer(reader, member, "$window&size=2&cursor=$walked")
                .refused(422, "accounting.statement_cursor_stale")
        }

        @Test
        fun `a window or a page out of bounds is refused`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            val reader = fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW)

            fun asked(query: String) = society.answer(reader, member, query)
            asked("from=01-01-2093&to=01-01-2094").expect(200)
            asked("from=01-01-2093&to=02-01-2094").refused(422, WINDOW)
            asked("from=02-01-2093&to=01-01-2093").refused(422, WINDOW)
            listOf("2093-01-01", "31-02-2093", "01-01-0001", "").forEach {
                asked("from=$it&to=01-01-2093").refused(400, "invalid_parameter")
            }
            listOf(0, 101).forEach {
                asked("from=01-01-2093&to=01-01-2093&size=$it")
                    .refused(400, "invalid_parameter")
            }
        }

        private fun backdate(
            reference: String,
            date: LocalDate,
        ) {
            database.ownerDsl
                .update(SHARE_MOVEMENT)
                .set(SHARE_MOVEMENT.VALUE_DATE, date)
                .where(SHARE_MOVEMENT.SOURCE_REFERENCE.eq(reference))
                .execute()
        }

        private fun Society.states(
            by: UUID,
            member: UUID,
            day: LocalDate,
            more: String = "",
            cursor: String? = null,
        ): Answer =
            answer(
                by,
                member,
                "from=${day.query()}&to=${day.query()}$more" +
                    cursor?.let { "&cursor=$it" }.orEmpty(),
            )

        private fun Society.answer(
            by: UUID,
            member: UUID,
            query: String,
        ): Answer {
            val account =
                dsl
                    .select(SHARE_ACCOUNT.ID)
                    .from(SHARE_ACCOUNT)
                    .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
                    .fetchSingle()
                    .value1()
            val response =
                mockMvc
                    .get("${ApiPaths.SHARE_ACCOUNTS}/$account/statement?$query") {
                        with(authentication(token(by)))
                    }.andReturn()
                    .response
            return Answer(response.status, response.contentAsString)
        }

        private fun LocalDate.query(): String = format(ApiDateFormats.DATE)

        private data class Answer(
            val status: Int,
            val body: String,
        )

        private fun Answer.expect(expected: Int): JsonNode {
            assertEquals(expected, status, body)
            return apiJsonCodec.mapper.readTree(body)
        }

        private fun Answer.refused(
            status: Int,
            code: String,
        ) = assertEquals(code, expect(status).text("code"))

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.lines(field: String): List<String> =
            required("items").values().map { it.text(field) }

        private fun JsonNode.cursor(): String =
            assertNotNull(path("next_cursor").takeIf { it.isString }).asString()

        private fun Society.token(user: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions = setOf(SharePermissions.ACCOUNT_VIEW),
                ),
            )

        private companion object {
            const val INVALID = "accounting.statement_cursor_invalid"
            const val WINDOW = "accounting.statement_window_invalid"
        }
    }

package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqGeneralLedgerPositionStatements
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiDateFormats
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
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

/**
 * The statements of deposits over the API (#594): one account of each family, all that a member
 * holds with the families apart, and who reads which.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositStatementApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val ledger: JooqGeneralLedgerPositionStatements,
        private val database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        @Test
        fun `a statement carries its balance from page to page and agrees with the ledger`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val today = society.today
            fixture.contribute(society, member, "1000", "first")
            backdate("first", today.minusDays(1))
            listOf("20", "30.50", "40").forEach { fixture.contribute(society, member, it) }
            val path = "$BOSA/${accountOf(member)}/statement?${window(today, today)}&size=2"
            val reader = fixture.officer(society.id, BOSA_VIEW)

            val first = society.get(reader, path).expect(200)
            assertEquals("D-M-0001-DEP", first.text("account_number"))
            assertEquals("1000.00", first.text("opening_balance"))
            assertEquals(listOf("20.00", "30.50"), first.lines("amount"))
            assertEquals(listOf("1020.00", "1050.50"), first.lines("balance"))
            assertEquals(listOf("CREDIT"), first.lines("movement_type").distinct())
            assertEquals("0.00", first.text("held_amount"))
            assertEquals("0.00", first.text("accrued_interest"))
            val second = society.get(reader, "$path&cursor=${first.cursor()}").expect(200)
            assertEquals("1050.50", second.text("opening_balance"))
            assertEquals(listOf("40.00"), second.lines("amount"))
            assertEquals("1090.50", second.text("closing_balance"))
            assertTrue(second.absent("next_cursor"))

            val inLedger =
                ledger.openingBalanceAt(
                    SubledgerPosition(
                        society.id,
                        "deposits",
                        ControlSubledgerKind.MEMBER_DEPOSITS,
                        "D-M-0001-DEP",
                    ),
                    society.branch,
                    today,
                )
            assertEquals(0, BigDecimal("-1090.50").compareTo(inLedger))
        }

        @Test
        fun `only who sees the account sees its statement, by its own family's route`() {
            val society = fixture.society()
            val two = fixture.branch(society.id, "TWO")
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            val account = accountOf(member)
            val query = window(society.today, society.today)
            val path = "$BOSA/$account/statement?$query"
            val here = fixture.officer(society.id, BOSA_VIEW, branch = society.branch)
            val there = fixture.officer(society.id, BOSA_VIEW, branch = two)
            val both = fixture.officer(society.id, BOSA_VIEW, SAVINGS_VIEW)

            assertEquals(listOf("1000.00"), society.get(here, path).expect(200).lines("amount"))
            society.get(there, path).refused(403, "forbidden")
            society.get(fixture.officer(society.id, SAVINGS_VIEW), path).refused(403, "forbidden")
            society
                .get(both, "$SAVINGS/$account/statement?$query")
                .refused(404, "resource_not_found")
            val other = fixture.society()
            val stranger = fixture.officer(other.id, BOSA_VIEW)
            other.get(stranger, path).refused(404, "resource_not_found")
        }

        @Test
        fun `a cursor resumes its own walk only, and not one the ledger has outrun`() {
            val society = fixture.society()
            val accounts =
                listOf("M-0001", "M-0002").map { number ->
                    val member = fixture.member(society, number)
                    val savings = fixture.openSavings(society, member)
                    repeat(3) {
                        val into = CreditTarget.Account(savings)
                        fixture.credit(society, member, into, "100", "$savings-$it")
                    }
                    savings
                }
            val (mine, neighbour) = accounts
            val today = society.today
            val (reader, colleague) = List(2) { fixture.officer(society.id, SAVINGS_VIEW) }

            fun page(
                by: UUID,
                account: UUID,
                cursor: String? = null,
            ) = society.get(
                by,
                "$SAVINGS/$account/statement?${window(today.minusDays(3), today)}&size=1" +
                    cursor?.let { "&cursor=$it" }.orEmpty(),
            )
            val cursor = page(reader, mine).expect(200).cursor()

            page(colleague, mine, cursor).refused(422, INVALID)
            page(reader, neighbour, cursor).refused(422, INVALID)
            page(reader, mine, "x$cursor").refused(422, INVALID)
            val walked = page(reader, mine, cursor).expect(200).cursor()

            backdate("$mine-2", today.minusDays(2))
            page(reader, mine, walked).refused(422, "accounting.statement_cursor_stale")
        }

        @Test
        fun `a window or a page out of bounds is refused`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000")
            val reader = fixture.officer(society.id, BOSA_VIEW)
            val account = accountOf(member)

            listOf("$BOSA/$account/statement", "$MEMBERS/$member").forEach { path ->
                fun asked(query: String) = society.get(reader, "$path?$query")
                asked("from=01-01-2093&to=01-01-2094").expect(200)
                asked("from=02-01-2093&to=01-01-2093").refused(422, WINDOW)
                listOf("2093-01-01", "31-02-2093", "01-01-0001", "").forEach {
                    asked("from=$it&to=01-01-2093").refused(400, "invalid_parameter")
                }
                listOf(0, 101).forEach {
                    asked("from=01-01-2093&to=01-01-2093&size=$it")
                        .refused(400, "invalid_parameter")
                }
            }
            society
                .get(reader, "$BOSA/$account/statement?from=01-01-2093&to=02-01-2094")
                .refused(422, WINDOW)
        }

        @Test
        fun `a member's statement keeps the two families apart`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val today = society.today
            fixture.contribute(society, member, "1000", "before")
            backdate("before", today.minusDays(1))
            fixture.contribute(society, member, "250")
            val savings = fixture.openSavings(society, member)
            val empty = fixture.openSavings(society, member)
            fixture.credit(society, member, CreditTarget.Account(savings), "75.25")
            fixture.contribute(society, fixture.member(society, "M-0002"), "9")
            val path = "$MEMBERS/$member?${window(today, today)}"

            val all =
                society
                    .get(fixture.officer(society.id, BOSA_VIEW, SAVINGS_VIEW), path)
                    .expect(200)

            assertEquals("$member", all.text("member_id"))
            val bosa = all.required("bosa")
            assertEquals(listOf("D-M-0001-DEP"), bosa.lines("account_number"))
            assertEquals(listOf("1000.00"), bosa.lines("opening_balance"))
            assertEquals(listOf("1250.00"), bosa.lines("closing_balance"))
            assertEquals(listOf("MEMBER_DEPOSIT"), bosa.lines("product_type"))
            val fosa = all.required("savings")
            assertEquals(listOf("$savings", "$empty"), fosa.lines("deposit_account_id"))
            assertEquals(listOf("0.00", "0.00"), fosa.lines("opening_balance"))
            assertEquals(listOf("75.25", "0.00"), fosa.lines("closing_balance"))

            val teller = fixture.officer(society.id, SAVINGS_VIEW)
            val seen = society.get(teller, path).expect(200)
            assertTrue(seen.absent("bosa"), "savings staff see nothing of the deposits")
            assertEquals(2, seen.required("savings").lines("status").size)
            val clerk = fixture.officer(society.id, BOSA_VIEW)
            assertTrue(society.get(clerk, path).expect(200).absent("savings"))
        }

        @Test
        fun `a member's statement is of the branches the caller sees`() {
            val society = fixture.society()
            val two = fixture.branch(society.id, "TWO")
            val member = fixture.member(society, "M-0001")
            fixture.open(society, member, BosaPolicy, society.bosa)
            val none = fixture.member(society, "M-0002")
            val all = fixture.officer(society.id, BOSA_VIEW)
            val there = fixture.officer(society.id, BOSA_VIEW, branch = two)
            val here = fixture.officer(society.id, BOSA_VIEW, branch = society.branch)
            val day = window(society.today, society.today)

            assertEquals(
                0,
                society
                    .get(all, "$MEMBERS/$none?$day")
                    .expect(200)
                    .required("bosa")
                    .lines("status")
                    .size,
            )
            society.get(here, "$MEMBERS/$member?$day").expect(200)
            society.get(there, "$MEMBERS/$member?$day").refused(403, "forbidden")
            society.get(there, "$MEMBERS/${uuidV7()}?$day").refused(403, "forbidden")
            society.get(all, "$MEMBERS/${uuidV7()}?$day").refused(404, "resource_not_found")
            society
                .get(fixture.products.outsider(), "$MEMBERS/$member?$day")
                .refused(403, "forbidden")
            val other = fixture.society()
            other
                .get(fixture.officer(other.id, BOSA_VIEW), "$MEMBERS/$member?$day")
                .refused(404, "resource_not_found")
        }

        private fun accountOf(member: UUID): UUID =
            dsl.fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.MEMBER_ID.eq(member)).id!!

        private fun backdate(
            reference: String,
            date: LocalDate,
        ) {
            database.ownerDsl
                .update(DEPOSIT_MOVEMENT)
                .set(DEPOSIT_MOVEMENT.VALUE_DATE, date)
                .where(DEPOSIT_MOVEMENT.SOURCE_REFERENCE.eq(reference))
                .execute()
        }

        private fun window(
            from: LocalDate,
            to: LocalDate,
        ) = "from=${from.format(ApiDateFormats.DATE)}&to=${to.format(ApiDateFormats.DATE)}"

        private fun Society.get(
            by: UUID,
            path: String,
        ): Answer {
            val response =
                mockMvc.get(path) { with(authentication(token(by))) }.andReturn().response
            return Answer(response.status, response.contentAsString)
        }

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

        private fun JsonNode.absent(field: String): Boolean =
            path(field).let { it.isNull || it.isMissingNode }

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
                    email = "$user@deposits.test",
                    fullName = "Deposit reader",
                    permissions = setOf(BOSA_VIEW, SAVINGS_VIEW),
                ),
            )

        private companion object {
            const val BOSA = ApiPaths.BOSA_ACCOUNTS
            const val SAVINGS = ApiPaths.SAVINGS_ACCOUNTS
            const val MEMBERS = ApiPaths.MEMBER_DEPOSIT_STATEMENTS
            const val BOSA_VIEW = DepositPermissions.BOSA_DEPOSIT_VIEW
            const val SAVINGS_VIEW = DepositPermissions.SAVINGS_VIEW
            const val INVALID = "accounting.statement_cursor_invalid"
            const val WINDOW = "accounting.statement_window_invalid"
        }
    }

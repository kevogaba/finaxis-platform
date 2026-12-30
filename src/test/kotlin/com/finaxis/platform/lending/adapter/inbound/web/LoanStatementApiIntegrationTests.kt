package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanOpeningBooks
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.repayment.LoanObligations
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The statement of a loan's principal over the API (#618, ADR 0069 N17). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanStatementApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val obligations: LoanObligations,
        private val context: ApplicationContext,
        database: IsolatedPostgresDatabase,
    ) {
        private val fixture = LoanAccountFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.LOAN_VIEW))

        @Test
        fun `a statement carries what is owed from page to page`() {
            val at = Setting()
            listOf("1000", "500").forEach { at.repay(it) }
            val day = at.office.tenant.today
            val path = at.path("from=${day.asApiDate()}&to=${day.asApiDate()}&size=2")

            val first = api.get(at.society, at.reader, path).expect(200)

            assertEquals(at.loan.loanNumber, first.text("loan_number"))
            assertEquals("0.00", first.text("opening_balance"))
            assertEquals(listOf("12000.00", "-1000.00"), first.lines("amount"))
            assertEquals(listOf("12000.00", "11000.00"), first.lines("balance"))
            assertEquals(listOf("DISBURSEMENT", "REPAYMENT"), first.lines("movement_type"))
            val cursor = first.text("next_cursor")
            val second = api.get(at.society, at.reader, "$path&cursor=$cursor").expect(200)
            assertEquals("11000.00", second.text("opening_balance"))
            assertEquals(listOf("-500.00"), second.lines("amount"))
            assertEquals("10500.00", second.text("closing_balance"))
            assertTrue(second["next_cursor"]?.isNull != false)

            val colleague = at.officer()
            api
                .get(at.society, colleague, "$path&cursor=$cursor")
                .refused(422, "accounting.statement_cursor_invalid")
        }

        @Test
        fun `only who sees the loan sees its statement`() {
            val at = Setting()
            val day =
                at.office.tenant.today
                    .asApiDate()
            val path = at.path("from=$day&to=$day")
            val elsewhere = fixture.office()
            val stranger =
                fixture.lending.officer(elsewhere.tenant.id, LendingPermissions.LOAN_VIEW)

            api
                .get(elsewhere.tenant.id, stranger, path)
                .refused(404, "resource_not_found")
            val officer =
                fixture.lending.officer(at.society, LendingPermissions.POLICY_VIEW)
            api.get(at.society, officer, path).refused(403, "forbidden")
        }

        @Test
        fun `a window or a page out of bounds is refused`() {
            val at = Setting()

            fun asked(query: String) = api.get(at.society, at.reader, at.path(query))
            asked("from=01-01-2093&to=01-01-2094").expect(200)
            listOf("from=02-01-2093&to=01-01-2093", "from=01-01-2093&to=02-01-2094").forEach {
                asked(it).refused(422, "accounting.statement_window_invalid")
            }
            listOf("from=2093-01-01&to=01-01-2093", "from=01-01-2093&to=01-01-2093&size=101")
                .forEach { asked(it).refused(400, "invalid_parameter") }
        }

        @Test
        fun `a loan that was brought in wrongly has no statement`() {
            val books = LoanOpeningBooks(fixture, context, dsl)
            val society = books.at.tenant.id
            val batch = books.posted(books.late(fixture.lending.member(books.at.tenant)))
            val loan = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ORGANISATION_ID.eq(society))
            val reader = fixture.lending.officer(society, LendingPermissions.LOAN_VIEW)
            val day = LoanOpeningBooks.OPENING_DATE.asApiDate()
            val path = "${ApiPaths.LOANS}/${loan.id}/statement?from=$day&to=$day"
            val opened = api.get(society, reader, path).expect(200)
            assertEquals(listOf("OPENING"), opened.lines("movement_type"))
            assertEquals("8000.00", opened.text("closing_balance"))

            books.reverse(batch)

            api.get(society, reader, path).refused(409, "lending.loan_cancelled")
        }

        private fun JsonNode.lines(field: String): List<String> = items().map { it.text(field) }

        /** A society with one loan of 12,000, paid out today. */
        private inner class Setting {
            val office = fixture.office()
            val society: UUID = office.tenant.id
            private val member = fixture.lending.member(office.tenant)
            val loan: LoanAccount = fixture.paidOut(office, member)
            val reader = officer()

            fun officer(): UUID = fixture.lending.officer(society, LendingPermissions.LOAN_VIEW)

            fun path(query: String) = "${ApiPaths.LOANS}/${loan.id}/statement?$query"

            fun repay(amount: String) =
                fixture.posting(office) {
                    obligations.apply(
                        ObligationPayment(
                            society,
                            office.captor,
                            member,
                            "${loan.id}",
                            BigDecimal(amount),
                            "receipt-$amount",
                        ),
                    )
                }
        }
    }

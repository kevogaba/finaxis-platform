package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanOpeningBooks
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanOpeningCsv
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/loan-openings` (#618, ADR 0069 N17): who states the loans that ran
 * in the old books, who reads them and what is refused. What the approval then does is
 * `LoanOpeningIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanOpeningApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
        database: IsolatedPostgresDatabase,
    ) {
        private val fixture = LoanAccountFixture(context, dsl, database)
        private val api =
            LendingApi(
                mockMvc,
                codec,
                setOf(
                    AccountingPermissions.OPENING_BALANCE_VIEW,
                    AccountingPermissions.OPENING_BALANCE_PREPARE,
                ),
            )

        @Test
        fun `a society states its old loans, reads them back and takes one out`() {
            val at = Setting()

            val totals = at.state(at.maker, at.line()).expect(200)

            val total = totals.required("totals").values().single()
            assertEquals(
                listOf("8000.00", "70.00", "35.00", "KES", "${at.books.at.tenant.branch}"),
                listOf(
                    "principal",
                    "accrued_interest",
                    "fees_and_penalties",
                    "currency_code",
                    "branch_id",
                ).map { total.text(it) },
            )
            assertEquals(1, total.required("loans").asInt())
            assertEquals(totals, at.read(at.reader, "totals").expect(200))
            val line =
                at
                    .read(at.reader, "lines")
                    .expect(200)
                    .items()
                    .single()
            assertEquals(
                listOf("OLD-1", "30-11-2092", "30-04-2093", "30-06-2093", "12", "1000.00", "0.00"),
                listOf(
                    "old_loan_number",
                    "paid_out_on",
                    "overdue_since",
                    "next_due_on",
                    "annual_rate",
                    "principal_overdue",
                    "pledged_amount",
                ).map { line.text(it) },
            )
            assertTrue(line.required("loan_id").isNull)

            val left = at.state(at.maker, at.line("principal" to "0")).expect(200)
            assertEquals(0, left.required("totals").size())
        }

        @Test
        fun `each statement leaves one audit row with a count and nothing of the member's`() {
            val at = Setting()

            at
                .state(
                    at.maker,
                    at.line("old_loan_number" to "OLD-SECRET", "principal" to "7654.32"),
                ).expect(200)

            val audit =
                dsl.fetchSingle(
                    AUDIT_EVENT,
                    AUDIT_EVENT.ORGANISATION_ID.eq(at.society),
                    AUDIT_EVENT.ACTION.eq("loan_opening.state"),
                )
            assertEquals("HIGH", audit.severity)
            listOf("7654.32", "OLD-SECRET").forEach { assertFalse(it in audit.toString(), it) }
        }

        @Test
        fun `only the maker of the batch states, and only a reader of openings reads`() {
            val at = Setting()
            val stranger = at.officer(LendingPermissions.LOAN_VIEW)
            val other = Setting()

            at.state(at.books.checker, at.line()).expect(403)
            at.state(at.reader, at.line()).expect(403)
            other.state(other.maker, other.line(), batch = at.batch).expect(404)
            listOf("lines", "totals").forEach {
                at.read(stranger, it).expect(403)
                other.read(other.maker, it, batch = at.batch).expect(404)
            }
            assertEquals(
                0,
                at
                    .read(at.maker, "lines")
                    .expect(200)
                    .items()
                    .size,
            )
        }

        @Test
        fun `a malformed statement is refused, and a line at fault is named`() {
            val at = Setting()
            val good = at.line()

            at.state(at.maker).expect(400)
            at.state(at.maker, *Array(501) { good }).expect(400)
            listOf("principal" to "-1", "old_loan_number" to " 1", "instalments_left" to 601)
                .forEach { at.state(at.maker, good + it).expect(400) }
            at.state(at.maker, good - "annual_rate").expect(400)
            listOf(
                "lending.opening_number_repeated" to good,
                "lending.opening_member_not_eligible" to
                    at.line("old_loan_number" to "OLD-2", "member_id" to uuidV7()),
                "lending.opening_member_not_eligible" to
                    at.line("old_loan_number" to "OLD-2", "member_id" to Setting().member),
                "lending.opening_product_unknown" to
                    at.line("old_loan_number" to "OLD-2", "loan_product_id" to uuidV7()),
            ).forEach { (code, bad) ->
                val refused = at.state(at.maker, good, bad).expect(422)
                assertEquals(code, refused.text("code"))
                val violation = refused.required("violations").values().single()
                assertEquals("lines[1]", violation.text("field"))
            }
        }

        @Test
        fun `only the maker of the batch loads a file, checked first`() {
            val at = Setting()
            val other = Setting()
            val row = "${at.memberNumber},${at.product},OLD-1,30-11-2092,5000,3000"
            val csv = "${LoanOpeningCsv.HEADER}\n$row,,,,,,,12,3,30-06-2093,,"

            at.import(at.books.checker, csv).expect(403)
            at.import(at.reader, csv).expect(403)
            other.import(other.maker, csv, batch = at.batch).expect(404)
            at.import(at.maker, "").expect(400)

            val checked = at.import(at.maker, csv, checkOnly = true).expect(200)
            assertFalse(checked.required("loaded").asBoolean())
            assertEquals(0, checked.required("totals").size())
            assertEquals(
                0,
                at
                    .read(at.maker, "lines")
                    .expect(200)
                    .items()
                    .size,
            )

            val loaded = at.import(at.maker, csv).expect(200)
            assertTrue(loaded.required("loaded").asBoolean())
            assertEquals(checked.required("file_totals"), loaded.required("totals"))
            assertEquals(
                1,
                at
                    .read(at.maker, "lines")
                    .expect(200)
                    .items()
                    .size,
            )

            val refused = at.import(at.maker, csv.replace(at.memberNumber, "NOBODY")).expect(200)
            assertEquals(1, refused.required("problem_count").asInt())
            val problem = refused.required("problems").values().single()
            assertEquals(
                2 to "member_unknown",
                problem.required("row").asInt() to problem.text("code"),
            )
        }

        /** One society with a draft batch, its people and a member. */
        private inner class Setting {
            val books = LoanOpeningBooks(fixture, context, dsl)
            val society: UUID = books.at.tenant.id
            val batch = books.draft()
            val maker = books.maker
            val reader = officer(AccountingPermissions.OPENING_BALANCE_VIEW)
            val memberNumber = "M-7001"
            val member = fixture.lending.member(books.at.tenant, memberNumber)
            val product: String =
                dsl.fetchSingle(LOAN_PRODUCT, LOAN_PRODUCT.ID.eq(books.at.product)).code!!

            fun officer(permission: String) = fixture.lending.officer(society, permission)

            fun state(
                by: UUID,
                vararg lines: Map<String, Any?>,
                batch: UUID = this.batch,
            ) = api.put(society, by, "$PATH/$batch/lines", mapOf("lines" to lines.toList()))

            fun read(
                by: UUID,
                what: String,
                batch: UUID = this.batch,
            ) = api.get(society, by, "$PATH/$batch/$what")

            fun import(
                by: UUID,
                csv: String,
                checkOnly: Boolean = false,
                batch: UUID = this.batch,
            ) = api.post(
                society,
                by,
                "$PATH/$batch/import",
                mapOf("csv" to csv, "check_only" to checkOnly),
            )

            /** The loan of [LoanOpeningBooks.late], with what a test [changed]. */
            fun line(vararg changed: Pair<String, Any?>): Map<String, Any?> =
                mapOf(
                    "member_id" to member,
                    "loan_product_id" to books.at.product,
                    "old_loan_number" to "OLD-1",
                    "paid_out_on" to "30-11-2092",
                    "original_principal" to "12000",
                    "principal" to "8000",
                    "accrued_interest" to "70",
                    "fees" to "25",
                    "penalties" to "10",
                    "principal_overdue" to "1000",
                    "interest_overdue" to "40",
                    "overdue_since" to "30-04-2093",
                    "annual_rate" to "12",
                    "instalments_left" to 7,
                    "next_due_on" to "30-06-2093",
                ) + changed
        }

        private companion object {
            const val PATH = ApiPaths.LOAN_OPENINGS
        }
    }

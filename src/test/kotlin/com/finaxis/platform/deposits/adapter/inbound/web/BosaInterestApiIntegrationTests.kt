package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DeclaredInterestFixture
import com.finaxis.platform.deposits.DeclaredInterestFixture.Books
import com.finaxis.platform.deposits.application.declaration.InterestComputation
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Declared interest through the routes (#593, ADR 0068 N6, N13): one person declares, another
 * decides, nobody is paid before the general meeting's minute, and the reads show what it came to.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList") // What the tests drive.
class BosaInterestApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val computation: InterestComputation,
        private val keys: TenantDataKeyService,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DeclaredInterestFixture(context, dsl, database)

        /** A society whose year is over, with one member who had 10,000 in deposits. */
        private inner class Setting(
            interestTax: String? = "15",
        ) {
            val books = fixture.books(interestTax)
            val year = fixture.yearOf(books.society)
            val maker = token(books, books.preparer, DepositPermissions.BOSA_INTEREST_PREPARE)
            val checker = token(books, books.approver, DepositPermissions.BOSA_INTEREST_APPROVE)

            init {
                val member = fixture.deposits.member(books.society, "M-0001")
                fixture.deposits.contribute(books.society, member, "10000")
                fixture.endYear(books.society)
            }

            fun declare(
                rate: String = "10",
                year: UUID = this.year,
                product: UUID = books.society.bosa,
                by: AppPrincipalAuthenticationToken = maker,
            ) = send(
                by,
                PATH,
                mapOf(
                    "bosa_product_id" to product,
                    "fiscal_year_id" to year,
                    "rate_percent" to rate,
                ),
            )

            /** Declares and works out the shares; answers the path of the declaration. */
            fun computed(by: AppPrincipalAuthenticationToken = maker): String {
                val id = declare(by = by).expect(201).id()
                computation.compute(books.id, id)
                return "$PATH/$id"
            }

            fun posted(): String =
                computed().also {
                    send(checker, "$it/approve").expect(200)
                    fixture.post(books, UUID.fromString(it.substringAfterLast('/')))
                }
        }

        @Test
        fun `interest is declared, approved, evidenced, paid and read`() {
            val at = Setting()
            // The minute is sealed under the tenant's own key, which its approval creates.
            keys.createInitialKey(at.books.id, SystemActor.ID)
            val path = at.computed()
            val read = get(at.checker, path).expect(200)
            assertEquals(
                listOf("YEAR", "PENDING", "10", "YEAR_END_BALANCE", "EXPENSE", "1000.00"),
                listOf(
                    "kind",
                    "status",
                    "rate_percent",
                    "basis",
                    "interest_source",
                    "total_gross",
                ).map { read.text(it) },
            )
            assertEquals("31-12-2093", read.text("year_end_date"))
            // The tax and what members get are told before the decision, at today's rate.
            assertEquals(EXPECTED, expected(at, path))
            assertEquals(
                "0.00",
                get(at.checker, "$path/totals").expect(200).text("withholding_tax_amount"),
            )
            refused(409, "deposits.interest_not_posted") { send(at.checker, "$path/pay") }
            assertEquals("APPROVED", send(at.checker, "$path/approve").expect(200).text("status"))
            fixture.post(at.books, read.id())
            refused(409, "deposits.interest_minute_required") { send(at.checker, "$path/pay") }

            attach(at.maker, path).expect(200)
            val file = get(at.checker, "$path/meeting-minute").andReturn().response
            assertContentEquals(PDF, file.contentAsByteArray)
            assertEquals("PAYING", send(at.checker, "$path/pay").expect(200).text("status"))
            refused(409, "deposits.interest_minute_fixed") { attach(at.maker, path) }
            assertEquals("1000.00", get(at.maker, "$path/totals").expect(200).text("owed_amount"))
            fixture.runPayment(at.books, read.id())

            val totals = get(at.checker, "$path/totals").expect(200)
            assertEquals(
                listOf("PAID", "1000.00", "150.00", "850.00", "0.00"),
                listOf(
                    "status",
                    "gross_amount",
                    "withholding_tax_amount",
                    "paid_amount",
                    "owed_amount",
                ).map { totals.text(it) },
            )
            assertEquals(EXPECTED, expected(at, path))
            val share = items(at.checker, "$path/allocations").single()
            assertEquals("DEPOSITS", share.text("paid_route"))
            assertEquals("850.00", share.text("net_amount"))
            assertEquals(emptyList(), items(at.checker, "$path/allocations?owed=true"))
            assertEquals(1, items(at.checker, "$PATH?status=PAID").size)
            assertEquals(emptyList(), items(at.checker, "$PATH?bosa_product_id=${uuidV7()}"))
        }

        @Test
        fun `a declaration states a rate, a year and a product that can be used`() {
            val at = Setting()

            refused(422, "deposits.interest_rate_invalid") { at.declare("100.01") }
            refused(422, "deposits.interest_rate_invalid") { at.declare("1.00001") }
            at.declare("-1").expect(400)
            val stranger = Setting()
            listOf(uuidV7(), stranger.year).forEach {
                refused(422, "deposits.interest_year_invalid") { at.declare(year = it) }
            }
            listOf(at.books.society.savings, stranger.books.society.bosa).forEach {
                refused(422, "deposits.product_unknown") { at.declare(product = it) }
            }
            refused(422, "deposits.interest_appropriation_invalid") {
                send(
                    at.maker,
                    PATH,
                    mapOf(
                        "bosa_product_id" to at.books.society.bosa,
                        "fiscal_year_id" to at.year,
                        "rate_percent" to "5",
                        "appropriation_id" to uuidV7(),
                    ),
                )
            }
            at.declare().expect(201)
            refused(409, "deposits.interest_already_declared") { at.declare("9") }
        }

        @Test
        fun `only the person who declared withdraws, and another one rejects`() {
            val at = Setting()
            val path = at.computed()

            refused(403, "deposits.interest_self_decision", sendAs(at, path, "approve"))
            refused(403, "deposits.interest_not_declarer", sendAs(at, path, "withdraw"))
            refused(422, "deposits.reason_required") {
                send(at.checker, "$path/reject", mapOf("reason" to " "))
            }
            val rejected =
                send(at.checker, "$path/reject", mapOf("reason" to REASON)).expect(200)
            assertFalse(REASON in rejected.toString(), "a stored answer holds no typed text")
            assertEquals(REASON, get(at.checker, path).expect(200).text("decision_reason"))
            refused(409, "deposits.interest_not_pending") { send(at.checker, "$path/approve") }

            val again = at.computed()
            send(at.maker, "$again/withdraw").expect(200)
            at.declare().expect(201)
            val denied =
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.books.id))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .and(AUDIT_EVENT.ACTION.startsWith("deposit_interest_declaration."))
                    .orderBy(AUDIT_EVENT.EVENT_TIME)
                    .fetch(AUDIT_EVENT.ACTION)
            assertEquals(
                listOf(
                    DepositAuditActions.DECLARATION_APPROVE,
                    DepositAuditActions.DECLARATION_WITHDRAW,
                ),
                denied,
            )
        }

        @Test
        fun `a society may let the person who declared approve`() {
            val at = Setting()
            val both =
                token(
                    at.books,
                    fixture.deposits.officer(at.books.id, *BOTH),
                    *BOTH,
                )
            val path = at.computed(both)
            refused(403, "deposits.interest_self_decision") { send(both, "$path/approve") }

            fixture.deposits.products.switchSecondPerson(
                at.books.society.tenant,
                false,
                "require_maker_checker_for_deposit_interest",
            )
            send(both, "$path/approve").expect(200)

            assertTrue(get(both, path).expect(200).required("self_approved").asBoolean())
            val audits =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.books.id))
                    .fetch { "${it.severity} ${it.metadataJsonb}" }
            assertContains(audits.single { "selfApproved" in it }, "HIGH")
        }

        @Test
        fun `nobody is paid while the pack states no tax`() {
            val at = Setting(interestTax = null)
            val path = at.posted()
            val totals = get(at.checker, "$path/totals").expect(200)
            assertTrue(totals.required("tax_percent").isNull)
            assertTrue(totals.required("expected_net_amount").isNull)
            fixture.attachMinute(at.books, UUID.fromString(path.substringAfterLast('/')))

            refused(409, "regulatory.parameter_missing") { send(at.checker, "$path/pay") }
        }

        @Test
        fun `posted interest is reversed for a reason`() {
            val at = Setting()
            val path = at.posted()
            val codes = arrayOf(DepositPermissions.BOSA_INTEREST_APPROVE, "journal.reverse")
            val third = token(at.books, fixture.deposits.officer(at.books.id, *codes), *codes)

            send(third, "$path/reverse", mapOf("reason" to REASON)).expect(200)

            val read = get(third, path).expect(200)
            assertEquals("REVERSED" to REASON, read.text("status") to read.text("reversal_reason"))
            assertEquals("15-03-2094", read.text("reversed_on"))
        }

        @Test
        fun `an interim rate waits for its approval and one waits at a time`() {
            val at = Setting()
            val interim = { rate: String, from: String ->
                send(
                    at.maker,
                    "$PATH/interim",
                    mapOf(
                        "bosa_product_id" to at.books.society.bosa,
                        "rate_percent" to rate,
                        "effective_from" to from,
                    ),
                )
            }
            interim("4", "14-03-2094").expect(422)
            val id = interim("4", "15-03-2094").expect(201).id()
            refused(409, "deposits.interest_already_declared") { interim("5", "16-03-2094") }
            send(at.checker, "$PATH/$id/approve").expect(200)
            interim("5", "16-03-2094").expect(201)

            val read = get(at.checker, "$PATH/$id").expect(200)
            assertEquals("INTERIM" to "APPROVED", read.text("kind") to read.text("status"))
            assertEquals(2, items(at.checker, "$PATH?kind=INTERIM").size)
            assertEquals(emptyList(), items(at.checker, "$PATH?kind=YEAR"))
            refused(409, "deposits.interest_minute_fixed") { attach(at.maker, "$PATH/$id") }
        }

        @Test
        fun `each act needs its own code, held in the tenant of the declaration`() {
            val at = Setting()
            val path = at.computed()
            at.declare(by = at.checker).expect(403)
            send(at.maker, "$path/approve").expect(403)
            val stranger = Setting()
            send(stranger.checker, "$path/approve").expect(404)
            get(stranger.checker, path).expect(404)
            get(stranger.checker, "$path/allocations").expect(404)
        }

        /** The rate, the tax and the net of everything, as the totals tell them. */
        private fun expected(
            at: Setting,
            path: String,
        ): List<String> =
            get(at.checker, "$path/totals").expect(200).let { totals ->
                listOf("tax_percent", "expected_tax_amount", "expected_net_amount")
                    .map { totals.text(it) }
            }

        /** Each of the two asks for what only the other may do; the route lets them through. */
        private fun sendAs(
            at: Setting,
            path: String,
            act: String,
        ): () -> ResultActionsDsl {
            val person = if (act == "approve") at.books.preparer else at.books.approver
            fixture.deposits.grant(at.books.id, person, *BOTH)
            return { send(token(at.books, person, *BOTH), "$path/$act") }
        }

        private fun attach(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl =
            mockMvc.post("$path/meeting-minute") {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                content = PDF
            }

        private fun send(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>? = null,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(by)) }

        private fun items(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): List<JsonNode> =
            get(by, path)
                .expect(200)
                .required("items")
                .values()
                .toList()

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        private fun token(
            books: Books,
            person: UUID,
            vararg codes: String,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = person,
                keycloakSubject = "subject-$person",
                organisationId = books.id,
                membershipId = uuidV7(),
                branchId = books.society.branch,
                email = "$person@deposits.test",
                fullName = "Deposit officer",
                permissions = codes.toSet(),
            ),
        )

        private companion object {
            const val PATH = ApiPaths.BOSA_INTEREST_DECLARATIONS
            const val REASON = "The meeting agreed another rate"
            val EXPECTED = listOf("15", "150.00", "850.00")
            val PDF = "%PDF-1.7 minute of the general meeting".toByteArray()
            val BOTH =
                arrayOf(
                    DepositPermissions.BOSA_INTEREST_PREPARE,
                    DepositPermissions.BOSA_INTEREST_APPROVE,
                )
        }
    }

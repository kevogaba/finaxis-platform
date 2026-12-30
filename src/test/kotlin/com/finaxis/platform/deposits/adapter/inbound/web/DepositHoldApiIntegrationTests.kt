package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositHolds
import com.finaxis.platform.deposits.DepositPledge
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.adapter.outbound.persistence.JooqDepositPersonalData
import com.finaxis.platform.deposits.application.account.CreditTarget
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
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Legal holds through the routes (#590, ADR 0068 N9, N13): one person asks, another approves, and
 * only then does the money stay; what the order says is read by the account's own people only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@Suppress("LongParameterList") // What the tests drive.
@AutoConfigureMockMvc
class DepositHoldApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val holds: DepositHolds,
        private val personalData: JooqDepositPersonalData,
        private val transactionManager: PlatformTransactionManager,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        /** A member with 1,000 in savings, one who asks and one who approves. */
        private inner class Setting {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val account = fixture.openSavings(society, member)
            val asker = officer(society)
            val checker = officer(society)

            init {
                fixture.credit(society, member, CreditTarget.Account(account), "1000")
            }

            fun ask(
                amount: String = "300",
                reference: String = ORDER,
            ) = request(
                "PLACE_HOLD",
                "legal_order" to mapOf("amount" to amount, "reference" to reference),
            )

            fun request(
                kind: String,
                vararg details: Pair<String, Any?>,
            ) = send(
                asker,
                "$SAVINGS/$account/requests",
                mapOf("kind" to kind, "reason" to "Court order", *details),
            )

            /** Puts an order of 300 in force. */
            fun held(reference: String = ORDER) {
                val asked = ask(reference = reference).expect(201).id()
                send(checker, "$REQUESTS/$asked/approve").expect(200)
            }

            fun read(): JsonNode = get(checker, "$SAVINGS/$account").expect(200).required("account")

            fun listed(): List<JsonNode> =
                get(checker, "$SAVINGS/$account/holds")
                    .expect(200)
                    .required("items")
                    .values()
                    .toList()
        }

        @Test
        fun `a second person approves an order before it holds money, and its release`() {
            val at = Setting()

            val asked = at.ask().expect(201)
            assertFalse(ORDER in asked.toString(), "an answer that is stored holds no typed text")
            assertEquals("1000.00", at.read().text("available_balance"))
            assertEquals(emptyList(), at.listed())
            refused(403, "deposits.request_self_decision") {
                send(at.asker, "$REQUESTS/${asked.id()}/approve")
            }
            send(at.checker, "$REQUESTS/${asked.id()}/approve").expect(200)

            assertEquals("700.00", at.read().text("available_balance"))
            assertEquals("1000.00", at.read().text("balance"))
            val hold = at.listed().single()
            assertEquals(
                listOf("LEGAL", "300.00", ORDER, "ACTIVE"),
                listOf("kind", "amount", "obligation_reference", "status").map { hold.text(it) },
            )
            val stored = get(at.checker, "$REQUESTS/${asked.id()}").expect(200)
            assertEquals(ORDER, stored.text("hold_reference"))
            assertEquals("300.00", stored.text("hold_amount"))
            assertEquals(hold.text("id"), stored.text("deposit_hold_id"))

            val release =
                at.request("RELEASE_HOLD", "deposit_hold_id" to hold.id()).expect(201).id()
            assertEquals("700.00", at.read().text("available_balance"))
            send(at.checker, "$REQUESTS/$release/approve").expect(200)
            assertEquals("1000.00", at.read().text("available_balance"))
            assertEquals("RELEASED", at.listed().single().text("status"))
            assertTrue(audits(at.society).none { ORDER in it || "300" in it.replace(UUIDS, "") })
        }

        @Test
        fun `a rejected or withdrawn order holds nothing`() {
            val at = Setting()

            val rejected = at.ask().expect(201).id()
            send(at.checker, "$REQUESTS/$rejected/reject", mapOf("reason" to "No")).expect(200)
            val withdrawn = at.ask().expect(201).id()
            send(at.asker, "$REQUESTS/$withdrawn/withdraw").expect(200)

            assertEquals(emptyList(), at.listed())
            assertEquals("1000.00", at.read().text("available_balance"))
        }

        @Test
        fun `a request states exactly what its kind needs`() {
            val at = Setting()
            val order = mapOf("amount" to "300", "reference" to ORDER)
            val wrong =
                listOf(
                    { at.request("PLACE_HOLD") },
                    { at.request("RELEASE_HOLD") },
                    { at.request("FREEZE", "legal_order" to order) },
                    { at.request("FREEZE", "deposit_hold_id" to uuidV7()) },
                    { at.ask(reference = " ") },
                    { at.ask(reference = "x".repeat(201)) },
                )

            wrong.forEach { refused(422, "deposits.request_details_invalid", it) }
            refused(422, "deposits.amount_invalid") { at.ask("0") }
            at.ask("-1").expect(400)
            val stranger = Setting().apply { held() }
            listOf(uuidV7(), stranger.listed().single().id()).forEach {
                refused(409, "deposits.hold_not_active") {
                    at.request("RELEASE_HOLD", "deposit_hold_id" to it)
                }
            }
        }

        @Test
        fun `one order holds an account once, and a pledge is not released by a request`() {
            val at = Setting()
            at.held()

            val again = at.ask().expect(201).id()
            refused(409, "deposits.hold_reference_in_use") {
                send(at.checker, "$REQUESTS/$again/approve")
            }
            send(at.asker, "$REQUESTS/$again/withdraw").expect(200)
            at.held("Order 13")
            assertEquals("400.00", at.read().text("available_balance"))
            val pledge =
                fixture.posting(at.society) {
                    holds
                        .place(
                            at.society.id,
                            at.society.cashier,
                            listOf(
                                DepositPledge(
                                    at.account,
                                    PledgeKind.GUARANTEE_LIEN,
                                    "guarantee-1",
                                    BigDecimal("400"),
                                ),
                            ),
                        ).single()
                }
            assertEquals("0.00", at.read().text("available_balance"))
            refused(409, "deposits.hold_not_active") {
                at.request("RELEASE_HOLD", "deposit_hold_id" to pledge)
            }
        }

        @Test
        fun `legal holds have a switch of their own`() {
            val at = Setting()
            fixture.switchRequests(at.society, on = false)
            val asked = at.ask().expect(201).id()
            refused(403, "deposits.request_self_decision") {
                send(at.asker, "$REQUESTS/$asked/approve")
            }

            fixture.products.switchSecondPerson(
                at.society.tenant,
                false,
                "require_maker_checker_for_deposit_holds",
            )
            send(at.asker, "$REQUESTS/$asked/approve").expect(200)

            assertEquals("700.00", at.read().text("available_balance"))
            assertContains(audits(at.society).joinToString(), "selfApproved")
        }

        @Test
        fun `the references of orders are exported with the member and erased with them`() {
            val at = Setting()
            at.held()
            at.held("Kibera 7 of 2027")
            assertContains(personalData.of(at.society.id, at.member).flatMap { it.notes }, ORDER)

            TransactionTemplate(transactionManager).executeWithoutResult {
                personalData.erase(at.society.id, at.member, at.society.cashier)
            }

            assertEquals(
                at.listed().map { "[erased] ${it.id()}" },
                at.listed().map { it.text("obligation_reference") },
            )
            assertEquals("400.00", at.read().text("available_balance"), "the money stays held")
            val notes = personalData.of(at.society.id, at.member).flatMap { it.notes }
            assertFalse(ORDER in notes)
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

        private fun audits(society: Society): List<String> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.startsWith("deposit_account_request."))
                .fetch { "${it.reason} ${it.metadataJsonb}" }

        private fun officer(society: Society): AppPrincipalAuthenticationToken {
            val codes =
                arrayOf(DepositPermissions.SAVINGS_MAINTAIN, DepositPermissions.SAVINGS_APPROVE)
            val person = fixture.officer(society.id, *codes)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = person,
                    keycloakSubject = "subject-$person",
                    organisationId = society.id,
                    membershipId = uuidV7(),
                    branchId = society.branch,
                    email = "$person@deposits.test",
                    fullName = "Deposit officer",
                    permissions = codes.toSet(),
                ),
            )
        }

        private companion object {
            const val SAVINGS = ApiPaths.SAVINGS_ACCOUNTS
            const val REQUESTS = ApiPaths.SAVINGS_ACCOUNT_REQUESTS
            const val ORDER = "Milimani 44 of 2027"
            val UUIDS =
                Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\d{4}-\\d{2}-\\d{2}")
        }
    }

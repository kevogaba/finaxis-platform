package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.DepositOffsets
import com.finaxis.platform.deposits.LeavingMemberFixture
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.member.domain.MemberPermissions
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
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A leaving member's deposits through the routes (#600, ADR 0068 N11): the completion of the exit
 * sends the money, staff see what was sent, and an offset is refused or taken back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositLeavingApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val offsets: DepositOffsets,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)
        private val leavers = LeavingMemberFixture(context, dsl, fixture)

        /** A member with 1,000 in savings, whom the law wants refunded within 60 days. */
        private inner class Setting {
            val society =
                fixture.society(
                    interestTax = "15",
                    unclaimed = mapOf("deposit_refund_max_days" to "60"),
                )
            val member = fixture.member(society, "M-0001")
            val savings =
                fixture.openSavings(society, member).also {
                    fixture.credit(society, member, CreditTarget.Account(it), "1000")
                }
            val officer = person()

            fun person(branch: UUID? = null): AppPrincipalAuthenticationToken {
                val person = fixture.officer(society.id, *CODES, branch = branch)
                return AppPrincipalAuthenticationToken(
                    AppPrincipal(
                        userId = person,
                        keycloakSubject = "subject-$person",
                        organisationId = society.id,
                        membershipId = uuidV7(),
                        branchId = society.branch,
                        email = "$person@deposits.test",
                        fullName = "Deposit officer",
                        permissions = CODES.toSet(),
                    ),
                )
            }

            fun ask(by: AppPrincipalAuthenticationToken): UUID {
                val asker = by.principal.userId
                return fixture.posting(society, person = asker) {
                    offsets.request(
                        DepositOffsetRequest(
                            society.id,
                            asker,
                            savings,
                            "loan-${uuidV7()}",
                            BigDecimal("250"),
                            society.today,
                            REASON,
                        ),
                    )
                }
            }
        }

        @Test
        fun `the completion of an exit sends the savings and closes the account`() {
            val at = Setting()
            val waiting = at.ask(at.person())
            val exit = leavers.leaving(at.society, at.member).exitId
            val exits = "${ApiPaths.MEMBERS}/${at.member}/exits"
            val path = "$exits/$exit"
            val body = mapOf("row_version" to 0)
            val held = send(at.officer, "$path/complete", body).expect(409)
            assertEquals("member.exit_not_cleared", held.text("code"))
            assertContains(held.text("detail"), "(deposits: deposit_offset_pending)")
            assertEquals("31-07-2093", items(at.officer, exits).single().text("refund_due_on"))
            send(at.officer, "$OFFSETS/$waiting/reject", mapOf("reason" to REFUSAL)).expect(200)

            send(at.officer, "$path/complete", body).expect(200)

            val account = "${ApiPaths.SAVINGS_ACCOUNTS}/${at.savings}"
            val closed = get(at.officer, account).expect(200).required("account")
            assertEquals("CLOSED" to "0.00", closed.text("status") to closed.text("balance"))
            val refund = items(at.officer, REFUNDS).single()
            assertEquals(
                listOf("SENT", "1000.00", exit.toString()),
                listOf("status", "amount", "member_exit_id").map { refund.text(it) },
            )
            val one = "$REFUNDS/${refund.text("id")}"
            assertEquals(refund, get(at.officer, one).expect(200))
            assertEquals(emptyList(), items(at.officer, "$REFUNDS?status=OWED"))
            refused(409, "deposits.refund_not_owed") { send(at.officer, "$one/pay-again") }
            get(at.officer, "${ApiPaths.BOSA_REFUNDS}/${refund.text("id")}").expect(404)
            send(at.officer, "${ApiPaths.BOSA_REFUNDS}/${refund.text("id")}/pay-again").expect(404)
            val local = at.person(fixture.branch(at.society.id, "TWO"))
            get(local, one).expect(403)
            send(local, "$one/pay-again").expect(403)
            assertEquals(emptyList(), items(local, REFUNDS))
        }

        @Test
        fun `an offset is rejected by a second person or withdrawn by who asked`() {
            val at = Setting()
            val asker = at.person()
            val first = "$OFFSETS/${at.ask(asker)}"
            val read = get(at.officer, first).expect(200)
            assertEquals(
                listOf("PENDING", "250.00", "01-06-2093", REASON),
                listOf(
                    "status",
                    "amount",
                    "notice_given_on",
                    "request_reason",
                ).map { read.text(it) },
            )
            assertTrue(read.required("principal").isNull)
            refused(403, "deposits.offset_self_decision") {
                send(asker, "$first/reject", mapOf("reason" to REFUSAL))
            }
            refused(403, "deposits.offset_not_requester") { send(at.officer, "$first/withdraw") }
            refused(422, "deposits.reason_required") {
                send(at.officer, "$first/reject", mapOf("reason" to " "))
            }
            val rejected = send(at.officer, "$first/reject", mapOf("reason" to REFUSAL)).expect(200)
            assertFalse(REFUSAL in rejected.toString(), "a stored answer holds no typed text")
            assertEquals(REFUSAL, get(asker, first).expect(200).text("decision_reason"))
            refused(409, "deposits.offset_not_pending") { send(asker, "$first/withdraw") }

            val second = at.ask(asker)
            val withdrawn = send(asker, "$OFFSETS/$second/withdraw").expect(200)
            assertEquals("WITHDRAWN", withdrawn.text("status"))
            assertEquals(2, items(asker, OFFSETS).size)
            assertEquals(1, items(asker, "$OFFSETS?status=REJECTED").size)
            get(asker, "${ApiPaths.BOSA_OFFSETS}/$second").expect(404)
            send(asker, "${ApiPaths.BOSA_OFFSETS}/$second/withdraw").expect(404)
        }

        @Test
        fun `an offset of another society is unknown`() {
            val at = Setting()
            val offset = "$OFFSETS/${at.ask(at.person())}"
            val stranger = Setting().officer
            get(stranger, offset).expect(404)
            send(stranger, "$offset/withdraw").expect(404)
            send(stranger, "$offset/reject", mapOf("reason" to REFUSAL)).expect(404)
            val local = at.person(fixture.branch(at.society.id, "TWO"))
            get(local, offset).expect(403)
            send(local, "$offset/withdraw").expect(403)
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

        private companion object {
            const val REFUNDS = ApiPaths.SAVINGS_REFUNDS
            const val OFFSETS = ApiPaths.SAVINGS_OFFSETS
            const val REASON = "Arrears of three months"
            const val REFUSAL = "The member paid at the counter"
            val CODES =
                arrayOf(
                    DepositPermissions.SAVINGS_APPROVE,
                    DepositPermissions.SAVINGS_OFFSET,
                    DepositPermissions.BOSA_DEPOSIT_APPROVE,
                    DepositPermissions.BOSA_DEPOSIT_OFFSET,
                    MemberPermissions.EXIT_APPROVE,
                )
        }
    }

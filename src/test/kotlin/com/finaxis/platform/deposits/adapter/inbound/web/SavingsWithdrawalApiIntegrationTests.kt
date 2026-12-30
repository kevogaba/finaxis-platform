package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Withdrawals through the routes (#595): what is asked and answered, who sees it, and that the
 * payout is one a teller may pay without an approval of its own.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class SavingsWithdrawalApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        /** A member with 1,000 in savings, whose by-laws ask for notice above 500. */
        private inner class Setting {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val account = fixture.openSavings(society, member)
            val officer = officer(society)

            init {
                fixture.products.approveBylaws(
                    society.tenant,
                    monthly = null,
                    more =
                        mapOf(
                            "withdrawal_notice_above" to
                                mapOf("amount" to "500", "currency" to "KES"),
                            "withdrawal_notice_days" to 1,
                        ),
                )
                fixture.credit(society, member, CreditTarget.Account(account), "1000")
            }

            fun ask(
                act: String,
                vararg body: Pair<String, Any?>,
            ) = send(officer, "$SAVINGS/$account/$act", mapOf(*body))
        }

        @Test
        fun `savings are withdrawn and read back`() {
            val at = Setting()

            val paid = at.ask("withdrawals", "amount" to "400.00", "channel" to "CASH").expect(201)

            assertEquals(
                listOf("POSTED", "400.00", "KES", "CASH", "${at.account}"),
                listOf("status", "amount", "currency_code", "channel", "savings_account_id")
                    .map { paid.text(it) },
            )
            assertEquals(
                paid.toString(),
                get(at.officer, "$WITHDRAWALS/${paid.id()}").expect(200).toString(),
            )
            assertEquals(
                "600.00",
                get(at.officer, "$SAVINGS/${at.account}")
                    .expect(200)
                    .required("account")
                    .text("balance"),
            )
            val listed =
                get(at.officer, "$WITHDRAWALS?savings_account_id=${at.account}&status=POSTED")
                    .expect(200)
                    .required("items")
            assertEquals(listOf(paid.id()), listed.toList().map { it.id() })
            assertEquals(
                0,
                get(at.officer, "$WITHDRAWALS?status=NOTICE")
                    .expect(200)
                    .required("items")
                    .size(),
            )
        }

        @Test
        fun `what a withdrawal would meet is told before one is made`() {
            val at = Setting()
            val outlook = "$SAVINGS/${at.account}/withdrawal-outlook"

            val before = get(at.officer, outlook).expect(200)
            assertEquals(
                listOf("01-06-2093", "KES", "1000.00", "1000.00", "1000.00", "500.00"),
                listOf("as_of", "currency_code", "balance", "available", "maximum", "notice_above")
                    .map { before.text(it) },
            )
            assertEquals(1, before.required("notice_days").asInt())
            assertEquals(0, before.required("made_this_month").asInt())
            assertEquals(0, before.required("refusals").size())
            assertTrue(before.required("required_signatories").isNull)

            at.ask("withdrawals", "amount" to "400.00", "channel" to "CASH").expect(201)
            val after = get(at.officer, outlook).expect(200)
            assertEquals("600.00", after.text("maximum"))
            assertEquals(1, after.required("made_this_month").asInt())

            get(at.officer, "$SAVINGS/${uuidV7()}/withdrawal-outlook").expect(404)
        }

        @Test
        fun `a large one is announced, then paid or taken back`() {
            val at = Setting()
            refused(409, "deposits.withdrawal_notice_required") {
                at.ask("withdrawals", "amount" to "600.00")
            }
            val (first, second) =
                List(2) { at.ask("withdrawal-notices", "amount" to "600.00").expect(201) }
            assertEquals("NOTICE", first.text("status"))
            assertEquals("02-06-2093", first.text("available_on"))
            refused(409, "deposits.withdrawal_notice_running") {
                send(at.officer, "$WITHDRAWALS/${first.id()}/pay", emptyMap())
            }

            fixture.moveTo(at.society, at.society.today.plusDays(1))
            val paid = send(at.officer, "$WITHDRAWALS/${first.id()}/pay", emptyMap()).expect(200)
            // A member with no payout account is paid in cash.
            assertEquals(
                listOf("POSTED", "CASH"),
                listOf("status", "channel").map { paid.text(it) },
            )
            val taken = send(at.officer, "$WITHDRAWALS/${second.id()}/cancel").expect(200)
            assertEquals("CANCELLED", taken.text("status"))
        }

        @Test
        fun `what is not known, not allowed or not stated is refused`() {
            val at = Setting()
            at.ask("withdrawals", "amount" to "-1").expect(400)
            at.ask("withdrawals").expect(400)
            get(at.officer, "$WITHDRAWALS/${uuidV7()}").expect(404)
            send(at.officer, "$WITHDRAWALS/${uuidV7()}/cancel").expect(404)
            send(at.officer, "$SAVINGS/${uuidV7()}/withdrawals", mapOf("amount" to "1"))
                .expect(404)
            val stranger = officer(fixture.society())
            get(stranger, "$WITHDRAWALS?savings_account_id=${at.account}")
                .expect(200)
                .let { assertEquals(0, it.required("items").size()) }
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

        private fun officer(society: Society): AppPrincipalAuthenticationToken {
            val codes = arrayOf(DepositPermissions.SAVINGS_WITHDRAW)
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
            const val WITHDRAWALS = ApiPaths.SAVINGS_WITHDRAWALS
        }
    }

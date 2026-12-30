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
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.RateTier
import com.finaxis.platform.deposits.domain.SavingsPolicy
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
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/** Fixed and call deposits through the routes (#596): what is asked, answered and refused. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositTermApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        private val interest: DepositInterestTask,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        /** A member with 100,000 in a fixed deposit that pays 10%, and a savings account. */
        private inner class Setting {
            val society = fixture.society(interestTax = "15")
            val member = fixture.member(society, "M-0001")
            val savings = fixture.openSavings(society, member)
            val account =
                fixture.openSavings(
                    society,
                    member,
                    fixture.product(
                        society.tenant,
                        SavingsPolicy,
                        DepositProductType.FIXED,
                        "FIX",
                    ) {
                        it.copy(
                            interestPayment = InterestPayment.AT_MATURITY,
                            rateTiers = listOf(RateTier(BigDecimal.ZERO, BigDecimal.TEN)),
                            termMonthsMin = 1,
                            termMonthsMax = 12,
                            dormancyMonths = null,
                            earlyInterestPercent = BigDecimal("50"),
                        )
                    },
                )
            val officer = officer(society)

            init {
                fixture.credit(society, member, CreditTarget.Account(account), "100000")
            }

            fun place(maturity: Map<String, Any?>?) =
                send(
                    officer,
                    "$SAVINGS/$account/terms",
                    mapOf("months" to 3, "maturity" to maturity),
                )

            fun instruct(maturity: Map<String, Any?>) =
                mockMvc.put("$SAVINGS/$account/running-term/maturity") {
                    with(authentication(officer))
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = apiJsonCodec.mapper.writeValueAsString(maturity)
                }
        }

        @Test
        fun `a term is placed, instructed and read back`() {
            val at = Setting()

            val placed = at.place(mapOf("instruction" to "ROLL_ALL")).expect(201)

            assertEquals(
                listOf("RUNNING", "100000.00", "KES", "10", "50", "01-06-2093", "01-09-2093"),
                listOf(
                    "status",
                    "principal",
                    "currency_code",
                    "rate_percent",
                    "early_interest_percent",
                    "placed_on",
                    "matures_on",
                ).map { placed.text(it) },
            )
            assertEquals(
                true,
                get(at.officer, "$SAVINGS/${at.account}")
                    .expect(200)
                    .required("account")
                    .required("term_running")
                    .asBoolean(),
            )
            val transfer = transferTo(at.savings)
            val changed = at.instruct(transfer).expect(200)
            assertEquals("${at.savings}", changed.text("transfer_to_savings_account_id"))
            val listed = get(at.officer, "$SAVINGS/${at.account}/terms").expect(200)
            assertEquals(
                listOf(changed.toString()),
                listed.required("items").toList().map { "$it" },
            )
            refused(409, "deposits.term_call_state") {
                send(at.officer, "$SAVINGS/${at.account}/running-term/call", transfer)
            }
        }

        @Test
        fun `what ending a term early costs is told before anybody asks for it`() {
            val at = Setting()
            val path = "$SAVINGS/${at.account}/running-term/early-ending"
            refused(409, "deposits.term_not_running") { get(at.officer, path) }
            at.place(mapOf("instruction" to "ROLL_ALL")).expect(201)
            // Ten days of 10% a year on 100,000.
            repeat(DAYS) { day ->
                val over = at.society.today.plusDays(day.toLong())
                fixture.moveTo(at.society, over.plusDays(1))
                interest.dayLeft(at.society.id, over)
            }

            val told = get(at.officer, path).expect(200)

            assertEquals(
                listOf("11-06-2093", "KES", "100000.00", "273.97", "136.98", "15", "20.55"),
                listOf(
                    "as_of",
                    "currency_code",
                    "principal",
                    "interest_amount",
                    "forfeited_amount",
                    "tax_percent",
                    "withholding_tax_amount",
                ).map { told.text(it) },
            )
            assertEquals("100116.44", told.text("balance_after"))
            assertEquals(false, told.required("interest_behind").asBoolean())
            val asked =
                send(
                    at.officer,
                    "$SAVINGS/${at.account}/requests",
                    mapOf("kind" to "END_TERM", "reason" to "The member asked"),
                ).expect(201).text("id")
            val checker = officer(at.society, DepositPermissions.SAVINGS_APPROVE)
            send(checker, "${ApiPaths.SAVINGS_ACCOUNT_REQUESTS}/$asked/approve").expect(200)
            val ended = get(at.officer, "$SAVINGS/${at.account}").expect(200).required("account")
            assertEquals(told.text("balance_after"), ended.text("balance"))
            get(officer(Setting().society), path).expect(404)
        }

        @Test
        fun `another tenant's account neither gives nor takes the money`() {
            val at = Setting()
            val other = Setting()
            refused(
                422,
                "deposits.term_instruction_invalid",
            ) { at.place(transferTo(other.savings)) }
            val funded =
                mapOf(
                    "months" to 3,
                    "maturity" to mapOf("instruction" to "ROLL_ALL"),
                    "funding" to
                        mapOf("from_savings_account_id" to other.savings, "amount" to "1"),
                )
            send(at.officer, "$SAVINGS/${at.account}/terms", funded).expect(404)
            at.place(mapOf("instruction" to "ROLL_ALL")).expect(201)
            refused(422, "deposits.term_instruction_invalid") {
                at.instruct(transferTo(other.savings))
            }
            send(at.officer, "$SAVINGS/${other.account}/terms", funded).expect(404)
            get(at.officer, "$SAVINGS/${other.account}/terms").expect(404)
        }

        @Test
        fun `what is not stated or not allowed is refused`() {
            val at = Setting()
            refused(422, "deposits.term_instruction_invalid") { at.place(null) }
            at.place(emptyMap()).expect(400)
            refused(409, "deposits.term_not_running") { at.instruct(transferTo(at.savings)) }
            val teller = officer(at.society, DepositPermissions.SAVINGS_TRANSFER)
            send(
                teller,
                "$SAVINGS/${at.account}/terms",
                mapOf("months" to 3, "maturity" to mapOf("instruction" to "ROLL_ALL")),
            ).expect(403)
        }

        private fun transferTo(account: UUID): Map<String, Any?> =
            mapOf("instruction" to "TRANSFER", "transfer_to_savings_account_id" to account)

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

        private fun officer(
            society: Society,
            vararg codes: String =
                arrayOf(DepositPermissions.SAVINGS_MAINTAIN, DepositPermissions.SAVINGS_TRANSFER),
        ): AppPrincipalAuthenticationToken {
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
            const val DAYS = 10
        }
    }

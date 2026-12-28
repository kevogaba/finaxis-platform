package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.instruction.StandingInstructionTask
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.payments.LedgerObligationProvider
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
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
import kotlin.test.assertEquals

/**
 * Standing instructions and what members owe paid with savings, through the routes (#597). The
 * payments tests' own product stands in for loans, which the platform does not have yet.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class StandingInstructionApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        private val context: ApplicationContext,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        /** A member with 1,000 in savings, and an officer who may use every route here. */
        private inner class Setting {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val savings = fixture.openSavings(society, member)
            val other = fixture.openSavings(society, member)
            val officer = officer(society)

            init {
                fixture.products.approveBylaws(society.tenant, monthly = null)
                fixture.credit(society, member, CreditTarget.Account(savings), "1000")
            }

            fun give(vararg changes: Pair<String, Any?>) =
                send(
                    officer,
                    "$SAVINGS/$savings/standing-instructions",
                    mapOf(
                        "kind" to "FIXED_AMOUNT",
                        "amount" to "300.00",
                        "target" to mapOf("type" to "DEPOSIT_ACCOUNT", "account_id" to other),
                        "frequency" to "MONTHLY",
                        "starts_on" to "02-06-2093",
                    ) + changes,
                )

            fun pay(
                amount: String,
                obligation: String? = "LOAN",
            ) = send(
                officer,
                "$SAVINGS/$savings/obligation-payments",
                mapOf("obligation" to obligation, "amount" to amount),
            )

            /** Has the member owe [amount] on a loan of [branch]. */
            fun owe(
                amount: String,
                branch: UUID = society.branch,
            ) {
                fixture.products.approveObligationRules(society.tenant)
                loans.mappingSets[society.id] = society.tenant.mappingSetId
                loans.owed[member] =
                    listOf(
                        Obligation(
                            reference = "LOAN-1",
                            branchId = branch,
                            due = BigDecimal(amount),
                            expected = BigDecimal(amount),
                            dueSince = society.today,
                            accepts = BigDecimal(amount),
                        ),
                    )
            }

            /** The next business date begins, and its instructions are carried out. */
            fun tomorrow() {
                fixture.moveTo(society, society.today.plusDays(1))
                context
                    .getBean(StandingInstructionTask::class.java)
                    .dayLeft(society.id, society.today)
            }

            fun balance(): String =
                get(officer, "$SAVINGS/$savings")
                    .expect(200)
                    .required("account")
                    .text("balance")
        }

        private val loans =
            context
                .getBeansOfType(ObligationProvider::class.java)
                .values
                .filterIsInstance<LedgerObligationProvider>()
                .single { it.type == ObligationType.LOAN }

        @Test
        fun `an instruction is given, listed, carried out, paused, resumed and ended`() {
            val at = Setting()

            val given = at.give("ends_on" to "02-06-2094", "retries" to 3).expect(201)

            assertEquals(
                listOf("300.00", "MONTHLY", "01-06-2093", "02-06-2093", "02-06-2094", "ACTIVE"),
                listOf("amount", "frequency", "given_on", "next_run_on", "ends_on", "status")
                    .map { given.text(it) },
            )
            assertEquals("${at.other}", given.required("target").text("account_id"))
            val instructions = "$SAVINGS/${at.savings}/standing-instructions"
            val listed = get(at.officer, instructions).expect(200).required("items")
            assertEquals(listOf(given.toString()), listed.toList().map { "$it" })

            at.tomorrow()
            val one = "$instructions/${given.text("id")}"
            val run = get(at.officer, "$one/runs").expect(200).required("items").single()
            assertEquals(
                listOf("02-06-2093", "DONE", "1"),
                listOf("due_on", "status").map { run.text(it) } + "${run.required("attempts")}",
            )
            assertEquals("700.00", at.balance())
            mapOf("pause" to "PAUSED", "resume" to "ACTIVE", "end" to "ENDED").forEach {
                val changed = send(at.officer, "$one/${it.key}").expect(200)
                assertEquals(it.value, changed.text("status"))
            }
            refused(409, "deposits.instruction_state_invalid") { send(at.officer, "$one/end") }
        }

        @Test
        fun `another tenant's account, and another account's instruction, are not found`() {
            val at = Setting()
            val stranger = Setting()
            refused(422, "deposits.instruction_target_invalid") {
                at.give(
                    "target" to
                        mapOf("type" to "DEPOSIT_ACCOUNT", "account_id" to stranger.savings),
                )
            }
            val given = at.give().expect(201).text("id")
            val elsewhere = "$SAVINGS/${at.other}/standing-instructions/$given"
            send(at.officer, "$elsewhere/pause").expect(404)
            get(at.officer, "$elsewhere/runs").expect(404)
            get(at.officer, "$SAVINGS/${stranger.savings}/standing-instructions").expect(404)
            send(stranger.officer, "$SAVINGS/${at.savings}/standing-instructions/$given/end")
                .expect(404)
            val reader = officer(at.society, DepositPermissions.SAVINGS_VIEW)
            send(reader, "$SAVINGS/${at.savings}/standing-instructions/$given/end").expect(403)
            at.give("retries" to 6).expect(400)
            at.give("target" to null).expect(400)
        }

        @Test
        fun `savings pay a loan of another branch, up to what is owed`() {
            val at = Setting()
            fixture.linkBranches(at.society)
            fixture.grant(at.society.id, at.officer.principal.userId, "journal.post_inter_branch")
            at.owe("400", fixture.branch(at.society.id, "TWO"))

            at.pay("250.00").expect(201)

            assertEquals("750.00", at.balance())
            refused(422, "payments.split_obligation_exceeded") { at.pay("400.01") }
            refused(422, "deposits.destination_invalid") { at.pay("1", "DEPOSIT") }
            loans.refusing += at.member
            refused(409, "payments.receipt_part_declined") { at.pay("1") }
            assertEquals("750.00", at.balance())
        }

        @Test
        fun `an instruction pays no more than the member owes, and nothing when nothing is owed`() {
            val at = Setting()
            at.owe("120")
            val loan = mapOf("type" to "OBLIGATION", "obligation" to "LOAN")
            val fee = mapOf("type" to "OBLIGATION", "obligation" to "FEE")
            val (paying, idle) = listOf(loan, fee).map { at.give("target" to it).expect(201) }

            at.tomorrow()

            assertEquals("880.00", at.balance())
            listOf(paying to "DONE", idle to "NOTHING_DUE").forEach { (given, status) ->
                val runs = "$SAVINGS/${at.savings}/standing-instructions/${given.text("id")}/runs"
                val run = get(at.officer, runs).expect(200).required("items").single()
                assertEquals(status, run.text("status"))
            }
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

        private fun officer(
            society: Society,
            vararg codes: String =
                arrayOf(
                    DepositPermissions.SAVINGS_MAINTAIN,
                    DepositPermissions.SAVINGS_TRANSFER,
                ),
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
        }
    }

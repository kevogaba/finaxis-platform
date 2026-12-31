package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.interest.DepositInterestTask
import com.finaxis.platform.deposits.application.unclaimed.DormancyDaily
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.payments.adapter.inbound.web.withoutIdsAndTimes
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Savings nobody claims, through the routes (#599, ADR 0068 N10): the night finds them, somebody is
 * told, the notice passes, a second person lets the money go, and the member may still come back.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList") // What the tests drive.
class UnclaimedSavingsApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val daily: DormancyDaily,
        private val interest: DepositInterestTask,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = DepositAccountFixture(context, dsl, database)

        /** A society under a law of 60 months, one day of notice, and [rule] beside them. */
        private inner class Setting(
            rule: Map<String, String> = AUTHORITY,
        ) {
            val society = fixture.society(interestTax = "15", unclaimed = rule)
            val member = fixture.member(society, "M-0001")
            val maker = person(society, *MAKER)
            val checker = person(society, *CHECKER)

            /** An account with 1,000 that earned for a day and whose member left in 2088. */
            val account = silent(LocalDate.of(2088, 6, 1))

            init {
                left(society.today)
            }

            fun silent(since: LocalDate): UUID =
                fixture.openSavings(society, member).also {
                    fixture.credit(society, member, CreditTarget.Account(it), "1000")
                    // What it earns counts from the first day; the silence is written after it.
                    interest.dayLeft(society.id, society.today.minusDays(1))
                    fixture.silentSince(it, since)
                }

            fun left(date: LocalDate) {
                fixture.moveTo(society, date.plusDays(1))
                interest.dayLeft(society.id, date)
            }

            /** The one case the night opens; answers its path. */
            fun found(): String {
                daily.run()
                return "$PATH/${items(checker, PATH).single().text("id")}"
            }

            fun told(path: String) =
                send(maker, "$path/notices", mapOf("member_told_on" to "02-06-2093"))

            /** A case whose notice is over and whose end awaits a decision. */
            fun proposed(): String =
                found().also { path ->
                    told(path).expect(200)
                    left(LocalDate.of(2093, 6, 2))
                    left(LocalDate.of(2093, 6, 3))
                    send(maker, "$path/propose").expect(200)
                }

            fun account(): JsonNode =
                get(checker, "$ACCOUNTS/$account").expect(200).required("account")

            fun askBack(): JsonNode =
                send(
                    maker,
                    "$ACCOUNTS/$account/requests",
                    mapOf("kind" to "REACTIVATE", "reason" to "The member came in"),
                ).andReturn().response.let { apiJsonCodec.mapper.readTree(it.contentAsString) }

            fun giveBack(): ResultActionsDsl {
                val request = askBack().text("id")
                return send(checker, "${ApiPaths.SAVINGS_ACCOUNT_REQUESTS}/$request/approve")
            }
        }

        @Test
        fun `unclaimed savings go to the authority after a notice, a minute and a second person`() {
            val at = Setting(AUTHORITY + ("unclaimed_needs_general_meeting" to "true"))
            val path = at.found()
            val found = get(at.checker, path).expect(200)
            assertEquals(
                listOf("OPEN", "SAVINGS", "01-06-2093", "AUTHORITY"),
                listOf(
                    "status",
                    "asset_class",
                    "presumed_on",
                    "destination",
                ).map { found.text(it) },
            )
            assertEquals("DORMANT", at.account().text("status"))
            assertEquals(MESSAGES, messages(at.society))

            listOf(null, "31-05-2093", "03-06-2093").forEach {
                refused(422, "deposits.unclaimed_notice_invalid") {
                    send(at.maker, "$path/notices", mapOf("kin_told_on" to it))
                }
            }
            refused(409, "deposits.unclaimed_state_invalid") { send(at.maker, "$path/propose") }
            at.told(path).expect(200)
            assertEquals("03-06-2093", get(at.maker, path).expect(200).text("notice_ends_on"))
            at.left(LocalDate.of(2093, 6, 2))
            refused(409, "deposits.unclaimed_notice_running") { send(at.maker, "$path/propose") }
            at.left(LocalDate.of(2093, 6, 3))
            refused(409, "deposits.unclaimed_minute_required") { send(at.maker, "$path/propose") }
            attach(at.maker, path).expect(200)
            val file = get(at.checker, "$path/meeting-minute").andReturn().response
            assertContentEquals(PDF, file.contentAsByteArray)
            assertEquals(emptyList(), items(at.checker, ApiPaths.DEPOSIT_APPROVALS))
            send(at.maker, "$path/propose").expect(200)
            refused(409, "deposits.unclaimed_state_invalid") { attach(at.maker, path) }
            val waiting = items(at.checker, ApiPaths.DEPOSIT_APPROVALS).single()
            assertEquals(
                listOf("UNCLAIMED_SAVINGS", path.substringAfterLast('/'), "${at.account}"),
                listOf("type", "record_id", "parent_record_id").map { waiting.text(it) },
            )

            assertEquals("REMITTED", send(at.checker, "$path/approve").expect(200).text("status"))

            val account = at.account()
            assertEquals("CLOSED" to "0.00", account.text("status") to account.text("balance"))
            // Three days at 3% on 1,000 are 0.24 and a part of a cent; 15% of it is 0.04.
            assertEquals("1000.20", get(at.checker, path).expect(200).text("amount"))
            assertEquals(
                ObligationOutcome.Declined("deposits.account_closed"),
                fixture.credit(at.society, at.member, CreditTarget.Account(at.account), "5"),
            )
            assertEquals("deposits.unclaimed_at_authority", at.askBack().text("code"))

            refused(422, "deposits.unclaimed_reference_invalid") {
                send(at.maker, "$path/reclaim", mapOf("external_reference" to " "))
            }
            val claimed =
                send(at.maker, "$path/reclaim", mapOf("external_reference" to REFERENCE))
                    .expect(200)
            assertFalse(REFERENCE in claimed.toString(), "a stored answer holds no typed text")
            assertEquals(REFERENCE, get(at.maker, path).expect(200).text("external_reference"))
            assertAuditsHoldNoText(at.society)
        }

        @Test
        fun `a member who comes back gets savings out of the reserve again`() {
            val at = Setting(RESERVE)
            val path = at.proposed()
            assertEquals("RESERVED", send(at.checker, "$path/approve").expect(200).text("status"))
            assertEquals("CLOSED", at.account().text("status"))

            at.giveBack().expect(200)

            val account = at.account()
            assertEquals("OPEN" to "1000.20", account.text("status") to account.text("balance"))
            assertEquals("RESTORED", get(at.checker, path).expect(200).text("status"))
            fixture.credit(at.society, at.member, CreditTarget.Account(at.account), "5")
            assertEquals("deposits.request_not_possible", at.askBack().text("code"))
        }

        @Test
        fun `a member who comes back before the money leaves ends the case`() {
            val at = Setting()
            val path = at.proposed()

            at.giveBack().expect(200)

            val account = at.account()
            assertEquals("OPEN" to "1000.00", account.text("status") to account.text("balance"))
            val case = get(at.checker, path).expect(200)
            assertEquals("RETURNED", case.text("status"))
            assertTrue(case.required("proposed_by").isNull)
            refused(409, "deposits.unclaimed_state_invalid") { send(at.checker, "$path/approve") }
            daily.run()
            assertEquals(1, items(at.checker, PATH).size, "the months count from today again")
        }

        @Test
        fun `money that came in since the case is no longer unclaimed`() {
            val at = Setting()
            val path = at.proposed()
            fixture.credit(at.society, at.member, CreditTarget.Account(at.account), "5")

            refused(409, "deposits.unclaimed_member_returned") { send(at.checker, "$path/approve") }
        }

        @Test
        fun `the person who proposed decides only where the society allows it`() {
            val at = Setting()
            val path = at.proposed()
            val both = person(at.society, *MAKER, *CHECKER)
            refused(403, "deposits.unclaimed_not_proposer") { send(both, "$path/withdraw") }
            refused(422, "deposits.reason_required") {
                send(at.checker, "$path/reject", mapOf("reason" to " "))
            }
            val back = send(at.checker, "$path/reject", mapOf("reason" to REASON)).expect(200)
            assertFalse(REASON in back.toString(), "a stored answer holds no typed text")
            assertEquals(REASON, get(at.maker, path).expect(200).text("return_reason"))
            send(both, "$path/propose").expect(200)
            refused(403, "deposits.unclaimed_self_decision") { send(both, "$path/approve") }
            refused(403, "deposits.unclaimed_self_decision") {
                send(both, "$path/reject", mapOf("reason" to REASON))
            }

            fixture.products.switchSecondPerson(
                at.society.tenant,
                false,
                "require_maker_checker_for_unclaimed_assets",
            )
            send(both, "$path/approve").expect(200)

            assertTrue(get(both, path).expect(200).required("self_approved").asBoolean())
            val high =
                audits(at.society)
                    .single {
                        it.action == "unclaimed_asset_case.approve" && it.outcome == "SUCCESS"
                    }
            assertEquals("HIGH", high.severity)
        }

        @Test
        fun `a society whose pack states no months never has a case`() {
            val at = Setting(emptyMap())

            daily.run()

            assertEquals(emptyList(), items(at.checker, PATH))
            assertEquals("DORMANT", at.account().text("status"), "its own terms state six months")
            at.giveBack().expect(200)
            assertEquals("OPEN", at.account().text("status"))
            daily.run()
            assertEquals("OPEN", at.account().text("status"), "the member was here today")
        }

        @Test
        fun `each act needs its own code, held in the tenant of the case`() {
            val at = Setting()
            val path = at.proposed()
            send(at.maker, "$path/approve").expect(403)
            send(at.checker, "$path/withdraw").expect(403)
            val stranger = Setting()
            send(stranger.checker, "$path/approve").expect(404)
            send(stranger.maker, "$path/notices", emptyMap()).expect(404)
            get(stranger.checker, path).expect(404)
            val elsewhere = fixture.branch(at.society.id, "B2")
            val local = person(at.society, *CHECKER, branch = elsewhere)
            send(local, "$path/approve").expect(403)
            get(local, path).expect(403)
            assertEquals(emptyList(), items(local, PATH))
        }

        private fun messages(society: Society): Set<String> =
            dsl
                .selectFrom(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(society.id))
                .fetchSet(NOTIFICATION_DISPATCH.EVENT_CODE)
                .filterNotNull()
                .toSet()

        private fun audits(society: Society) =
            dsl.fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(society.id))

        private fun assertAuditsHoldNoText(society: Society) =
            audits(society).forEach {
                val text = "${it.reason} ${it.metadataJsonb}".withoutIdsAndTimes()
                assertTrue(listOf(REFERENCE, "1000").none(text::contains), text)
            }

        private fun person(
            society: Society,
            vararg codes: String,
            branch: UUID? = null,
        ): AppPrincipalAuthenticationToken {
            val person = fixture.officer(society.id, *codes, branch = branch)
            return AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = person,
                    keycloakSubject = "subject-$person",
                    organisationId = society.id,
                    membershipId = uuidV7(),
                    branchId = society.branch,
                    email = "$person@deposits.test",
                    fullName = "Savings officer",
                    permissions = codes.toSet(),
                ),
            )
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

        private companion object {
            const val PATH = ApiPaths.UNCLAIMED_SAVINGS
            const val ACCOUNTS = ApiPaths.SAVINGS_ACCOUNTS
            const val REASON = "The next of kin was not told"
            const val REFERENCE = "UFAA claim 77"
            val PDF = "%PDF-1.7 minute of the general meeting".toByteArray()
            val MESSAGES = setOf("member.savings.dormant", "member.savings.unclaimed")
            val MAKER =
                arrayOf(
                    DepositPermissions.UNCLAIMED_ASSET_MANAGE,
                    DepositPermissions.SAVINGS_MAINTAIN,
                )
            val CHECKER =
                arrayOf(
                    DepositPermissions.UNCLAIMED_ASSET_APPROVE,
                    DepositPermissions.SAVINGS_APPROVE,
                )
            val AUTHORITY =
                mapOf(
                    "unclaimed_after_months" to "60",
                    "unclaimed_after_months_renewing_term" to "120",
                    "unclaimed_destination" to "\"AUTHORITY\"",
                    "unclaimed_notice_days" to "1",
                    "unclaimed_needs_general_meeting" to "false",
                )
            val RESERVE = AUTHORITY + ("unclaimed_destination" to "\"SOCIETY_RESERVE\"")
        }
    }

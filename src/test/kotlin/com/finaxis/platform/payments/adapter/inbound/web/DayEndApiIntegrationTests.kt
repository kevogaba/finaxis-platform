package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The end of a business day over open tills and missing statements (#582, ADR 0067 M14): what
 * stops it, what may be carried forward, and how a second person lets an unsettled day end.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class DayEndApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val statements = StatementRequests(requests, context)

        @Test
        fun `an open till stops close of business and a move of the date`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                openTill(at)
                assertEquals("FAIL", check(at, "tills_closed").text("status"))

                val refused = start(maker(at)).expect(409)
                assertEquals(BLOCKED, refused.text("code"))
                assertTrue("tills_closed" in refused.text("detail"))
                move(at, maker(at)).refused(409, BLOCKED)
                val day = get(maker(at), ApiPaths.BUSINESS_DATE).expect(200)
                assertEquals("OPEN", day.text("status"))
            }

        @Test
        fun `an override lets the day end, but not by whoever authorised it`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val why = mapOf("reason" to REASON)
                send(maker(at), OVERRIDES, why)
                    .refused(409, "lifecycle.end_of_day_nothing_to_override")
                openTill(at)

                val asked = send(maker(at), OVERRIDES, why).expect(201)
                assertTrue(asked.required("request_reason").isNull)
                assertTrue("tills_closed" in asked.required("failed_checks").toString())
                val path = "$OVERRIDES/${asked.id()}"
                send(checker(at), OVERRIDES, why)
                    .refused(409, "lifecycle.end_of_day_override_open")
                send(maker(at), "$path/approve")
                    .refused(403, "lifecycle.end_of_day_override_self_decision")
                send(checker(at), "$path/withdraw")
                    .refused(403, "lifecycle.end_of_day_override_not_requester")
                start(maker(at)).refused(409, BLOCKED)

                assertEquals(
                    "APPROVED",
                    send(checker(at), "$path/approve").expect(200).text("status"),
                )
                start(checker(at))
                    .refused(403, "lifecycle.end_of_day_operator_authorised")
                assertEquals("CLOSING", start(maker(at)).expect(200).text("status"))
                val used = get(checker(at), path).expect(200)
                assertEquals("USED", used.text("status"))
                assertEquals(REASON, used.text("request_reason"))
                assertFalse(audited(at).any { REASON in it })
                assertTrue(audited(at).any { "tills_closed" in it })
            }

        @Test
        fun `an override covers only the checks that failed when it was asked`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                openTill(at)
                val asked = send(maker(at), OVERRIDES, mapOf("reason" to REASON)).expect(201)
                send(checker(at), "$OVERRIDES/${asked.id()}/approve").expect(200)

                statements.bank(at, "statement_expected" to true)
                val refused = start(maker(at)).expect(409)
                assertEquals(BLOCKED, refused.text("code"))
                assertTrue("statements_imported" in refused.text("detail"))
            }

        @Test
        fun `with the switch off one person asks, authorises and ends the day`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                openTill(at)
                fixture.payouts.tills.payments.switchOff(
                    at.tenant,
                    "require_maker_checker_for_end_of_day_overrides",
                )
                val asked = send(maker(at), OVERRIDES, mapOf("reason" to REASON)).expect(201)
                val approved =
                    send(maker(at), "$OVERRIDES/${asked.id()}/approve").expect(200)
                assertEquals("true", approved.text("self_approved"))
                move(at, maker(at)).expect(200)
            }

        @Test
        fun `a rejected or withdrawn override ends nothing`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                openTill(at)
                val why = mapOf("reason" to REASON)
                val first = send(maker(at), OVERRIDES, why).expect(201).id()
                send(checker(at), "$OVERRIDES/$first/reject", why).expect(200)
                val second = send(maker(at), OVERRIDES, why).expect(201).id()
                send(maker(at), "$OVERRIDES/$second/withdraw").expect(200)
                send(checker(at), "$OVERRIDES/$second/approve")
                    .refused(409, "lifecycle.end_of_day_override_not_pending")
                start(maker(at)).refused(409, BLOCKED)

                val rejected = get(maker(at), "$OVERRIDES?status=REJECTED").expect(200)
                assertEquals(first, rejected.required("items").single().id())
                val stranger = fixture.receiver()
                get(maker(stranger), "$OVERRIDES/$first").expect(404)
            }

        @Test
        fun `a missing statement is carried forward once, for one day, with a reason`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val account = statements.bank(at, "statement_expected" to true)
                assertEquals("FAIL", check(at, "statements_imported").text("status"))
                val body = mapOf("settlement_account_id" to account, "reason" to REASON)

                send(maker(at), CARRIED, body + ("suspense_item_id" to uuidV7()))
                    .refused(422, "payments.carry_forward_subject_invalid")
                send(maker(at), CARRIED, body + ("reason" to " ")).expect(422)
                send(maker(at), CARRIED, body + ("settlement_account_id" to uuidV7()))
                    .expect(404)
                send(maker(fixture.receiver()), CARRIED, body).expect(404)

                val carried = send(maker(at), CARRIED, body).expect(201)
                assertTrue(carried.required("reason").isNull)
                assertEquals(account.toString(), carried.text("settlement_account_id"))
                send(maker(at), CARRIED, body)
                    .refused(409, "payments.carry_forward_not_needed")
                val today = API.format(at.payer.society.today)
                val listed = get(maker(at), "$CARRIED?business_date=$today").expect(200)
                assertEquals(REASON, listed.required("items").single().text("reason"))
                assertFalse(audited(at).any { REASON in it })

                assertEquals("PASS", check(at, "statements_imported").text("status"))
                move(at, maker(at)).expect(200)
                assertEquals("FAIL", check(at, "statements_imported").text("status"))
            }

        @Test
        fun `a statement of later days only does not stand for the day's own`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val today = at.payer.society.today
                val account = statements.bank(at, "statement_expected" to true)
                statements.import(at, account, line("L1", "10.00"), day = today.plusDays(1))
                assertEquals("FAIL", check(at, "statements_imported").text("status"))

                statements.import(at, account, line("T1", "10.00"))
                assertEquals("PASS", check(at, "statements_imported").text("status"))
            }

        @Test
        fun `an override is asked for the date the day is to move to`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val far =
                    at.payer.society.today
                        .plusYears(2)
                val refused = move(at, maker(at), far).expect(409)
                assertEquals(BLOCKED, refused.text("code"))
                assertTrue(NEXT_PERIOD in refused.text("detail"))
                val why = mapOf("reason" to REASON)
                send(maker(at), OVERRIDES, why)
                    .refused(409, "lifecycle.end_of_day_nothing_to_override")
                val today = API.format(at.payer.society.today)
                send(maker(at), OVERRIDES, why + ("new_business_date" to today)).expect(422)

                val asked =
                    send(maker(at), OVERRIDES, why + ("new_business_date" to API.format(far)))
                        .expect(201)
                assertTrue(NEXT_PERIOD in asked.required("failed_checks").toString())
                send(checker(at), "$OVERRIDES/${asked.id()}/approve").expect(200)
                move(at, maker(at), far).expect(200)
            }

        private fun openTill(at: Receiver) {
            val society = at.payer.society
            fixture.payouts.tills.open(society, society.till, society.tenant.checker)
        }

        private fun check(
            at: Receiver,
            code: String,
        ): JsonNode =
            with(requests) {
                get(maker(at), "${ApiPaths.BUSINESS_DATE}/cob/readiness")
                    .expect(200)
                    .required("checks")
                    .single { it.text("code") == code }
            }

        private fun start(caller: Caller) =
            requests.send(caller, "${ApiPaths.BUSINESS_DATE}/cob/start", emptyMap())

        private fun move(
            at: Receiver,
            caller: Caller,
            to: LocalDate =
                at.payer.society.today
                    .plusDays(1),
        ) = requests.send(
            caller,
            "${ApiPaths.BUSINESS_DATE}/advance",
            mapOf("new_business_date" to API.format(to), "reason" to "Next day"),
        )

        private fun audited(at: Receiver): List<String> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                .fetch { it.intoMap().toString() }

        private fun maker(at: Receiver) = Caller(at.tenant.id, at.tenant.maker)

        private fun checker(at: Receiver) = Caller(at.tenant.id, at.tenant.checker)

        private companion object {
            const val OVERRIDES = ApiPaths.BUSINESS_DATE_OVERRIDES
            const val CARRIED = ApiPaths.DAY_END_CARRY_FORWARDS
            const val BLOCKED = "lifecycle.end_of_day_blocked"
            const val NEXT_PERIOD = "next_business_date_period_open"
            const val REASON = "The branch lost power and nobody could count"
            val API: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        }
    }

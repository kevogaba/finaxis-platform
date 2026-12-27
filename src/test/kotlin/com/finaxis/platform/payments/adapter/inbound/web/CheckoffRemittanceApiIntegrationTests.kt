package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.DeductionVarianceKind
import com.finaxis.platform.common.payments.DeductionVariances
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests.Month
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of what an employer's payment becomes (#581, ADR 0067 M15): each difference
 * from the schedule is told apart, the members' receipts add up to the payment, and who stays
 * unpaid takes a second person.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class CheckoffRemittanceApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val requests = PaymentRequests(mockMvc, codec)
        private val checkoff = CheckoffRequests(requests, context, dsl)
        private val receipts = ReceiptRequests(requests)

        @Test
        fun `each difference is told apart, and the receipts add up to the payment`() {
            val at = checkoff.month()
            val exact = checkoff.employee(at, "0001", "100")
            val short = checkoff.employee(at, "0002", "100")
            val excess = checkoff.employee(at, "0003", "100")
            val stopped = checkoff.employee(at, "0004", "100")
            val left = checkoff.employee(at, "0005", until = at.today.minusDays(1))
            checkoff.schedule(at)

            val read =
                checkoff.remitted(
                    at,
                    "0001,100",
                    "0002,60",
                    "0003,90",
                    "00 03,60",
                    "0005,40",
                    "x9,30",
                )
            assertEquals("READ", read.text("status"))
            assertEquals("5", read.text("line_count"))
            assertEquals("380.00", read.text("file_amount"))
            assertEquals(
                mapOf<String?, String>(
                    exact.toString() to "NONE 100.00",
                    short.toString() to "SHORT 60.00",
                    excess.toString() to "EXCESS 150.00",
                    stopped.toString() to "STOPPED 0.00",
                    left.toString() to "LEFT_EMPLOYMENT 40.00",
                    null to "UNKNOWN 30.00",
                ),
                checkoff.lines(at, read.id()).associate {
                    it.optionalText("member_id") to "${it.text("variance")} ${it.text("amount")}"
                },
            )
            val unknown = checkoff.lines(at, read.id(), "?variance=UNKNOWN").single()
            assertEquals("X9", unknown.text("payroll_number"))

            val payment = checkoff.pay(at, "380")
            val submitted =
                with(requests) { checkoff.submit(at, read.id(), payment).expect(200) }
            assertEquals("APPROVED", submitted.text("status"))
            assertTrue(submitted.required("proposed_by").isNull)
            assertEquals("CREDITED", checkoff.credit(at, read.id()).text("status"))
            assertEquals("RECONCILED", cycle(at).text("status"))

            val parts = checkoff.parts(at, payment)
            assertEquals(5, parts.size)
            assertEquals(
                0,
                parts.sumOf { BigDecimal(it.text("amount")) }.compareTo(BigDecimal("380")),
            )
            assertEquals(
                setOf<String?>("IN_SUSPENSE"),
                parts
                    .filter { it.required("member_id").isNull }
                    .map { it.text("status") }
                    .toSet<String?>(),
            )
            assertBalances(at, bank = "380", held = "-90", suspense = "-30", income = "-260")
        }

        @Test
        fun `a payment that is short waits for a second person, who sees who stays unpaid`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                val asha = checkoff.employee(at, "0002", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100", "0002,100")
                val payment = checkoff.pay(at, "150")
                val line = lineOf(at, file.id(), asha)

                checkoff
                    .submit(at, file.id(), payment)
                    .refused(422, "payments.checkoff_total_mismatch")
                listOf(mapOf(line to "100.01"), mapOf(line to "0"), mapOf(uuidV7() to "50"))
                    .forEach {
                        checkoff
                            .submit(at, file.id(), payment, it)
                            .refused(422, "payments.checkoff_unpaid_invalid")
                    }
                val waits = checkoff.submit(at, file.id(), payment, mapOf(line to "50")).expect(200)
                assertEquals("PENDING", waits.text("status"))
                assertEquals("50.00", waits.text("unpaid_amount"))
                checkoff
                    .act(at.maker, file.id(), "approve")
                    .refused(403, "payments.checkoff_remittance_self_decision")
                // Nobody is credited before the decision.
                checkoff.credit(at, file.id())
                assertEquals(0, checkoff.parts(at, payment).size)

                checkoff.act(at.checker, file.id(), "approve").expect(200)
                assertEquals("CREDITED", checkoff.credit(at, file.id()).text("status"))
                assertEquals("SHORT", variance(at, file.id(), asha))
                assertBalances(at, bank = "150", income = "-150")
                val kinds = varianceKinds(at, asha)
                assertEquals(listOf(DeductionVarianceKind.SHORT), kinds)
                assertEquals(listOf("DENIED", "SUCCESS"), audits(at, "approve"))
            }

        @Test
        fun `the switch lets the same person mark and approve, on the record`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                checkoff.employee(at, "0002", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100", "0002,100")
                val payment = checkoff.pay(at, "100")
                val unpaid = mapOf<UUID, String?>(lineOf(at, file.id(), asha) to null)
                checkoff.submit(at, file.id(), payment, unpaid).expect(200)
                checkoff.fixture.payouts.tills.payments.switchOff(
                    at.receiver.tenant,
                    "require_maker_checker_for_checkoff_shortfalls",
                )
                val own = checkoff.act(at.maker, file.id(), "approve").expect(200)
                assertEquals("true", own.text("self_approved"))
                checkoff.credit(at, file.id())
                assertEquals("STOPPED", variance(at, file.id(), asha))
                val row =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                        .and(AUDIT_EVENT.ACTION.eq("checkoff_remittance.approve"))
                        .fetchSingle()
                assertEquals("HIGH", row.severity)
            }

        @Test
        fun `what the first file left out comes with the next one`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val first = checkoff.remitted(at, "0001,70")
                checkoff.upload(at, "0001,30").refused(409, "payments.checkoff_remittance_waiting")
                val payment = checkoff.pay(at, "70")
                checkoff.submit(at, first.id(), payment).expect(200)
                checkoff.credit(at, first.id())
                checkoff
                    .upload(at, "0001,70")
                    .refused(409, "payments.checkoff_remittance_duplicate")

                val second = checkoff.remitted(at, "0001,30")
                assertEquals("NONE", variance(at, second.id(), asha))
                checkoff
                    .submit(at, second.id(), payment)
                    .refused(409, "payments.checkoff_receipt_used")
                checkoff.submit(at, second.id(), checkoff.pay(at, "30", "FT2")).expect(200)
                checkoff.credit(at, second.id())
                assertBalances(at, bank = "100", income = "-100")
                assertEquals(emptyList(), varianceKinds(at, asha))
                assertEquals(2, list(at).size)
            }

        @Test
        fun `a closed cycle takes no other file`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                checkoff.upload(at, "0001,100").refused(409, "payments.checkoff_wrong_status")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100")
                val close = "${ApiPaths.CHECKOFF_CYCLES}/${at.cycle}/close"
                send(at.maker, close).refused(409, "payments.checkoff_remittance_waiting")
                checkoff.submit(at, file.id(), checkoff.pay(at, "100")).expect(200)
                checkoff.credit(at, file.id())
                moveDate(at, at.today.withDayOfMonth(1).plusDays(5))
                send(at.maker, close).refused(409, "payments.checkoff_period_not_over")
                moveDate(
                    at,
                    at.today
                        .withDayOfMonth(1)
                        .plusMonths(1)
                        .minusDays(1),
                )
                assertEquals("CLOSED", send(at.maker, close).expect(200).text("status"))

                checkoff.upload(at, "0001,5").refused(409, "payments.checkoff_wrong_status")
                send(at.maker, close).refused(409, "payments.checkoff_wrong_status")
                get(at.maker, "${ApiPaths.CHECKOFF_CYCLES}/${at.cycle}/file").expect(404)
                assertEquals(setOf<String?>("PURGING"), objects(at))
            }

        @Test
        fun `a file with a bad line is refused by its line and destroyed`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val refused = checkoff.remitted(at, "0001,100", ",5", "0002,1.234")
                assertEquals("REFUSED", refused.text("status"))
                assertEquals(
                    listOf("3 PAYROLL_NUMBER_INVALID", "4 AMOUNT_INVALID"),
                    refused.required("findings").toList().map {
                        "${it.text("line")} ${it.text("code")}"
                    },
                )
                assertEquals(0, checkoff.lines(at, refused.id()).size)
                assertTrue("PURGING" in objects(at))
                val nothing = checkoff.remitted(at, "0001,0")
                assertEquals(
                    "NOTHING_DEDUCTED",
                    nothing
                        .required("findings")
                        .toList()
                        .single()
                        .text("code"),
                )
                checkoff
                    .upload(at, "0001,1", profile = at.schedule)
                    .refused(422, "payments.file_profile_not_usable")
            }

        @Test
        fun `a remittance is dropped by its maker or a second person, then sent again`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val payment = checkoff.pay(at, "60")
                val first = checkoff.remitted(at, "0001,100")
                checkoff.act(at.checker, first.id(), "withdraw").expect(200)
                val second = checkoff.remitted(at, "0001,100")
                val unpaid = mapOf<UUID, String?>(lineOf(at, second.id(), asha) to "40")
                checkoff.submit(at, second.id(), payment, unpaid).expect(200)
                checkoff
                    .act(at.checker, second.id(), "withdraw")
                    .refused(403, "payments.checkoff_remittance_not_proposer")
                val why = mapOf("reason" to "Ask the employer")
                checkoff
                    .act(at.maker, second.id(), "reject", why)
                    .refused(403, "payments.checkoff_remittance_self_decision")
                checkoff
                    .act(at.checker, second.id(), "reject", mapOf("reason" to " "))
                    .refused(422, "payments.reason_required")
                val rejected = checkoff.act(at.checker, second.id(), "reject", why).expect(200)
                assertEquals("REJECTED", rejected.text("status"))
                assertTrue(rejected.required("decision_reason").isNull)
                val shown = checkoff.remittance(at, second.id())
                assertEquals("Ask the employer", shown.text("decision_reason"))

                val third = checkoff.remitted(at, "0001,60")
                checkoff.submit(at, third.id(), payment).expect(200)
                assertEquals("CREDITED", checkoff.credit(at, third.id()).text("status"))
            }

        @Test
        fun `only an employer's own payment, not being undone, explains a file`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100")
                val invalid = "payments.checkoff_receipt_invalid"
                val hers =
                    receipts
                        .record(at.receiver, at.bank, asha, "100", "reference" to "OWN")
                        .expect(201)
                        .required("receipt")
                        .id()
                listOf(hers, uuidV7()).forEach {
                    checkoff.submit(at, file.id(), it).refused(422, invalid)
                }
                receipts
                    .record(at.receiver, at.bank, asha, "1", "employer_id" to at.employer)
                    .expect(422)
                val payment = checkoff.pay(at, "100")
                val undo = receipts.requestReversal(at.maker, payment).expect(201).id()
                checkoff
                    .submit(at, file.id(), payment)
                    .refused(409, "payments.receipt_reversal_already_requested")
                receipts.decide(at.maker, undo, "withdraw").expect(200)
                checkoff.submit(at, file.id(), payment).expect(200)
                receipts.requestReversal(at.maker, payment).expect(409)
                checkoff.credit(at, file.id())
                receipts.requestReversal(at.maker, payment).expect(409)
            }

        @Test
        fun `crediting stops with the business day and goes on when asked`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100")
                checkoff.submit(at, file.id(), checkoff.pay(at, "100")).expect(200)
                day(at, "CLOSED")
                assertEquals("APPROVED", checkoff.credit(at, file.id()).text("status"))
                checkoff
                    .act(at.maker, file.id(), "credit")
                    .refused(409, "payments.business_day_not_open")
                day(at, "OPEN")
                checkoff.act(at.maker, file.id(), "credit").expect(200)
                assertEquals("CREDITED", checkoff.credit(at, file.id()).text("status"))
                checkoff
                    .act(at.maker, file.id(), "credit")
                    .refused(409, "payments.checkoff_remittance_wrong_status")
                checkoff.credit(at, file.id())
                assertBalances(at, bank = "100", income = "-100")
            }

        @Test
        fun `money a product refuses is held, and that of who left the society waits`() {
            val at = checkoff.month()
            val refused = checkoff.employee(at, "0001", "100")
            val gone = checkoff.employee(at, "0002", "100")
            checkoff.schedule(at)
            val file = checkoff.remitted(at, "0001,100", "0002,100")
            checkoff.leave(at, gone)
            checkoff.fixture
                .product(ObligationType.LOAN)
                .refusing
                .add(refused)
            with(requests) {
                checkoff.submit(at, file.id(), checkoff.pay(at, "200")).expect(200)
            }
            assertEquals("CREDITED", checkoff.credit(at, file.id()).text("status"))
            assertBalances(at, bank = "200", held = "-100", suspense = "-100")
        }

        @Test
        fun `a payroll number given to somebody else is of whoever has it now`(): Unit =
            with(requests) {
                val at = checkoff.month()
                // Read first, so the member who left would replace them.
                val current = checkoff.fixture.payouts.member(at.receiver.payer, "M-0002")
                val gone = checkoff.employee(at, "0001")
                checkoff.leave(at, gone)
                checkoff.employee(at, "0001", "100", member = current)
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100")
                assertEquals(
                    listOf(current.toString() to "NONE"),
                    checkoff.lines(at, file.id()).map {
                        it.optionalText("member_id") to it.text("variance")
                    },
                )
                checkoff.submit(at, file.id(), checkoff.pay(at, "100")).expect(200)
                checkoff.credit(at, file.id())
                assertBalances(at, bank = "100", income = "-100")
            }

        @Test
        fun `money of somebody unknown is sent back from the account the payment came to`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100", "9999,25")
                checkoff.submit(at, file.id(), checkoff.pay(at, "125")).expect(200)
                checkoff.credit(at, file.id())
                val item =
                    get(at.maker, "${ApiPaths.SUSPENSE_ITEMS}?status=OPEN")
                        .expect(200)
                        .required("items")
                        .single()
                        .id()
                val refund =
                    arrayOf<Pair<String, Any?>>("kind" to "REFUND", "refund_reference" to "RV1")
                val asked = receipts.resolve(at.maker, item, null, *refund).expect(201).id()
                receipts.decideSuspense(at.checker, asked, "approve").expect(200)
                assertBalances(at, bank = "100", income = "-100")
            }

        @Test
        fun `money nobody recognised turns out to be the employer's`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100")
                val item = receipts.unknown(at.receiver, at.bank, "100")
                val theirs =
                    arrayOf<Pair<String, Any?>>("kind" to "EMPLOYER", "employer_id" to at.employer)
                val foreign = arrayOf(theirs.first(), "employer_id" to checkoff.month().employer)
                receipts.resolve(at.maker, item, null, *foreign).expect(404)
                val asked = receipts.resolve(at.maker, item, null, *theirs).expect(201).id()
                receipts.decideSuspense(at.checker, asked, "approve").expect(200)
                assertBalances(at, bank = "100", clearing = "-100")
                val receipt =
                    get(at.maker, "${ApiPaths.RECEIPTS}?status=SPLIT")
                        .expect(200)
                        .required("items")
                        .single()
                        .id()
                checkoff.submit(at, file.id(), receipt).expect(200)
                checkoff.credit(at, file.id())
                assertBalances(at, bank = "100", income = "-100")
            }

        @Test
        fun `another tenant sees nothing, and no audit row holds a person or an amount`(): Unit =
            with(requests) {
                val at = checkoff.month()
                checkoff.employee(at, "0001", "7531")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,7531", "STAFFX,12")
                val foreign = checkoff.month()
                checkoff.employee(foreign, "0001", "7531")
                checkoff.schedule(foreign)
                listOf("", "/lines").forEach {
                    get(foreign.maker, "${ApiPaths.CHECKOFF_REMITTANCES}/${file.id()}$it")
                        .expect(404)
                }
                checkoff.act(foreign.checker, file.id(), "approve").expect(404)
                checkoff.upload(at, "0001,1", caller = foreign.maker).expect(404)
                checkoff
                    .upload(foreign, "0001,1", profile = at.remittance)
                    .refused(422, "payments.file_profile_not_usable")
                val query = "?checkoff_cycle_id=${at.cycle}"
                get(foreign.maker, "${ApiPaths.CHECKOFF_REMITTANCES}$query").expect(404)
                checkoff.submit(at, file.id(), checkoff.pay(at, "7543")).expect(200)
                val rows =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                        .and(AUDIT_EVENT.ACTION.startsWith("checkoff_remittance."))
                        .fetch()
                        .formatJSON()
                        .withoutIdsAndTimes()
                assertTrue("checkoff_remittance.submit" in rows)
                assertTrue(listOf("STAFFX", "7531", "7543", "0001").none { it in rows }, rows)
            }

        @Suppress("LongParameterList") // One named amount for each account of the posting.
        private fun assertBalances(
            at: Month,
            bank: String,
            held: String = "0",
            suspense: String = "0",
            income: String = "0",
            clearing: String = "0",
        ) {
            val payer = at.receiver.payer
            assertEquals(
                listOf(bank, held, suspense, income, clearing),
                listOf(
                    payer.bank,
                    at.receiver.held,
                    at.receiver.suspense,
                    at.receiver.income,
                    at.receiver.clearing,
                ).map {
                    checkoff.fixture.payouts
                        .balance(payer, it)
                        .toPlainString()
                },
            )
        }

        private fun lineOf(
            at: Month,
            remittance: UUID,
            member: UUID,
        ): UUID = line(at, remittance, member).id()

        private fun variance(
            at: Month,
            remittance: UUID,
            member: UUID,
        ): String = line(at, remittance, member).text("variance")

        private fun line(
            at: Month,
            remittance: UUID,
            member: UUID,
        ): JsonNode =
            checkoff.lines(at, remittance).single {
                it.optionalText("member_id") == member.toString()
            }

        private fun varianceKinds(
            at: Month,
            member: UUID,
        ): List<DeductionVarianceKind> =
            context
                .getBean(DeductionVariances::class.java)
                .of(at.receiver.tenant.id, member, at.today.withDayOfMonth(1))
                .map { it.kind }

        private fun cycle(at: Month): JsonNode =
            with(requests) {
                get(at.maker, "${ApiPaths.CHECKOFF_CYCLES}/${at.cycle}").expect(200)
            }

        private fun list(at: Month): List<JsonNode> =
            with(requests) {
                get(at.maker, "${ApiPaths.CHECKOFF_REMITTANCES}?checkoff_cycle_id=${at.cycle}")
                    .expect(200)
                    .required("items")
                    .toList()
            }

        private fun audits(
            at: Month,
            verb: String,
        ): List<String?> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq("checkoff_remittance.$verb"))
                .orderBy(AUDIT_EVENT.EVENT_TIME)
                .fetch(AUDIT_EVENT.OUTCOME)

        private fun objects(at: Month): Set<String?> =
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(at.receiver.tenant.id))
                .fetchSet(STORED_OBJECT.STATUS)

        private fun day(
            at: Month,
            status: String,
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.STATUS, status)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(at.receiver.tenant.id))
                .execute()
        }

        private fun moveDate(
            at: Month,
            day: LocalDate,
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, day)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(at.receiver.tenant.id))
                .execute()
        }

        private fun JsonNode.optionalText(field: String): String? =
            required(field).takeUnless { it.isNull }?.asString()
    }

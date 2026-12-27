package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqSuspensePersonalData
import com.finaxis.platform.payments.application.suspense.SuspenseEscalation
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of unidentified money (#577, ADR 0067 M7, M8): it waits in the `SUSPENSE`
 * account until a second person agrees whose it is or that it was sent back, and it is brought to
 * management when it waits too long.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class SuspenseApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
        private val database: IsolatedPostgresDatabase,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)

        /** A society with a bank account and one member. */
        private data class Setting(
            val receiver: Receiver,
            val bank: UUID,
            val member: UUID,
        ) {
            val maker = receiver.payer.maker()
            val checker = receiver.payer.checker()
        }

        @Test
        fun `money nobody recognises waits, and pays what its member owes once known`(): Unit =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val item = receipts.unknown(at.receiver, at.bank, "500")
                assertBalances(at, bank = "500", suspense = "-500", held = "0", income = "0")
                val receipt = get(at.maker, ApiPaths.RECEIPTS).expect(200).required("items").first()
                assertEquals("IN_SUSPENSE", receipt.text("status"))
                assertTrue(receipt.required("member_id").isNull)

                val asked = receipts.resolve(at.maker, item, at.member).expect(201)
                assertEquals("PENDING", asked.text("status"))
                assertBalances(at, bank = "500", suspense = "-500", held = "0", income = "0")
                val done =
                    receipts.decideSuspense(at.checker, asked.id(), "approve").expect(200)
                assertEquals("APPROVED", done.text("status"))
                assertBalances(at, bank = "500", suspense = "0", held = "-200", income = "-300")

                val read = item(at, item)
                assertEquals("IDENTIFIED", read.required("item").text("status"))
                assertEquals(1, read.required("resolutions").size())
                val paid =
                    get(at.maker, "${ApiPaths.RECEIPTS}/${receipt.id()}").expect(200)
                assertEquals(at.member.toString(), paid.required("receipt").text("member_id"))
                assertEquals("PRIORITY", paid.required("receipt").text("split_by"))
                assertEquals(1, events(at, "SUCCESS", "suspense.approve_resolution"))
            }

        @Test
        fun `the person who asks may say what the money pays`(): Unit =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val item = receipts.unknown(at.receiver, at.bank, "500")

                fun parts(amount: String) =
                    "parts" to
                        listOf(
                            mapOf("type" to "LOAN", "reference" to "LOAN-1", "amount" to amount),
                        )
                receipts
                    .resolve(at.maker, item, at.member, parts("301"))
                    .refused(422, "payments.split_obligation_exceeded")
                val asked = receipts.resolve(at.maker, item, at.member, parts("100")).expect(201)
                assertEquals("100.00", asked.required("parts").single().text("amount"))
                receipts.decideSuspense(at.checker, asked.id(), "approve").expect(200)
                assertBalances(at, bank = "500", suspense = "0", held = "-400", income = "-100")
            }

        @Test
        fun `the whole of it may be held, and a request has at most fifty parts`(): Unit =
            with(requests) {
                val at = setting()
                fixture.owes(at.receiver, at.member, ObligationType.LOAN, "300")
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val part = mapOf("type" to "LOAN", "reference" to "LOAN-1", "amount" to "1")
                receipts
                    .resolve(at.maker, item, at.member, "parts" to List(51) { part })
                    .expect(400)
                val nothing = "parts" to emptyList<Any>()
                val asked = receipts.resolve(at.maker, item, at.member, nothing).expect(201)
                receipts.decideSuspense(at.checker, asked.id(), "approve").expect(200)
                assertBalances(at, bank = "500", suspense = "0", held = "-500", income = "0")
            }

        @Test
        fun `what was sent back is recorded after its account closed`(): Unit =
            with(requests) {
                val at = setting()
                val item = receipts.unknown(at.receiver, at.bank, "500")
                send(at.checker, "${ApiPaths.SETTLEMENT_ACCOUNTS}/${at.bank}/close").expect(200)
                val sent = arrayOf(*REFUND, "refund_reference" to "RV1")
                val asked = receipts.resolve(at.maker, item, null, *sent).expect(201)
                receipts.decideSuspense(at.checker, asked.id(), "approve").expect(200)
                assertBalances(at, bank = "0", suspense = "0", held = "0", income = "0")
            }

        @Test
        fun `money that was sent back leaves the account it came to`(): Unit =
            with(requests) {
                val at = setting()
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val asked =
                    receipts.resolve(at.maker, item, null, *REFUND, "refund_reference" to " rv1 ")
                val id = asked.expect(201).id()
                receipts.decideSuspense(at.checker, id, "approve").expect(200)
                assertBalances(at, bank = "0", suspense = "0", held = "0", income = "0")
                assertEquals("REFUNDED", item(at, item).required("item").text("status"))
                val receipt = get(at.maker, ApiPaths.RECEIPTS).expect(200).required("items").first()
                assertEquals("REVERSED", receipt.text("status"))
                receipts
                    .resolve(at.maker, item, at.member)
                    .refused(409, "payments.suspense_wrong_status")
            }

        @Test
        fun `a request says one thing, with a reason, and one waits at a time`(): Unit =
            with(requests) {
                val at = setting()
                receipts
                    .record(at.receiver, at.bank, null, "5", "split" to split(held = "5"))
                    .refused(422, "payments.split_without_member")
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val invalid = "payments.suspense_resolution_invalid"
                val parts = split(Triple("LOAN", "LOAN-1", "1")).getValue("parts")
                listOf(
                    arrayOf<Pair<String, Any?>>("member_id" to null),
                    arrayOf("refund_reference" to "RV1"),
                    arrayOf("kind" to "REFUND", "refund_reference" to "RV1"),
                    REFUND,
                    arrayOf(*REFUND, "refund_reference" to "RV1", "parts" to parts),
                ).forEach { changes ->
                    receipts.resolve(at.maker, item, at.member, *changes).refused(422, invalid)
                }
                receipts
                    .resolve(at.maker, item, at.member, "reason" to " ")
                    .refused(422, "payments.reason_required")
                receipts.resolve(at.maker, item, uuidV7()).expect(404)
                receipts.resolve(at.maker, uuidV7(), at.member).expect(404)
                receipts.resolve(at.maker, item, at.member).expect(201)
                receipts
                    .resolve(at.checker, item, at.member)
                    .refused(409, "payments.suspense_resolution_already_requested")
            }

        @Test
        fun `a second person decides, and only who asked withdraws`(): Unit =
            with(requests) {
                val at = setting()
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val first = receipts.resolve(at.maker, item, at.member).expect(201).id()
                receipts.decideSuspense(at.maker, first, "approve").refused(403, SELF)
                receipts.decideSuspense(at.maker, first, "reject", "No").refused(403, SELF)
                receipts
                    .decideSuspense(at.checker, first, "withdraw")
                    .refused(403, "payments.suspense_resolution_not_requester")
                assertEquals(3, events(at, "DENIED", "suspense.%"))
                receipts.decideSuspense(at.checker, first, "reject", "Not theirs").expect(200)
                receipts
                    .decideSuspense(at.checker, first, "approve")
                    .refused(409, "payments.suspense_resolution_not_pending")
                val second = receipts.resolve(at.maker, item, at.member).expect(201).id()
                receipts.decideSuspense(at.maker, second, "withdraw").expect(200)

                fixture.payouts.tills.payments.switchOff(
                    at.receiver.tenant,
                    "require_maker_checker_for_suspense_resolutions",
                )
                val third = receipts.resolve(at.maker, item, at.member).expect(201).id()
                val done = receipts.decideSuspense(at.maker, third, "approve").expect(200)
                assertEquals("true", done.text("self_approved"))
                val list =
                    get(at.maker, "${ApiPaths.SUSPENSE_RESOLUTIONS}?status=APPROVED").expect(200)
                assertEquals(listOf(third), list.required("items").toList().map { it.id() })
            }

        @Test
        fun `a receipt recorded by mistake is undone from suspense, not while settled`(): Unit =
            with(requests) {
                val at = setting()
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val receipt = UUID.fromString(item(at, item).required("item").text("receipt_id"))
                val settling = receipts.resolve(at.maker, item, at.member).expect(201).id()
                receipts.requestReversal(at.maker, receipt).refused(409, WAITING)
                receipts.decideSuspense(at.maker, settling, "withdraw").expect(200)
                val open = receipts.requestReversal(at.maker, receipt).expect(201).id()
                receipts
                    .resolve(at.maker, item, at.member)
                    .refused(409, "payments.receipt_reversal_already_requested")
                receipts.decide(at.checker, open, "approve").expect(200)
                assertEquals("REVERSED", item(at, item).required("item").text("status"))
                assertBalances(at, bank = "0", suspense = "0", held = "0", income = "0")
            }

        @Test
        fun `what waits past its last day is brought to management once`(): Unit =
            with(requests) {
                val at = setting()
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val other = receipts.unknown(at.receiver, at.bank, "70", "reference" to "FT2")
                val today = at.receiver.payer.society.today
                val escalation = context.getBean(SuspenseEscalation::class.java)
                assertEquals(0, escalation.escalate(at.receiver.tenant.id), "no last day is stated")
                backdate(item, today, lastDay = today.minusDays(1))
                backdate(other, today, lastDay = today)
                assertEquals(1, escalation.escalate(at.receiver.tenant.id))
                assertEquals(0, escalation.escalate(at.receiver.tenant.id), "it is marked once")

                fun listed(query: String) =
                    get(at.maker, "${ApiPaths.SUSPENSE_ITEMS}?$query")
                        .expect(200)
                        .required("items")
                        .toList()
                        .map { it.id() }
                assertEquals(listOf(item), listed("escalated=true"))
                assertEquals(listOf(other), listed("escalated=false"))
                assertEquals(listOf(item, other), listed("status=OPEN"))
                assertEquals(setOf(item, other), listed("overdue_on=${today.format(DAY)}").toSet())
                assertEquals(
                    today.format(DAY),
                    item(at, item).required("item").text("escalated_on"),
                )
                get(at.maker, "${ApiPaths.SUSPENSE_ITEMS}?overdue_on=2026-01-01").expect(400)
            }

        @Test
        fun `a branch-scoped person sees and settles only what came to their branch`(): Unit =
            with(requests) {
                val at = setting()
                val tenant = at.receiver.tenant
                val item = receipts.unknown(at.receiver, at.bank, "500")
                val asked = receipts.resolve(at.maker, item, at.member).expect(201).id()
                val people = fixture.payouts.tills.payments
                val person = people.outsider()
                people.grant(
                    tenant,
                    person,
                    PaymentPermissions.SUSPENSE_RESOLVE,
                    PaymentPermissions.SUSPENSE_APPROVE,
                    branch = at.receiver.otherBranch,
                )
                val caller = Caller(tenant.id, person, at.receiver.otherBranch)
                listOf(ApiPaths.SUSPENSE_ITEMS, ApiPaths.SUSPENSE_RESOLUTIONS).forEach { path ->
                    assertEquals("0", get(caller, path).expect(200).total())
                }
                get(caller, "${ApiPaths.SUSPENSE_ITEMS}?branch_id=${tenant.branch}").expect(403)
                get(caller, "${ApiPaths.SUSPENSE_ITEMS}/$item").expect(403)
                receipts.resolve(caller, item, at.member).expect(403)
                receipts.decideSuspense(caller, asked, "approve").expect(403)
                get(Caller(tenant.id, people.outsider()), ApiPaths.SUSPENSE_ITEMS).expect(403)
            }

        @Test
        fun `the export holds the reasons, and erasure overwrites them`() {
            val at = setting()
            val item = receipts.unknown(at.receiver, at.bank, "500")
            with(requests) {
                val id = receipts.resolve(at.maker, item, at.member).expect(201).id()
                receipts.decideSuspense(at.checker, id, "reject", "Not theirs").expect(200)
            }
            val data = context.getBean(JooqSuspensePersonalData::class.java)
            val tenant = at.receiver.tenant
            assertEquals(
                listOf("They showed the slip", "Not theirs"),
                data.of(tenant.id, at.member).single().notes,
            )
            context.getBean(TransactionTemplate::class.java).executeWithoutResult {
                data.erase(tenant.id, at.member, tenant.maker)
            }
            assertEquals(
                listOf("[erased]", "[erased]"),
                data.of(tenant.id, at.member).single().notes,
            )
            assertEquals(
                at.member,
                dsl
                    .selectFrom(SUSPENSE_RESOLUTION)
                    .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(tenant.id))
                    .fetchSingle()
                    .memberId,
            )
        }

        private fun setting(): Setting {
            val receiver = fixture.receiver()
            return Setting(
                receiver,
                receipts.bank(receiver),
                fixture.payouts.member(receiver.payer, "M-0001"),
            )
        }

        private fun item(
            at: Setting,
            id: UUID,
        ): JsonNode = with(requests) { get(at.maker, "${ApiPaths.SUSPENSE_ITEMS}/$id").expect(200) }

        /** Has [item] be ten days old, to be escalated after [lastDay], as the table's owner. */
        private fun backdate(
            item: UUID,
            today: LocalDate,
            lastDay: LocalDate,
        ) {
            database.ownerDsl
                .update(SUSPENSE_ITEM)
                .set(SUSPENSE_ITEM.OPENED_ON, today.minusDays(10))
                .set(SUSPENSE_ITEM.RESOLVE_BY, today.minusDays(5))
                .set(SUSPENSE_ITEM.ESCALATE_ON, lastDay)
                .where(SUSPENSE_ITEM.ID.eq(item))
                .execute()
        }

        /** The clearing account is always empty: money is where it is or where it waits. */
        private fun assertBalances(
            at: Setting,
            bank: String,
            suspense: String,
            held: String,
            income: String,
        ) {
            val receiver = at.receiver
            assertEquals(
                listOf(bank, suspense, held, income, "0"),
                listOf(
                    receiver.payer.bank,
                    receiver.suspense,
                    receiver.held,
                    receiver.income,
                    receiver.clearing,
                ).map { fixture.payouts.balance(receiver.payer, it).toPlainString() },
            )
        }

        private fun events(
            at: Setting,
            outcome: String,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(at.receiver.tenant.id)
                    .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                    .and(AUDIT_EVENT.ACTION.like(action)),
            )

        private fun JsonNode.total(): String = required("page").text("total_items")

        private companion object {
            val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
            val REFUND = arrayOf<Pair<String, Any?>>("kind" to "REFUND", "member_id" to null)
            const val SELF = "payments.suspense_resolution_self_decision"
            const val WAITING = "payments.suspense_resolution_already_requested"
        }
    }

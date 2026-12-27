package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqTellerPersonalData
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.teller.TakeCash
import com.finaxis.platform.payments.application.teller.TellerPayoutService
import com.finaxis.platform.payments.application.teller.TellerReceiptService
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Table
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a teller's act leaves behind (#578): the books and the till move together, once. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class TellerEffectsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val teller = TellerRequests(requests, fixture)

        @Test
        fun `cash is taken with everything it posts, once`() {
            val at = fixture.receiver()
            val session = teller.open(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.LOAN, "300")
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    take(at, session, member) { error("The last step failed.") }
                }
            }
            assertEquals("0", held(at))
            // The cash, the loan's part and what is held.
            val effects = mapOf("journal_entry" to 3L, "receipt" to 1L, "till_movement" to 1L)
            atomicity(at).assertLeavesNoTrace(effects) { take(at, session, member) }
            atomicity(at).assertLeavesNoTrace(emptyMap()) { take(at, session, member) }
            assertEquals("400", held(at))
        }

        @Test
        fun `cash is paid with its posting, once`() {
            val at = fixture.receiver()
            val session = teller.open(at)
            fixture.payouts.tills.stock(at.payer.society.till, "500")
            val member = fixture.payouts.member(at.payer, "M-0001")
            val payout = teller.payout(at.payer, member, "300")
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    pay(at, session, payout) { error("The last step failed.") }
                }
            }
            assertEquals("500", held(at))
            val effects = mapOf("journal_entry" to 1L, "paid" to 1L, "till_movement" to 1L)
            atomicity(at).assertLeavesNoTrace(effects) { pay(at, session, payout) }
            atomicity(at).assertLeavesNoTrace(emptyMap()) { pay(at, session, payout) }
            assertEquals("200", held(at))
        }

        @Test
        fun `the export tells why an amount was refused, and erasure leaves that out`() {
            val at = fixture.receiver()
            val member = fixture.payouts.member(at.payer, "M-0001")
            rejected(at, member, "It is not her money")
            val data = context.getBean(JooqTellerPersonalData::class.java)
            assertEquals(
                listOf("It is not her money"),
                data.of(at.tenant.id, member).single().notes,
            )
            context.getBean(TransactionTemplate::class.java).executeWithoutResult {
                data.erase(at.tenant.id, member, at.tenant.maker)
            }
            assertEquals(listOf("[erased]"), data.of(at.tenant.id, member).single().notes)
        }

        private fun rejected(
            at: Receiver,
            member: UUID,
            reason: String,
        ) {
            val now = OffsetDateTime.now()
            dsl
                .insertInto(TELLER_APPROVAL)
                .set(TELLER_APPROVAL.ORGANISATION_ID, at.tenant.id)
                .set(TELLER_APPROVAL.TILL_SESSION_ID, teller.open(at))
                .set(TELLER_APPROVAL.OPERATION, "RECEIPT")
                .set(TELLER_APPROVAL.MEMBER_ID, member)
                .set(TELLER_APPROVAL.AMOUNT, BigDecimal.TEN)
                .set(TELLER_APPROVAL.CURRENCY_CODE, "KES")
                .set(TELLER_APPROVAL.STATUS, "REJECTED")
                .set(TELLER_APPROVAL.PROPOSED_BY, at.tenant.checker)
                .set(TELLER_APPROVAL.PROPOSED_AT, now)
                .set(TELLER_APPROVAL.DECIDED_BY, at.tenant.maker)
                .set(TELLER_APPROVAL.DECIDED_AT, now)
                .set(TELLER_APPROVAL.DECISION_REASON, reason)
                .set(TELLER_APPROVAL.CREATED_AT, now)
                .set(TELLER_APPROVAL.UPDATED_AT, now)
                .execute()
        }

        /** Takes 400 in a posting transaction of its own, as the route does, then [last]. */
        private fun take(
            at: Receiver,
            session: UUID,
            member: UUID,
            last: () -> Unit = {},
        ) {
            context.getBean(PostingTransactionBoundary::class.java).execute("Taking cash") {
                context.getBean(TellerReceiptService::class.java).record(
                    PaymentActor(at.tenant.checker, at.tenant.id),
                    TakeCash(
                        sessionId = session,
                        memberId = member,
                        amount = BigDecimal("400"),
                        reference = "S1",
                        payerReference = null,
                        split = null,
                        approvalId = null,
                    ),
                )
                last()
            }
        }

        /** Pays [payout] in a posting transaction of its own, then [last]. */
        private fun pay(
            at: Receiver,
            session: UUID,
            payout: UUID,
            last: () -> Unit = {},
        ) {
            context.getBean(PostingTransactionBoundary::class.java).execute("Paying cash") {
                context
                    .getBean(TellerPayoutService::class.java)
                    .pay(PaymentActor(at.tenant.checker, at.tenant.id), session, payout, null)
                last()
            }
        }

        private fun held(at: Receiver): String =
            dsl
                .fetchSingle(TILL, TILL.ID.eq(at.payer.society.till))
                .cashBalance!!
                .stripTrailingZeros()
                .toPlainString()

        private fun atomicity(at: Receiver): FinancialTransactionAtomicityFixture {
            val tenant = at.tenant.id
            return FinancialTransactionAtomicityFixture(
                dsl,
                context.getBean(PlatformTransactionManager::class.java),
                listOf(
                    probe("journal_entry", JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant)),
                    probe("receipt", RECEIPT, RECEIPT.ORGANISATION_ID.eq(tenant)),
                    probe("till_movement", TILL_MOVEMENT, TILL_MOVEMENT.ORGANISATION_ID.eq(tenant)),
                    probe(
                        "paid",
                        PAYOUT_INSTRUCTION,
                        PAYOUT_INSTRUCTION.ORGANISATION_ID
                            .eq(tenant)
                            .and(PAYOUT_INSTRUCTION.STATUS.eq("CONFIRMED")),
                    ),
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )
        }

        private fun probe(
            name: String,
            table: Table<*>,
            rows: Condition,
        ) = AtomicityProbe(name) { it.fetchCount(table, rows).toLong() }
    }

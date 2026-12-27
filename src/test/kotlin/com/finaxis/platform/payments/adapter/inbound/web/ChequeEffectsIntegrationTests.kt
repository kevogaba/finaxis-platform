package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.payments.ChequeFixture
import com.finaxis.platform.payments.ChequeFixture.Drawer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.ChequeRequests.Accounts
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqChequePersonalData
import com.finaxis.platform.payments.application.cheque.ChequeBouncing
import com.finaxis.platform.payments.application.cheque.ReceiveCheque
import com.finaxis.platform.payments.application.cheque.ReceivedChequeService
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.ChequeBounceReason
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** What a cheque leaves behind (#580): whole postings, its export and what erasure keeps. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class ChequeEffectsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = ChequeFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val cheques = ChequeRequests(requests, context)

        @Test
        fun `each step of a cheque is written with everything it posts, or not at all`() {
            val at = fixture.society()
            val accounts = cheques.accounts(at)
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            val arrived = mapOf("journal_entry" to 1L, "receipt" to 1L, "cheque" to 1L)
            assertAtomic(at, arrived) { last -> receive(at, accounts, member, last) }
            atomicity(at).assertLeavesNoTrace(emptyMap()) { receive(at, accounts, member) }
            // The two steps into the bank, and what is held for the member.
            val cleared =
                mapOf("journal_entry" to 3L, "receipt_allocation" to 1L, "answered" to 1L)
            val first = only(at)
            assertAtomic(at, cleared) { last ->
                run(last) { bean<ReceivedChequeService>().clear(actor(at.tenant.maker, at), first) }
            }
        }

        @Test
        fun `a cheque that bounces is undone with its journal, or not at all`() {
            val at = fixture.society()
            val accounts = cheques.accounts(at)
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            receive(at, accounts, member)
            val cheque = only(at)
            val bounced = mapOf("journal_entry" to 1L, "answered" to 1L)
            assertAtomic(at, bounced) { last ->
                run(last) {
                    bean<ChequeBouncing>().bounce(
                        actor(at.tenant.checker, at),
                        cheque,
                        ChequeBounceReason.OTHER,
                    )
                }
            }
        }

        @Test
        fun `the export names the drawer, and erasure leaves the cheque without one`() {
            val at = fixture.society()
            val accounts = cheques.accounts(at)
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            with(requests) {
                val id = cheques.receive(at, accounts, member).expect(201).id()
                cheques.bounce(at.payer.checker(), id).expect(200)
            }
            val personal = bean<JooqChequePersonalData>()

            fun stated() =
                TenantDataScope.within(at.tenant.id) { personal.of(at.tenant.id, member).single() }
            val before = stated()
            assertEquals(listOf("BOUNCED", ChequeRequests.DRAWER), before.notes)
            assertEquals(BigDecimal("25.00"), before.balance)
            bean<TransactionTemplate>().executeWithoutResult {
                personal.erase(at.tenant.id, member, at.tenant.maker)
            }
            val stored = dsl.fetchSingle(CHEQUE, CHEQUE.ORGANISATION_ID.eq(at.tenant.id))
            assertNull(stored.drawerEnc)
            assertEquals("000123", stored.chequeNumber)
            assertEquals(listOf("BOUNCED"), stated().notes)
        }

        @Test
        fun `a cheque that cleared for a former member is still in their export and erasure`() {
            val at = fixture.society()
            val accounts = cheques.accounts(at)
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            with(requests) {
                val id = cheques.receive(at, accounts, member).expect(201).id()
                dsl
                    .update(MEMBER)
                    .set(MEMBER.STATUS, "EXITED")
                    .set(MEMBER.ADMITTED_ON, at.payer.society.today)
                    .set(MEMBER.EXITED_ON, at.payer.society.today)
                    .where(MEMBER.ID.eq(member))
                    .execute()
                cheques.act(at.payer.maker(), id, "clear").expect(200)
            }
            assertNull(dsl.fetchSingle(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id)).memberId)
            // The money turns out to be somebody else's. Who drew the cheque is no fact about them.
            val other = fixture.receipts.payouts.member(at.payer, "M-0002")
            giveTo(at, other)
            val personal = bean<JooqChequePersonalData>()
            assertEquals(
                emptyList(),
                TenantDataScope.within(at.tenant.id) { personal.of(at.tenant.id, other) },
            )
            assertEquals(
                listOf("CLEARED", ChequeRequests.DRAWER),
                TenantDataScope
                    .within(at.tenant.id) { personal.of(at.tenant.id, member).single() }
                    .notes,
            )
            bean<TransactionTemplate>().executeWithoutResult {
                personal.erase(at.tenant.id, member, at.tenant.maker)
            }
            assertNull(dsl.fetchSingle(CHEQUE, CHEQUE.ORGANISATION_ID.eq(at.tenant.id)).drawerEnc)
        }

        /** Two people find that what waits in suspense is [member]'s. */
        private fun giveTo(
            at: Drawer,
            member: UUID,
        ) = with(requests) {
            val item =
                get(at.payer.maker(), "${ApiPaths.SUSPENSE_ITEMS}?status=OPEN")
                    .expect(200)
                    .required("items")
                    .single()
                    .id()
            val receipts = ReceiptRequests(requests)
            val asked = receipts.resolve(at.payer.maker(), item, member).expect(201).id()
            receipts.decideSuspense(at.payer.checker(), asked, "approve").expect(200)
        }

        /** Requires that [act] leaves [effects], and nothing when it fails at its last step. */
        private fun assertAtomic(
            at: Drawer,
            effects: Map<String, Long>,
            act: (() -> Unit) -> Unit,
        ) {
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    act { error("The last step failed.") }
                }
            }
            atomicity(at).assertLeavesNoTrace(effects) { act {} }
        }

        private fun receive(
            at: Drawer,
            accounts: Accounts,
            member: UUID,
            last: () -> Unit = {},
        ) = run(last) {
            bean<ReceivedChequeService>().receive(
                actor(at.tenant.maker, at),
                ReceiveCheque(
                    clearingAccountId = accounts.waiting,
                    bankAccountId = accounts.bank,
                    memberId = member,
                    amount = BigDecimal("100"),
                    number = "77",
                    bankCode = "01",
                    chequeDate = at.payer.society.today,
                    drawer = null,
                ),
            )
        }

        /** Runs [act] in a posting transaction of its own, as the route does, then [last]. */
        private fun run(
            last: () -> Unit,
            act: () -> Unit,
        ) {
            bean<PostingTransactionBoundary>().execute("A step of a cheque") {
                act()
                last()
            }
        }

        private fun only(at: Drawer): UUID =
            dsl.fetchSingle(CHEQUE, CHEQUE.ORGANISATION_ID.eq(at.tenant.id)).id!!

        private fun actor(
            person: UUID,
            at: Drawer,
        ) = PaymentActor(person, at.tenant.id)

        private fun atomicity(at: Drawer): FinancialTransactionAtomicityFixture {
            val tenant = at.tenant.id
            return FinancialTransactionAtomicityFixture(
                dsl,
                bean<PlatformTransactionManager>(),
                listOf(
                    probe("journal_entry", JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant)),
                    probe("receipt", RECEIPT, RECEIPT.ORGANISATION_ID.eq(tenant)),
                    probe(
                        "receipt_allocation",
                        RECEIPT_ALLOCATION,
                        RECEIPT_ALLOCATION.ORGANISATION_ID.eq(tenant),
                    ),
                    probe("cheque", CHEQUE, CHEQUE.ORGANISATION_ID.eq(tenant)),
                    probe(
                        "answered",
                        CHEQUE,
                        CHEQUE.ORGANISATION_ID.eq(tenant).and(CHEQUE.SETTLED_ON.isNotNull),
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

        private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)
    }

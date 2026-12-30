package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_ALLOCATION
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqReceiptPersonalData
import com.finaxis.platform.payments.application.payout.PayoutExitClearance
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.receipt.ReceiptService
import com.finaxis.platform.payments.application.receipt.RecordReceipt
import com.finaxis.platform.payments.application.suspense.SuspenseService
import com.finaxis.platform.segregation.ResourceKind
import com.finaxis.platform.segregation.StatementResourceSeeder
import org.jooq.DSLContext
import org.jooq.JSONB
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
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a receipt leaves behind (#573): one posting, what holds an exit, and what erasure keeps. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class ReceiptEffectsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)

        @Test
        fun `a receipt is written with everything it posts, once`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.LOAN, "300")
            // The money, the loan's part and what is held.
            val effects = mapOf("journal_entry" to 3L, "receipt" to 1L, "receipt_allocation" to 2L)
            val first = mutableSetOf<UUID>()
            atomicity(at).run {
                assertLeavesNoTrace(effects) { first += record(at, bank, member) }
                assertLeavesNoTrace(emptyMap()) { first += record(at, bank, member) }
            }
            assertEquals(1, first.size)
        }

        @Test
        fun `a receipt that fails at the end leaves nothing`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.LOAN, "300")
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    record(at, bank, member) { error("The last step failed.") }
                }
            }
        }

        @Test
        fun `money goes into suspense and out of it whole, or not at all`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            val opened =
                mapOf(
                    "journal_entry" to 2L,
                    "receipt" to 1L,
                    "suspense_item" to 1L,
                    "still in suspense" to 1L,
                )
            atomicity(at).assertLeavesNoTrace(opened) { record(at, bank, null) }
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    record(at, bank, null, "FT2") { error("The last step failed.") }
                }
            }
            val item =
                dsl
                    .selectFrom(SUSPENSE_ITEM)
                    .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(at.tenant.id))
                    .fetchSingle()
                    .id!!
            val said =
                with(requests) {
                    receipts.resolve(at.payer.maker(), item, member).expect(201).id()
                }
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    approve(at, said) { error("The last step failed.") }
                }
            }
            // The release and what is held for the member.
            val settled =
                mapOf(
                    "journal_entry" to 2L,
                    "receipt_allocation" to 1L,
                    "still in suspense" to -1L,
                )
            atomicity(at).assertLeavesNoTrace(settled) { approve(at, said) }
            // A repeat finds it decided, and posts nothing.
            atomicity(at).assertLeavesNoTrace(emptyMap()) {
                assertFailsWith<ConflictException> { approve(at, said) }
            }
        }

        @Test
        fun `an exit waits for held money and for a receipt that waits to be undone`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.LOAN, "300")
            with(requests) {
                val id = receipts.record(at, bank, member, "300").expect(201).receipt()
                assertEquals(emptySet(), blockers(at, member))
                val request = receipts.requestReversal(at.payer.maker(), id).expect(201).id()
                assertEquals(setOf("receipt_reversal_pending"), blockers(at, member))
                receipts.decide(at.payer.maker(), request, "withdraw").expect(200)
                assertEquals(emptySet(), blockers(at, member))

                fixture.product(ObligationType.LOAN).owed -= member
                receipts
                    .record(at, bank, member, "50", "reference" to "FT2")
                    .expect(201)
                assertEquals(setOf("money_held"), blockers(at, member))
            }
        }

        @Test
        fun `a receipt that a statement proves waits in suspense when it is undone`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            val other = fixture.payouts.member(at.payer, "M-0002")
            with(requests) {
                val id = receipts.record(at, bank, member, "50").expect(201).receipt()
                val request = receipts.requestReversal(at.payer.maker(), id).expect(201).id()
                match(at, bank, id)
                val undone = receipts.decide(at.payer.checker(), request, "approve").expect(200)
                assertEquals("TO_SUSPENSE", undone.text("outcome"))
                assertEquals("-50", balance(at, at.suspense))
                assertEquals("0", balance(at, at.held))

                // The money did come, so it is given to its owner and never undone.
                receipts
                    .requestReversal(at.payer.maker(), id)
                    .refused(409, "payments.receipt_matched")
                val item =
                    get(at.payer.maker(), ApiPaths.SUSPENSE_ITEMS)
                        .expect(200)
                        .required("items")
                        .single()
                        .id()
                val said = receipts.resolve(at.payer.maker(), item, other).expect(201).id()
                receipts.decideSuspense(at.payer.checker(), said, "approve").expect(200)
                assertEquals("0", balance(at, at.suspense))
                assertEquals("-50", balance(at, at.held))
                assertEquals("50", balance(at, at.payer.bank))
            }
        }

        @Test
        fun `money given to its owner keeps what was typed while it named somebody else`() {
            val at = fixture.receiver()
            val member = fixture.payouts.member(at.payer, "M-0001")
            val other = fixture.payouts.member(at.payer, "M-0002")
            val item = takenBack(at, member)
            val waiting = holdings(at, member).single()
            assertEquals(listOf("Asha Mwangi", "Not theirs"), waiting.notes)
            assertEquals(listOf("HELD"), waiting.entries.map { it.type })
            assertEquals(at.payer.society.today, waiting.closedOn)
            with(requests) {
                val said = receipts.resolve(at.payer.maker(), item, other).expect(201).id()
                receipts.decideSuspense(at.payer.checker(), said, "approve").expect(200)
            }
            val before = holdings(at, member).single()
            assertEquals(listOf("Not theirs"), before.notes)
            assertEquals(1, before.entries.size)
            val owner = holdings(at, other).single()
            assertEquals(listOf("Asha Mwangi"), owner.notes)
            assertEquals(1, owner.entries.size)
            assertNull(owner.closedOn)

            erase(at, member)
            assertEquals(listOf("[erased]"), holdings(at, member).single().notes)
            assertEquals(listOf("Asha Mwangi"), holdings(at, other).single().notes)
        }

        @Test
        fun `who money was taken back from can be erased while it waits`() {
            val at = fixture.receiver()
            val member = fixture.payouts.member(at.payer, "M-0001")
            takenBack(at, member)
            erase(at, member)
            assertEquals(listOf("[erased]"), holdings(at, member).single().notes)
        }

        @Test
        fun `the export holds what was typed, and erasure leaves the money only`() {
            val at = fixture.receiver()
            val bank = receipts.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            with(requests) {
                val id =
                    receipts
                        .record(at, bank, member, "50", "payer_reference" to "Asha Mwangi")
                        .expect(201)
                        .receipt()
                val request =
                    receipts.requestReversal(at.payer.maker(), id, "Typed twice").expect(201).id()
                receipts.decide(at.payer.checker(), request, "reject", "It is right").expect(200)
            }
            val before = holdings(at, member).single()
            assertEquals("R00000001", before.accountNumber)
            assertEquals(listOf("Asha Mwangi", "Typed twice", "It is right"), before.notes)
            assertEquals(listOf("HELD"), before.entries.map { it.type })

            erase(at, member)
            val stored =
                dsl
                    .selectFrom(RECEIPT)
                    .where(RECEIPT.ORGANISATION_ID.eq(at.tenant.id))
                    .fetchSingle()
            assertNull(stored.payerReferenceEnc)
            assertEquals(0, stored.amount?.compareTo(BigDecimal("50")))
            val request =
                dsl
                    .selectFrom(RECEIPT_REVERSAL)
                    .where(RECEIPT_REVERSAL.ORGANISATION_ID.eq(at.tenant.id))
                    .fetchSingle()
            assertEquals("[erased]" to "[erased]", request.requestReason to request.decisionReason)
            val after = holdings(at, member).single()
            assertEquals(before.entries, after.entries)
            assertTrue(after.notes.all { it == "[erased]" })
        }

        /** Records 400 in a posting transaction of its own, as the route does, then [last]. */
        private fun record(
            at: Receiver,
            bank: UUID,
            member: UUID?,
            reference: String = "FT1",
            last: () -> Unit = {},
        ): UUID =
            bean<PostingTransactionBoundary>().execute("Recording a receipt") {
                val recorded =
                    bean<ReceiptService>().record(
                        PaymentActor(at.tenant.maker, at.tenant.id),
                        RecordReceipt(
                            settlementAccountId = bank,
                            memberId = member,
                            employerId = null,
                            amount = BigDecimal("400"),
                            reference = reference,
                            valueDate = null,
                            payerReference = null,
                            split = null,
                        ),
                    )
                last()
                recorded.receipt.id
            }

        /** Approves what was said of an item in a posting transaction of its own, then [last]. */
        private fun approve(
            at: Receiver,
            resolution: UUID,
            last: () -> Unit = {},
        ) {
            bean<PostingTransactionBoundary>().execute("Settling suspense") {
                bean<SuspenseService>().approve(
                    PaymentActor(at.tenant.checker, at.tenant.id),
                    resolution,
                )
                last()
            }
        }

        /** Has a receipt of [member] that a statement proves be undone; its item in suspense. */
        private fun takenBack(
            at: Receiver,
            member: UUID,
        ): UUID {
            val bank = receipts.bank(at)
            return with(requests) {
                val id =
                    receipts
                        .record(at, bank, member, "50", "payer_reference" to "Asha Mwangi")
                        .expect(201)
                        .receipt()
                val request =
                    receipts.requestReversal(at.payer.maker(), id, "Not theirs").expect(201).id()
                match(at, bank, id)
                receipts.decide(at.payer.checker(), request, "approve").expect(200)
                get(at.payer.maker(), ApiPaths.SUSPENSE_ITEMS)
                    .expect(200)
                    .required("items")
                    .single()
                    .id()
            }
        }

        private fun erase(
            at: Receiver,
            member: UUID,
        ) = bean<TransactionTemplate>().executeWithoutResult {
            bean<JooqReceiptPersonalData>().erase(at.tenant.id, member, at.tenant.maker)
        }

        /** What matching does with a statement (#579): names the receipt on its line. */
        private fun match(
            at: Receiver,
            bank: UUID,
            receipt: UUID,
        ) {
            val line =
                StatementResourceSeeder(dsl)
                    .seed(at.tenant.id, bank, profile(at), "FT1")
                    .getValue(ResourceKind.STATEMENT_LINE)
            dsl
                .update(STATEMENT_LINE)
                .set(STATEMENT_LINE.MATCH_STATUS, "MATCHED")
                .set(STATEMENT_LINE.RECEIPT_ID, receipt)
                .set(STATEMENT_LINE.MATCHED_AT, OffsetDateTime.now())
                .where(STATEMENT_LINE.ID.eq(line))
                .execute()
        }

        private fun balance(
            at: Receiver,
            account: UUID,
        ): String = fixture.payouts.balance(at.payer, account).toPlainString()

        private fun profile(at: Receiver): UUID {
            val now = OffsetDateTime.now()
            return dsl
                .insertInto(FILE_PROFILE)
                .set(FILE_PROFILE.ORGANISATION_ID, at.tenant.id)
                .set(FILE_PROFILE.CODE, "BANK")
                .set(FILE_PROFILE.NAME, "Bank")
                .set(FILE_PROFILE.KIND, "STATEMENT")
                .set(FILE_PROFILE.FORMAT, "CAMT_053")
                .set(FILE_PROFILE.DEFINITION, JSONB.jsonb("{}"))
                .set(FILE_PROFILE.STATUS, "ACTIVE")
                .set(FILE_PROFILE.CREATED_AT, now)
                .set(FILE_PROFILE.UPDATED_AT, now)
                .returning(FILE_PROFILE.ID)
                .fetchSingle()
                .id!!
        }

        private fun holdings(
            at: Receiver,
            member: UUID,
        ): List<MemberHolding> =
            TenantDataScope.within(at.tenant.id) {
                bean<JooqReceiptPersonalData>().of(at.tenant.id, member)
            }

        private fun blockers(
            at: Receiver,
            member: UUID,
        ): Set<String> =
            bean<PayoutExitClearance>().blockers(
                MemberExitFacts(
                    organisationId = at.tenant.id,
                    memberId = member,
                    exitId = uuidV7(),
                    homeBranchId = at.tenant.branch,
                    kind = MemberExitKind.VOLUNTARY,
                    effectiveOn = at.payer.society.today,
                    noticeGivenOn = at.payer.society.today,
                ),
            )

        private fun atomicity(at: Receiver) =
            FinancialTransactionAtomicityFixture(
                dsl,
                bean<PlatformTransactionManager>(),
                listOf(
                    AtomicityProbe("journal_entry") {
                        it
                            .fetchCount(
                                JOURNAL_ENTRY,
                                JOURNAL_ENTRY.ORGANISATION_ID.eq(at.tenant.id),
                            ).toLong()
                    },
                    AtomicityProbe("receipt") {
                        it
                            .fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id))
                            .toLong()
                    },
                    AtomicityProbe("receipt_allocation") {
                        it
                            .fetchCount(
                                RECEIPT_ALLOCATION,
                                RECEIPT_ALLOCATION.ORGANISATION_ID.eq(at.tenant.id),
                            ).toLong()
                    },
                    AtomicityProbe("suspense_item") {
                        it
                            .fetchCount(
                                SUSPENSE_ITEM,
                                SUSPENSE_ITEM.ORGANISATION_ID.eq(at.tenant.id),
                            ).toLong()
                    },
                    AtomicityProbe("still in suspense") {
                        it
                            .fetchCount(
                                SUSPENSE_ITEM,
                                SUSPENSE_ITEM.ORGANISATION_ID
                                    .eq(at.tenant.id)
                                    .and(SUSPENSE_ITEM.STATUS.eq("OPEN")),
                            ).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        private fun JsonNode.receipt(): UUID = required("receipt").id()

        private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)
    }

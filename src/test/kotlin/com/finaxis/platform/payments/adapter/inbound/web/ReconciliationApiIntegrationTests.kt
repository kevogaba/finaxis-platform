package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.application.reconciliation.ReconciliationDaily
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the statements and the books do not agree on (#579, ADR 0067 M13): how each exception is
 * settled, by whom, and what is refused.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class ReconciliationApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val owner: IsolatedPostgresDatabase,
        private val daily: ReconciliationDaily,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val ledger = JournalSchemaFixture(dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)
        private val statements = StatementRequests(requests, context)

        @Test
        fun `whoever had a part in the money may not settle it, and the refusal is recorded`() {
            val at = fixture.receiver()
            val (_, exception) = different(at)
            with(requests) {
                val maker = at.payer.maker()
                statements.resolve(maker, exception, "ACCEPTED").refused(403, NOT_INDEPENDENT)
                assertEquals(1, statements.exceptions(maker).size)
                val refused = audited(at, "DENIED").single()
                assertTrue(NOT_INDEPENDENT in refused)

                val settled =
                    statements.resolve(at.payer.checker(), exception, "ACCEPTED").expect(200)
                assertEquals("RESOLVED", settled.text("status"))
                assertTrue(settled.required("resolution_note").isNull)
                assertEquals("false", settled.text("independence_waived"))
                assertTrue(audited(at, "SUCCESS").none { StatementRequests.NOTE in it })
                val read = "${ApiPaths.RECONCILIATION_EXCEPTIONS}/$exception"
                val kept = get(maker, read).expect(200)
                val note = kept.required("exception").text("resolution_note")
                assertEquals(StatementRequests.NOTE, note)
                assertEquals("FT1", kept.required("line").text("reference"))
                statements
                    .resolve(at.payer.checker(), exception, "ACCEPTED")
                    .refused(409, "payments.reconciliation_already_resolved")
            }
        }

        @Test
        fun `a tenant that switched independence off lets them, and says so`() {
            val at = fixture.receiver()
            val (_, exception) = different(at)
            fixture.payouts.tills.payments.switchOff(
                at.tenant,
                "require_maker_checker_for_payment_exceptions",
            )
            with(requests) {
                val settled =
                    statements.resolve(at.payer.maker(), exception, "ACCEPTED").expect(200)
                assertEquals("true", settled.text("independence_waived"))
                assertTrue("independenceWaived" in audited(at, "SUCCESS").single())
            }
        }

        @Test
        fun `a receipt of the wrong amount is undone, and its line brings the money anew`() {
            val at = fixture.receiver()
            val (import, exception) = different(at)
            with(requests) {
                val open = statements.exceptions(at.payer.maker()).single()
                assertEquals("AMOUNT_DIFFERS", open.text("reason"))
                val receipt = UUID.fromString(open.text("record_id"))
                val third = third(at)
                statements
                    .resolve(third, exception, "REVERSED")
                    .refused(409, "payments.reconciliation_not_reversed")
                val request =
                    receipts.requestReversal(at.payer.maker(), receipt).expect(201).id()
                receipts.decide(at.payer.checker(), request, "approve").expect(200)
                statements.resolve(third, exception, "REVERSED").expect(200)
                statements.match(at, import)
                assertEquals("60", balance(at, at.payer.bank))
                assertEquals("MATCHED", statements.status(at.payer.maker(), import))
            }
        }

        @Test
        fun `a bank charge is explained by the ordinary journal that records exactly it`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            val charge = line("FEE", "100.00", type = "DR", balance = "-100.00")
            val import = statements.import(at, bank, charge)
            val exceptions = statements.exceptions(at.payer.maker())
            // The line alone says why the balance differs, so nobody is asked twice.
            assertEquals(listOf("UNEXPLAINED_OUT"), exceptions.map { it.text("reason") })
            val exception = exceptions.single().id()
            val checker = at.payer.checker()
            with(requests) {
                statements
                    .resolve(checker, exception, "JOURNAL_POSTED")
                    .refused(422, "payments.reconciliation_resolution_invalid")
                statements
                    .resolve(checker, exception, "JOURNAL_POSTED", "journal_id" to import)
                    .refused(422, "payments.reconciliation_journal_unknown")
                val wrong = journal(at, debit = at.payer.bank, credit = at.income)
                statements
                    .resolve(checker, exception, "JOURNAL_POSTED", "journal_id" to wrong)
                    .refused(409, "payments.reconciliation_journal_mismatch")
                val right = journal(at, debit = at.income, credit = at.payer.bank)
                statements
                    .resolve(checker, exception, "JOURNAL_POSTED", "journal_id" to right)
                    .expect(200)
                val status = statements.statuses(at.payer.maker(), import)
                assertEquals(mapOf("FEE" to "EXPLAINED"), status)
            }
        }

        @Test
        fun `a balance no line accounts for is an exception until a statement agrees`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            statements.import(at, bank, line("A1", "10.00", balance = "12.00"))
            val open = statements.exceptions(at.payer.maker()).single()
            assertEquals("BALANCE_DIFFERS", open.text("reason"))
            statements.import(at, bank, line("A2", "5.00", balance = "15.00"))
            assertEquals(emptyList(), statements.exceptions(at.payer.maker()))
            val kept = statements.exceptions(at.payer.maker(), "status=RESOLVED").single()
            assertEquals("MATCHED", kept.text("resolution"))
        }

        @Test
        fun `a line is never a record that moved money the other way, nor undone by a claim`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            with(requests) {
                val recorded =
                    receipts
                        .record(at, bank, member, "50", "reference" to "OTHER")
                        .expect(201)
                        .required("receipt")
                        .id()
                statements.import(at, bank, line("FEE", "5.00", type = "DR"))
                val exception =
                    statements
                        .exceptions(at.payer.maker())
                        .single { it.text("reason") == "UNEXPLAINED_OUT" }
                        .id()
                val record = mapOf("kind" to "RECEIPT", "record_id" to recorded)
                statements
                    .resolve(at.payer.checker(), exception, "MATCHED", "record" to record)
                    .refused(422, "payments.reconciliation_record_unknown")
                statements
                    .resolve(at.payer.checker(), exception, "REVERSED")
                    .refused(422, "payments.reconciliation_resolution_invalid")
            }
        }

        @Test
        fun `a recorded receipt no statement shows is an exception of its own`() {
            val at = fixture.receiver()
            val bank = statements.bank(at)
            val member = fixture.payouts.member(at.payer, "M-0001")
            with(requests) {
                receipts.record(at, bank, member, "50").expect(201)
                statements.import(at, bank, line("A1", "10.00"))
                val open = statements.exceptions(at.payer.maker()).single()
                assertEquals("NOT_ON_STATEMENT", open.text("reason"))
                // A later file that shows it settles the exception in nobody's name.
                statements.import(at, bank, line("FT1", "50.00"))
                assertEquals(emptyList(), statements.exceptions(at.payer.maker()))
                val kept = statements.exceptions(at.payer.maker(), "status=RESOLVED").single()
                assertEquals("MATCHED", kept.text("resolution"))
                assertTrue(kept.required("resolved_by").isNull)
            }
        }

        @Test
        fun `the nightly run brings one that waited too long to management, once`() {
            val at = fixture.receiver()
            val (_, exception) = different(at)
            val today = at.payer.society.today
            owner
                .ownerDsl
                .update(RECONCILIATION_EXCEPTION)
                .set(RECONCILIATION_EXCEPTION.OPENED_ON, today.minusDays(9))
                .set(RECONCILIATION_EXCEPTION.RESOLVE_BY, today.minusDays(7))
                .set(RECONCILIATION_EXCEPTION.ESCALATE_ON, today.minusDays(2))
                .where(RECONCILIATION_EXCEPTION.ID.eq(exception))
                .execute()
            repeat(2) { daily.run() }
            val listed =
                statements.exceptions(at.payer.maker(), "status=OPEN&escalated=true").single()
            assertEquals(exception, listed.id())
            val day = today.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))
            assertEquals(day, listed.text("escalated_on"))
            assertEquals("1", listed.text("row_version"))
            val overdue = "overdue_on=$day"
            assertEquals(1, statements.exceptions(at.payer.maker(), overdue).size)
        }

        @Test
        fun `only a holder of the code settles one, and another tenant finds nothing`() {
            val at = fixture.receiver()
            val (_, exception) = different(at)
            val nobody =
                Caller(
                    at.tenant.id,
                    fixture.payouts.tills.payments
                        .outsider(),
                )
            val other = fixture.receiver().payer.checker()
            val path = "${ApiPaths.RECONCILIATION_EXCEPTIONS}/$exception"
            with(requests) {
                get(nobody, ApiPaths.RECONCILIATION_EXCEPTIONS).expect(403)
                get(nobody, path).expect(403)
                statements.resolve(nobody, exception, "ACCEPTED").expect(403)
                get(other, path).expect(404)
                statements.resolve(other, exception, "ACCEPTED").expect(404)
                assertEquals(emptyList(), statements.exceptions(other))
                statements
                    .resolve(at.payer.checker(), exception, "ACCEPTED", "note" to " ")
                    .expect(422)
            }
        }

        /** A receipt of 50 that the statement shows as 60: the import and its exception. */
        private fun different(at: Receiver): Pair<UUID, UUID> =
            with(requests) {
                val bank = statements.bank(at)
                val member = fixture.payouts.member(at.payer, "M-0001")
                receipts.record(at, bank, member, "50").expect(201)
                val import =
                    statements.import(at, bank, line("FT1", "60.00", member = "M-0001"))
                import to statements.exceptions(at.payer.maker()).single().id()
            }

        /** Somebody who had no part in anything yet. */
        private fun third(at: Receiver): Caller {
            val person =
                fixture.payouts.tills.payments
                    .outsider()
            fixture.payouts.tills.payments.grant(
                at.tenant,
                person,
                PaymentPermissions.RECONCILIATION_RESOLVE,
            )
            return Caller(at.tenant.id, person, at.tenant.branch)
        }

        /** An ordinary journal of 100.00. */
        private fun journal(
            at: Receiver,
            debit: UUID,
            credit: UUID,
        ): UUID =
            ledger.insertBalancedJournal(
                JournalSchemaFixture.Tenant(
                    organisationId = at.tenant.id,
                    branchId = at.tenant.branch,
                    fiscalPeriodId =
                        dsl
                            .selectFrom(ACCOUNTING_FISCAL_PERIOD)
                            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(at.tenant.id))
                            .fetchSingle()
                            .id!!,
                    debitAccountId = debit,
                    creditAccountId = credit,
                ),
            )

        private fun audited(
            at: Receiver,
            outcome: String,
        ): List<String> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq("reconciliation_exception.resolve"))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                .fetch { it.metadataJsonb.toString() }

        private fun balance(
            at: Receiver,
            account: UUID,
        ): String = fixture.payouts.balance(at.payer, account).toPlainString()

        private companion object {
            const val NOT_INDEPENDENT = "payments.reconciliation_not_independent"
        }
    }

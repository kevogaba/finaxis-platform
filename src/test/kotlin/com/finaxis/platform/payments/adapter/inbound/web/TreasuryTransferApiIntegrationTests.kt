package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.TreasuryFixture
import com.finaxis.platform.payments.TreasuryFixture.Treasury
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqPaymentsClearingProof
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.treasury.TreasuryTransferMoving
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.TableField
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Full-stack proof of `/api/v1/treasury-transfers` (#576, ADR 0067 M10): money leaves one place
 * and is in transit until the other shows it, once, and what never arrived goes back.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList") // What Spring hands the test.
class TreasuryTransferApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val moving: TreasuryTransferMoving,
        private val proof: JooqPaymentsClearingProof,
        private val transactionManager: PlatformTransactionManager,
        private val jdbc: NamedParameterJdbcTemplate,
        context: ApplicationContext,
    ) {
        private val fixture = TreasuryFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `vault cash is in transit until the statement of the bank shows it, once`() =
            with(requests) {
                val at = fixture.treasury()
                val id = request(at, banking(at)).expect(201).id()
                act(at.maker(), id, "send").refused(409, NOT_APPROVED)
                act(at.checker(), id, "approve").expect(200)
                val line = fixture.line(at, at.bank, "600")
                show(at, id, line).refused(409, NOT_SENT)

                act(at.checker(), id, "send").refused(403, "payments.till_session_not_teller")
                val key = uuidV7()
                atomicity(at).assertLeavesNoTrace(SENDING) {
                    send(at.maker(), "$TRANSFERS/$id/send", key = key).expect(200)
                }
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    send(at.maker(), "$TRANSFERS/$id/send", key = key).expect(200)
                    act(at.maker(), id, "send").refused(409, NOT_APPROVED)
                }
                assertBooks(at, vault = "-600", transit = "600", bank = "0")
                assertEquals(BigDecimal("4400"), plain(at))

                show(at, id, line).expect(200)
                show(at, id, line).refused(409, NOT_SENT)
                assertBooks(at, vault = "-600", transit = "0", bank = "600")
                val received = get(at.maker(), "$TRANSFERS/$id").expect(200)
                assertEquals("RECEIVED", received.text("status"))
                assertEquals("MATCHED", dsl.fetchSingle(STATEMENT_LINE, lineIs(line)).matchStatus)
                val today = at.society.today
                assertEquals(0, proof.violations(at.tenant.id, today, today, LIMIT))
            }

        @Test
        fun `cash from the bank is in the vault once its holder counted all of it`() =
            with(requests) {
                val at = fixture.treasury()
                val id = approved(at, ends(at.bank to null, null to at.society.vault))
                act(at.maker(), id, "send", mapOf("external_reference" to "CHQ 001")).expect(200)
                assertBooks(at, vault = "0", transit = "600", bank = "-600")
                val counted = { amount: String -> mapOf("counted_amount" to amount) }
                act(at.checker(), id, "receive", counted("600.00"))
                    .refused(403, "payments.till_session_not_teller")
                act(at.maker(), id, "receive", counted("599.00"))
                    .refused(409, "payments.cash_transfer_miscounted")
                act(at.maker(), id, "receive", counted("600.00")).expect(200)
                assertBooks(at, vault = "600", transit = "0", bank = "-600")
                assertEquals(BigDecimal("5600"), plain(at))
            }

        @Test
        fun `only an unexplained line of that account and amount shows an arrival`() =
            with(requests) {
                val at = fixture.treasury()
                val id = sent(at, ends(at.bank to null, at.float to null))
                val other = fixture.treasury()
                listOf(
                    null,
                    uuidV7(),
                    fixture.line(other, other.float, "600"),
                    fixture.line(at, at.float, "599.99"),
                    fixture.line(at, at.float, "600", "OUT"),
                    fixture.line(at, at.bank, "600"),
                ).forEach { show(at, id, it).refused(409, NOT_SHOWN) }
                val line = fixture.line(at, at.float, "600")
                show(at, id, line).expect(200)
                val next = sent(at, ends(at.bank to null, at.float to null))
                show(at, next, line).refused(409, NOT_SHOWN)
            }

        @Test
        fun `what was sent goes back when somebody else calls it off`() =
            with(requests) {
                val at = fixture.treasury()
                val id = sent(at, banking(at))
                val why = mapOf("reason" to "The van came back")
                act(at.checker(), id, "cancel").expect(400)
                val cancelled = act(at.checker(), id, "cancel", why).expect(200)
                assertEquals("CANCELLED", cancelled.text("status"))
                assertBooks(at, vault = "0", transit = "0", bank = "0")
                assertEquals(BigDecimal("5000"), plain(at))
                show(at, id, fixture.line(at, at.bank, "600")).refused(409, NOT_SENT)
                act(at.checker(), id, "cancel", why).refused(409, NOT_APPROVED)

                val waiting = approved(at, banking(at))
                act(at.checker(), waiting, "cancel", why).expect(200)
                act(at.maker(), waiting, "send").refused(409, NOT_APPROVED)
            }

        @Test
        fun `a failure after the posting leaves nothing behind`() {
            val at = fixture.treasury()
            val id = approved(at, banking(at))
            atomicity(at).assertRollsBackAtomically(IllegalStateException::class) {
                fixture.tills.asTeller(at.society, at.tenant.maker) {
                    moving.send(PaymentActor(at.tenant.maker, at.tenant.id), id, null)
                }
                error("injected")
            }
            assertEquals(BigDecimal("5000"), plain(at))
        }

        @Test
        fun `the requester does not decide, unless the society switched the second person off`() =
            with(requests) {
                val at = fixture.treasury()
                val id = request(at, banking(at)).expect(201).id()
                act(at.maker(), id, "approve").refused(403, SELF)
                act(at.checker(), id, "withdraw")
                    .refused(403, "payments.cash_transfer_not_requester")
                act(at.maker(), id, "withdraw").expect(200)
                fixture.tills.payments.switchOff(
                    at.tenant,
                    "require_maker_checker_for_cash_transfers",
                )
                val own = request(at, banking(at)).expect(201).id()
                val approved = act(at.maker(), own, "approve").expect(200)
                assertEquals("true", approved.text("self_approved"))
            }

        @Test
        fun `an approver stays within their own limit`() =
            with(requests) {
                val at = fixture.treasury()
                AuthorityLimitRows(dsl).approved(
                    LimitRow(
                        organisation = at.tenant.id,
                        subject = at.tenant.checker,
                        operationClass = AuthorityOperationClass.CASH_TRANSFER,
                        amount = "599.99",
                        from = at.society.today,
                        proposedBy = at.tenant.maker,
                        decidedBy = at.tenant.checker,
                        subjectType = AuthoritySubjectType.USER,
                    ),
                )
                val id = request(at, banking(at)).expect(201).id()
                act(at.checker(), id, "approve").refused(403, "payments.authority_limit_exceeded")
            }

        @Test
        fun `money moves between two places in use that share one account for its way`(): Unit =
            with(requests) {
                val at = fixture.treasury()
                val society = at.society
                val vault = society.vault
                val cheques =
                    fixture.account(
                        society,
                        "CHQ",
                        "CHEQUE_CLEARING",
                        at.ledger("1021"),
                        at.transit,
                    )
                listOf(
                    ends(null to vault, null to vault),
                    ends(at.bank to null, at.bank to null),
                    ends(null to society.till, at.bank to null),
                    ends(at.bank to null, cheques to null),
                    ends(at.bank to vault, at.float to null),
                    banking(at) + ("amount" to "0.00"),
                    banking(at) + (
                        "expected_on" to
                            at.society.today
                                .minusDays(1)
                                .text()
                    ),
                ).forEach { request(at, it).refused(422, "payments.cash_transfer_invalid") }
                val unmapped = fixture.account(society, "BANK_2", "BANK", at.ledger("1022"), null)
                request(at, ends(at.bank to null, unmapped to null))
                    .refused(409, "payments.transit_not_mapped")
                request(at, ends(at.bank to null, uuidV7() to null)).expect(404)
            }

        @Test
        fun `an account with a transfer on its way is not closed`(): Unit =
            with(requests) {
                val at = fixture.treasury()
                val id = sent(at, ends(at.bank to null, at.float to null))
                val close = "$ACCOUNTS/${at.float}/close"
                send(at.checker(), close).refused(409, "payments.settlement_account_in_use")
                show(at, id, fixture.line(at, at.float, "600")).expect(200)
                send(at.checker(), close).expect(200)
            }

        @Test
        fun `a vault that sent all it held is not closed while the money may come back`(): Unit =
            with(requests) {
                val at = fixture.treasury()
                val society = at.society
                val id = sent(at, banking(at) + ("amount" to "5000.00"))
                val session =
                    checkNotNull(
                        dsl.fetchValue(TILL_SESSION.ID, TILL_SESSION.TILL_ID.eq(society.vault)),
                    )
                fixture.tills.count(society, session, at.tenant.maker, 0)
                send(at.maker(), "${ApiPaths.TILL_SESSIONS}/$session/close").expect(200)
                val close = "${ApiPaths.TILLS}/${society.vault}/close"
                send(at.maker(), close).refused(409, "payments.till_in_use")

                val why = mapOf("reason" to "It came back")
                send(at.checker(), "${ApiPaths.TILL_SESSIONS}/$session/reopen", why).expect(200)
                act(at.checker(), id, "cancel", why).expect(200)
                assertEquals(BigDecimal("5000"), plain(at))
            }

        @Test
        fun `nothing is sent once its two ends keep money on its way in two accounts`(): Unit =
            with(requests) {
                val at = fixture.treasury()
                val id = approved(at, banking(at))
                fixture.remap(at, at.ledger("1951"))
                act(at.maker(), id, "send").refused(409, "payments.transit_not_mapped")
                assertBooks(at, vault = "0", transit = "0", bank = "0")
                assertEquals(BigDecimal("5000"), plain(at))
                fixture.remap(at, at.transit)
                act(at.maker(), id, "send").expect(200)
            }

        @Test
        fun `what has not arrived by its day is listed, to who may see an end of it`(): Unit =
            with(requests) {
                val at = fixture.treasury()
                val id = sent(at, banking(at))
                val today = at.society.today
                val overdue = { day: LocalDate ->
                    get(
                        at.maker(),
                        "$TRANSFERS?status=SENT&expected_before=${day.text()}",
                    ).expect(200).required("items").values().map { it.id() }
                }
                assertEquals(emptyList(), overdue(today))
                assertEquals(listOf(id), overdue(today.plusDays(1)))
                val outsider = Caller(at.tenant.id, fixture.tills.payments.outsider())
                get(outsider, TRANSFERS).expect(403)
                get(outsider, "$TRANSFERS/$id").expect(403)
                val other = fixture.tills.society().tenant
                val stranger = Caller(other.id, other.maker, other.branch)
                get(stranger, "$TRANSFERS/$id").expect(404)
            }

        @Test
        fun `money on its way that no transfer explains is found, by the sweep and the operator`() =
            with(requests) {
                val at = fixture.treasury()
                val today = at.society.today
                sent(at, banking(at))
                assertEquals(0, proof.violations(at.tenant.id, today, today, LIMIT))
                fixture.stray(at)
                assertEquals(1, proof.violations(at.tenant.id, today, today, LIMIT))
                val rows =
                    jdbc.queryForList(
                        Files.readString(Path.of("docs/operations/sql/payments-clearing.sql")),
                        mapOf(
                            "organisation_id" to at.tenant.id,
                            "from_date" to today,
                            "to_date" to today,
                        ),
                    )
                assertEquals(listOf<Any?>("TRANSIT_ACCOUNT"), rows.map { it["finding"] })
            }

        @Test
        fun `an account's balance is told against its limits`() =
            with(requests) {
                val at = fixture.treasury()

                fun float() = get(at.maker(), "$ACCOUNTS/${at.float}/float").expect(200)
                assertEquals("BELOW", float().text("position"))
                arrive(at, "300.00")
                assertEquals("WITHIN", float().text("position"))
                arrive(at, "200.01")
                assertEquals("ABOVE", float().text("position"))
                assertEquals("500.01", float().text("balance"))
            }

        /** Moves [amount] from the bank to the float. */
        private fun arrive(
            at: Treasury,
            amount: String,
        ) = with(requests) {
            val moved = ends(at.bank to null, at.float to null) + ("amount" to amount)
            show(at, sent(at, moved), fixture.line(at, at.float, amount)).expect(200)
        }

        /** A ledger account of its own, since two settlement accounts never share one. */
        private fun Treasury.ledger(code: String): UUID =
            JournalSchemaFixture(dsl).insertAccount(tenant.id, code, "ASSET")

        private fun banking(at: Treasury) = ends(null to at.society.vault, at.bank to null)

        /** Each end is an account or a till. */
        private fun ends(
            from: Pair<UUID?, UUID?>,
            to: Pair<UUID?, UUID?>,
        ): Map<String, Any?> =
            mapOf(
                "from_settlement_account_id" to from.first,
                "from_till_id" to from.second,
                "to_settlement_account_id" to to.first,
                "to_till_id" to to.second,
                "amount" to "600.00",
            )

        private fun PaymentRequests.request(
            at: Treasury,
            body: Map<String, Any?>,
        ) = send(at.maker(), TRANSFERS, mapOf("expected_on" to at.society.today.text()) + body)

        private fun approved(
            at: Treasury,
            body: Map<String, Any?>,
        ): UUID =
            with(requests) {
                val id = request(at, body).expect(201).id()
                act(at.checker(), id, "approve").expect(200)
                id
            }

        private fun sent(
            at: Treasury,
            body: Map<String, Any?>,
        ): UUID = approved(at, body).also { requests.sendOff(at, it) }

        private fun PaymentRequests.sendOff(
            at: Treasury,
            transfer: UUID,
        ) = act(at.maker(), transfer, "send").expect(200)

        private fun PaymentRequests.act(
            caller: Caller,
            transfer: UUID,
            verb: String,
            body: Map<String, Any?>? = null,
        ) = send(caller, "$TRANSFERS/$transfer/$verb", body)

        private fun PaymentRequests.show(
            at: Treasury,
            transfer: UUID,
            line: UUID?,
        ) = act(at.checker(), transfer, "receive", mapOf("statement_line_id" to line))

        private fun assertBooks(
            at: Treasury,
            vault: String,
            transit: String,
            bank: String,
        ) = assertEquals(
            listOf(vault, transit, bank).map(::BigDecimal),
            listOf(at.society.cash, at.transit, at.bankLedger).map {
                fixture.balance(at, it).setScale(0)
            },
        )

        /** What the vault holds. */
        private fun plain(at: Treasury) = fixture.tills.held(at.society.vault).setScale(0)

        private fun lineIs(line: UUID) = STATEMENT_LINE.ID.eq(line)

        private fun atomicity(at: Treasury) =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    probe(at, JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID),
                    probe(at, TILL_MOVEMENT, TILL_MOVEMENT.ORGANISATION_ID),
                    probe(at, AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID),
                    AtomicityProbe("sent") {
                        it
                            .fetchCount(
                                CASH_TRANSFER,
                                CASH_TRANSFER.ORGANISATION_ID
                                    .eq(at.tenant.id)
                                    .and(CASH_TRANSFER.STATUS.eq("SENT")),
                            ).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        private fun probe(
            at: Treasury,
            table: Table<*>,
            organisation: TableField<*, UUID?>,
        ) = AtomicityProbe(table.name) {
            it.fetchCount(table, organisation.eq(at.tenant.id)).toLong()
        }

        private fun Treasury.maker() = Caller(tenant.id, tenant.maker, tenant.branch)

        private fun Treasury.checker() = Caller(tenant.id, tenant.checker, tenant.branch)

        private fun LocalDate.text() = format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))

        private companion object {
            const val TRANSFERS = ApiPaths.TREASURY_TRANSFERS
            const val ACCOUNTS = ApiPaths.SETTLEMENT_ACCOUNTS
            const val NOT_APPROVED = "payments.cash_transfer_not_approved"
            const val NOT_SENT = "payments.cash_transfer_not_sent"
            const val NOT_SHOWN = "payments.cash_transfer_not_on_statement"
            const val SELF = "payments.cash_transfer_self_decision"
            const val LIMIT = 10

            /** What handing over vault cash writes: a journal, a movement and the audit row. */
            val SENDING =
                mapOf(
                    "journal_entry" to 1L,
                    "till_movement" to 1L,
                    "audit_event" to 1L,
                    "sent" to 1L,
                )
        }
    }

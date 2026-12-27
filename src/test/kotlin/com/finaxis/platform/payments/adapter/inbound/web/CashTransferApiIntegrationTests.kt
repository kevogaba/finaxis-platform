package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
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
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.payments.TillFixture
import com.finaxis.platform.payments.TillFixture.Society
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.CashTransferReceiving
import com.finaxis.platform.payments.domain.TillKind
import org.jooq.DSLContext
import org.jooq.Table
import org.jooq.TableField
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/cash-transfers` (#570, ADR 0067 M10): the holder asks, somebody
 * else approves within their limit, and only what the receiver counted moves, once, in the ledger
 * and in both tills.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class CashTransferApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val receiving: CashTransferReceiving,
        private val transactionManager: PlatformTransactionManager,
        context: ApplicationContext,
    ) {
        private val fixture = TillFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `cash moves once, when the receiver confirms what they counted`() =
            with(requests) {
                val society = staffed()
                val id = request(society).expect(201).id()
                receive(society.checker(), id).refused(409, NOT_APPROVED)
                act(society.checker(), id, "approve").expect(200)
                assertHeld(society, vault = "5000", till = "0")

                receive(society.maker(), id).refused(403, "payments.till_session_not_teller")
                receive(society.checker(), id, "599.99")
                    .refused(409, "payments.cash_transfer_miscounted")
                val key = uuidV7()
                atomicity(society).assertLeavesNoTrace(EFFECTS) {
                    receive(society.checker(), id, key = key).expect(200)
                }
                assertHeld(society, vault = "4400", till = "600")
                // The same request again answers from its record; another one finds it received.
                atomicity(society).assertLeavesNoTrace(emptyMap()) {
                    receive(society.checker(), id, key = key).expect(200)
                    receive(society.checker(), id).refused(409, NOT_APPROVED)
                }

                val received = get(society.maker(), "$TRANSFERS/$id").expect(200)
                assertEquals("RECEIVED", received.text("status"))
                assertEquals(society.tenant.checker.toString(), received.text("received_by"))
                assertPosted(society, received.text("journal_entry_id"))
                assertMovements(society)
            }

        @Test
        fun `a failure after the posting leaves nothing behind`() {
            val society = staffed()
            val id = approved(society)
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                fixture.asTeller(society, society.tenant.checker) {
                    receiving.receive(
                        PaymentActor(society.tenant.checker, society.tenant.id),
                        id,
                        BigDecimal("600"),
                    )
                }
                error("injected")
            }
            assertHeld(society, vault = "5000", till = "0")
        }

        @Test
        fun `cash that goes to another branch is one journal in each`(): Unit =
            with(requests) {
                val society = fixture.society()
                fixture.payments.grant(society.tenant, society.tenant.checker, INTER_BRANCH)
                val (id, branch, link) = sentAway(society)
                receive(society.checker().copy(branch = branch), id).expect(200)
                val journals =
                    dsl
                        .select(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.GL_ACCOUNT_ID)
                        .from(JOURNAL_LINE)
                        .where(JOURNAL_LINE.ORGANISATION_ID.eq(society.tenant.id))
                        .fetch()
                        .groupBy({ it.value1() }, { it.value2() })
                assertEquals(setOf(society.tenant.branch, branch), journals.keys)
                journals.values.forEach { assertEquals(setOf(society.cash, link), it.toSet()) }
            }

        @Test
        fun `cash of another branch is received only by who may post between branches`(): Unit =
            with(requests) {
                val society = fixture.society()
                val (id, branch) = sentAway(society)
                receive(society.checker().copy(branch = branch), id).refused(403, "forbidden")
            }

        /** An approved transfer to a till of another branch; its id, that branch and the link. */
        private fun sentAway(society: Society): Triple<UUID, UUID, UUID> =
            with(requests) {
                val branch = fixture.branch(society.tenant, "PAY-2")
                val link = fixture.linkBranches(society)
                val far = fixture.till(society.tenant, "TILL-2", TillKind.TILL, branch)
                fixture.stock(society.vault, "5000")
                fixture.open(society, society.vault, society.tenant.maker)
                fixture.open(society, far, society.tenant.checker)
                val id = request(society, "to_till_id" to far).expect(201).id()
                act(society.checker(), id, "approve").expect(200)
                Triple(id, branch, link)
            }

        @Test
        fun `the holder asks for cash the till has and the other till may take`() =
            with(requests) {
                val society = staffed()
                send(society.checker(), TRANSFERS, body(society))
                    .refused(403, "payments.till_session_not_teller")
                request(society, "amount" to "1000.01").refused(409, "payments.till_limit_exceeded")
                request(society, "amount" to "0.00").refused(422, INVALID)
                request(society, "to_till_id" to society.vault).refused(422, INVALID)
                request(society, "to_till_id" to uuidV7()).refused(422, INVALID)
                fixture.stock(society.vault, "599.99")
                request(society).refused(409, "payments.till_cash_insufficient")
            }

        @Test
        fun `the requester decides nothing, only they withdraw, and each refusal has one row`() =
            with(requests) {
                val society = staffed()
                val id = request(society).expect(201).id()
                act(society.maker(), id, "approve").refused(403, SELF)
                act(society.maker(), id, "reject", "No").refused(403, SELF)
                act(society.checker(), id, "withdraw")
                    .refused(403, "payments.cash_transfer_not_requester")
                val denied =
                    dsl
                        .select(AUDIT_EVENT.ACTION)
                        .from(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                        .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                        .orderBy(AUDIT_EVENT.ACTION)
                        .fetch(AUDIT_EVENT.ACTION)
                assertEquals(
                    listOf(
                        "cash_transfer.approve",
                        "cash_transfer.reject",
                        "cash_transfer.withdraw",
                    ),
                    denied,
                )
                act(society.maker(), id, "withdraw").expect(200)
                act(society.checker(), id, "approve")
                    .refused(409, "payments.cash_transfer_not_pending")
            }

        @Test
        fun `with the switch off the requester approves, marked, but never rejects`() =
            with(requests) {
                val society = staffed()
                fixture.payments.switchOff(
                    society.tenant,
                    "require_maker_checker_for_cash_transfers",
                )
                val id = request(society).expect(201).id()
                act(society.maker(), id, "reject", "No").refused(403, SELF)
                assertEquals(
                    "true",
                    act(society.maker(), id, "approve").expect(200).text("self_approved"),
                )
                val row =
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                        .and(AUDIT_EVENT.ACTION.eq("cash_transfer.approve"))
                        .fetchSingle()
                assertEquals("HIGH", row.severity)
                assertTrue("selfApproved" in row.metadataJsonb.toString())
            }

        @Test
        fun `an approver stays within their own limit`(): Unit =
            with(requests) {
                val society = staffed()
                AuthorityLimitRows(dsl).approved(
                    LimitRow(
                        organisation = society.tenant.id,
                        subject = society.tenant.checker,
                        operationClass = AuthorityOperationClass.CASH_TRANSFER,
                        amount = "599.99",
                        from = society.today,
                        proposedBy = society.tenant.maker,
                        decidedBy = society.tenant.checker,
                        subjectType = AuthoritySubjectType.USER,
                    ),
                )
                val over = request(society).expect(201).id()
                act(society.checker(), over, "approve")
                    .refused(403, "payments.authority_limit_exceeded")
                val within = request(society, "amount" to "599.99").expect(201).id()
                act(society.checker(), within, "approve").expect(200)
            }

        @Test
        fun `an approved transfer is called off with a reason, and then never arrives`() =
            with(requests) {
                val society = staffed()
                val id = approved(society)
                act(society.checker(), id, "cancel", " ").refused(422, "payments.reason_required")
                val cancelled = act(society.checker(), id, "cancel", "Not needed").expect(200)
                assertEquals("CANCELLED", cancelled.text("status"))
                assertEquals("Not needed", cancelled.text("cancel_reason"))
                receive(society.checker(), id).refused(409, NOT_APPROVED)
                act(society.checker(), id, "cancel", "Again").refused(409, NOT_APPROVED)
                assertHeld(society, vault = "5000", till = "0")
            }

        @Test
        fun `without the payments mapping set no cash moves`() =
            with(requests) {
                val society = staffed()
                val id = approved(society)
                dsl
                    .deleteFrom(ORGANISATION_SETTING)
                    .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(society.tenant.id))
                    .and(ORGANISATION_SETTING.SETTING_KEY.eq("payments_mapping_set_id"))
                    .execute()
                receive(society.checker(), id).refused(409, "payments.mapping_set_missing")
                assertHeld(society, vault = "5000", till = "0")
            }

        @Test
        fun `the list is the caller's own society's, by status`(): Unit =
            with(requests) {
                val society = staffed()
                val id = request(society).expect(201).id()
                val pending = get(society.maker(), "$TRANSFERS?status=PENDING").expect(200)
                assertEquals(listOf(id), pending.required("items").values().map { it.id() })
                val none = get(society.maker(), "$TRANSFERS?status=RECEIVED").expect(200)
                assertEquals(0, none.required("items").size())
                val other = fixture.society()
                assertEquals(
                    0,
                    get(other.maker(), TRANSFERS).expect(200).required("items").size(),
                )
                get(other.maker(), "$TRANSFERS/$id").expect(404)
                val outsider = Caller(society.tenant.id, fixture.payments.outsider())
                get(outsider, TRANSFERS).expect(403)
                get(outsider, "$TRANSFERS/$id").expect(403)
                act(outsider, id, "approve").expect(403)
            }

        /** A society whose maker holds a vault of 5000 and whose checker holds an empty till. */
        private fun staffed(): Society {
            val society = fixture.society()
            fixture.stock(society.vault, "5000")
            fixture.open(society, society.vault, society.tenant.maker)
            fixture.open(society, society.till, society.tenant.checker)
            return society
        }

        private fun approved(society: Society): UUID =
            with(requests) {
                val id = request(society).expect(201).id()
                act(society.checker(), id, "approve").expect(200)
                id
            }

        private fun body(society: Society): Map<String, Any?> =
            mapOf(
                "from_till_id" to society.vault,
                "to_till_id" to society.till,
                "amount" to "600.00",
                "reason" to "Morning cash",
            )

        private fun PaymentRequests.request(
            society: Society,
            vararg changes: Pair<String, Any?>,
        ) = send(society.maker(), TRANSFERS, body(society) + changes)

        private fun PaymentRequests.act(
            caller: Caller,
            transfer: UUID,
            verb: String,
            reason: String? = null,
        ) = send(caller, "$TRANSFERS/$transfer/$verb", reason?.let { mapOf("reason" to it) })

        private fun PaymentRequests.receive(
            caller: Caller,
            transfer: UUID,
            counted: String = "600.00",
            key: UUID = uuidV7(),
        ) = send(
            caller,
            "$TRANSFERS/$transfer/receive",
            mapOf("counted_amount" to counted),
            key = key,
        )

        private fun assertHeld(
            society: Society,
            vault: String,
            till: String,
        ) {
            assertEquals(0, BigDecimal(vault).compareTo(fixture.held(society.vault)))
            assertEquals(0, BigDecimal(till).compareTo(fixture.held(society.till)))
        }

        private fun assertPosted(
            society: Society,
            journal: String,
        ) {
            val lines =
                dsl
                    .selectFrom(JOURNAL_LINE)
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(UUID.fromString(journal)))
                    .orderBy(JOURNAL_LINE.LINE_NUMBER)
                    .fetch()
            assertEquals(listOf("DEBIT", "CREDIT"), lines.map { it.direction })
            assertEquals(listOf("TILL-1", "VAULT"), lines.map { it.subledgerReference })
            assertEquals(setOf(society.cash), lines.map { it.glAccountId }.toSet())
            assertTrue(lines.all { BigDecimal("600").compareTo(it.amount) == 0 })
        }

        private fun assertMovements(society: Society) {
            val rows =
                dsl
                    .selectFrom(TILL_MOVEMENT)
                    .where(TILL_MOVEMENT.ORGANISATION_ID.eq(society.tenant.id))
                    .fetch()
            assertEquals(
                mapOf<UUID?, String?>(
                    society.vault to "TRANSFER_OUT",
                    society.till to "TRANSFER_IN",
                ),
                rows.associate { it.tillId to it.movementType },
            )
            assertEquals(0, BigDecimal.ZERO.compareTo(rows.sumOf { it.amount!! }))
        }

        private fun atomicity(society: Society) =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    probe(society, JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID),
                    probe(society, TILL_MOVEMENT, TILL_MOVEMENT.ORGANISATION_ID),
                    probe(society, AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID),
                    AtomicityProbe("received") {
                        it
                            .fetchCount(
                                CASH_TRANSFER,
                                CASH_TRANSFER.ORGANISATION_ID
                                    .eq(society.tenant.id)
                                    .and(CASH_TRANSFER.STATUS.eq("RECEIVED")),
                            ).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        private fun probe(
            society: Society,
            table: Table<*>,
            organisation: TableField<*, UUID?>,
        ) = AtomicityProbe(table.name) {
            it.fetchCount(table, organisation.eq(society.tenant.id)).toLong()
        }

        private fun Society.maker() = Caller(tenant.id, tenant.maker, tenant.branch)

        private fun Society.checker() = Caller(tenant.id, tenant.checker, tenant.branch)

        private companion object {
            const val TRANSFERS = ApiPaths.CASH_TRANSFERS
            const val NOT_APPROVED = "payments.cash_transfer_not_approved"
            const val INTER_BRANCH = "journal.post_inter_branch"
            const val INVALID = "payments.cash_transfer_invalid"
            const val SELF = "payments.cash_transfer_self_decision"

            /** What one receipt writes: a journal, a movement in each till and the audit rows. */
            val EFFECTS =
                mapOf(
                    "journal_entry" to 1L,
                    "till_movement" to 2L,
                    "audit_event" to 1L,
                    "received" to 1L,
                )
        }
    }

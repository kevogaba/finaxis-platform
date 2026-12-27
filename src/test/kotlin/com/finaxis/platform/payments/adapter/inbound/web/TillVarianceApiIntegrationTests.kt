package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.payments.TillFixture
import com.finaxis.platform.payments.TillFixture.Society
import com.finaxis.platform.payments.TillReadiness
import com.finaxis.platform.payments.UnsettledTills
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.till.TillVarianceService
import com.finaxis.platform.payments.domain.PaymentPermissions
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
 * Full-stack proof of `POST /api/v1/till-sessions/{id}/variance/approve` (#574, ADR 0067 M10): what
 * was counted over or short is posted once, by somebody else, and the till then holds the count.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("LongParameterList") // the test wires the beans it drives, one each
class TillVarianceApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val variances: TillVarianceService,
        private val readiness: TillReadiness,
        private val transactionManager: PlatformTransactionManager,
        context: ApplicationContext,
    ) {
        private val fixture = TillFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)

        @Test
        fun `a shortage is posted once by somebody else and the vault closes with its count`() =
            with(requests) {
                val (society, session) = counted(held = "1000", counted = 950)
                assertEquals(UnsettledTills(0, 1, 1, 0), readiness.unsettled(society.tenant.id))
                val key = uuidV7()

                atomicity(society).assertLeavesNoTrace(EFFECTS) {
                    approve(society.checker(), session, key).expect(200)
                }
                atomicity(society).assertLeavesNoTrace(emptyMap()) {
                    approve(society.checker(), session, key).expect(200)
                    approve(society.checker(), session)
                        .refused(409, "payments.till_variance_not_pending")
                }

                val read = get(society.maker(), "$SESSIONS/$session").expect(200)
                assertEquals("APPROVED", read.text("variance_status"))
                assertEquals("-50.00", read.text("variance"))
                assertEquals("false", read.text("variance_self_approved"))
                assertEquals(
                    society.tenant.checker.toString(),
                    read.text("variance_decided_by"),
                )
                assertEquals("950", fixture.held(society.vault).toPlainString())
                assertEquals(
                    mapOf<UUID?, String?>(society.difference to "DEBIT", society.cash to "CREDIT"),
                    sides(UUID.fromString(read.text("variance_journal_entry_id"))),
                )
                send(society.maker(), "$SESSIONS/$session/resume")
                    .refused(409, "payments.till_session_not_open")
                send(society.maker(), "$SESSIONS/$session/close").expect(200)
                assertTrue(readiness.unsettled(society.tenant.id).settled)
            }

        @Test
        fun `an excess debits the cash`() =
            with(requests) {
                val (society, session) = counted(held = "1000", counted = 1020)
                val read = approve(society.checker(), session).expect(200)
                assertEquals(
                    mapOf<UUID?, String?>(society.cash to "DEBIT", society.difference to "CREDIT"),
                    sides(UUID.fromString(read.text("variance_journal_entry_id"))),
                )
                assertEquals("1020", fixture.held(society.vault).toPlainString())
            }

        @Test
        fun `the holder never approves their own difference while the switch is on`() =
            with(requests) {
                val (society, session) = counted(held = "1000", counted = 950)
                approve(society.maker(), session)
                    .refused(403, "payments.till_variance_self_decision")
                assertEquals(listOf("DENIED"), audits(society).map { it.outcome })
                assertEquals(BigDecimal("1000"), fixture.held(society.vault).setScale(0))

                fixture.payments.switchOff(
                    society.tenant,
                    "require_maker_checker_for_till_variances",
                )
                val own = approve(society.maker(), session).expect(200)
                assertEquals("true", own.text("variance_self_approved"))
                val row = audits(society).single { it.outcome == "SUCCESS" }
                assertEquals("HIGH", row.severity)
                val metadata = row.metadataJsonb.toString().withoutIdsAndTimes()
                assertTrue("selfApproved" in metadata && "950" !in metadata)
            }

        @Test
        fun `nothing is posted for a count that is out of date or on a day that is not open`() =
            with(requests) {
                val (society, session) = counted(held = "1000", counted = 950)
                fixture.stock(society.vault, "900")
                approve(society.checker(), session).refused(409, "payments.cash_count_outdated")
                fixture.stock(society.vault, "1000")
                dsl
                    .update(BUSINESS_DATE)
                    .set(BUSINESS_DATE.STATUS, "CLOSED")
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.tenant.id))
                    .execute()
                approve(society.checker(), session)
                    .refused(409, "payments.business_day_not_open")
                assertEquals(0, dsl.fetchCount(JOURNAL_ENTRY, own(society)))
            }

        @Test
        fun `a failure after the posting leaves nothing behind`() {
            val (society, session) = counted(held = "1000", counted = 950)
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                fixture.asTeller(society, society.tenant.checker) {
                    variances.approve(
                        PaymentActor(society.tenant.checker, society.tenant.id),
                        session,
                    )
                }
                error("injected")
            }
        }

        @Test
        fun `a person who does not supervise tills there is refused`(): Unit =
            with(requests) {
                val (society, session) = counted(held = "1000", counted = 950)
                val teller = fixture.payments.outsider()
                fixture.payments.grant(
                    society.tenant,
                    teller,
                    PaymentPermissions.SESSION_OPERATE,
                )
                approve(Caller(society.tenant.id, teller, society.tenant.branch), session)
                    .expect(403)
                approve(society.checker(), uuidV7()).expect(404)
                approve(fixture.society().checker(), session).expect(404)
            }

        /** A society whose maker counted [counted] in the vault that should hold [held]. */
        private fun counted(
            held: String,
            counted: Int,
        ): Pair<Society, UUID> {
            val society = fixture.society()
            fixture.approveDifferenceRules(society)
            fixture.stock(society.vault, held)
            val session = fixture.open(society, society.vault, society.tenant.maker).id
            fixture.count(society, session, society.tenant.maker, counted)
            return society to session
        }

        private fun PaymentRequests.approve(
            caller: Caller,
            session: UUID,
            key: UUID = uuidV7(),
        ) = send(caller, "$SESSIONS/$session/variance/approve", key = key)

        private fun sides(journal: UUID): Map<UUID?, String?> =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
                .associate { it.glAccountId to it.direction }

        private fun audits(society: Society) =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq("till_session.approve_variance"))
                .fetch()

        private fun own(society: Society) = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.tenant.id)

        private fun atomicity(society: Society) =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    probe(society, JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID),
                    probe(society, TILL_MOVEMENT, TILL_MOVEMENT.ORGANISATION_ID),
                    probe(society, AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID),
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
            const val SESSIONS = ApiPaths.TILL_SESSIONS

            /** What one approval writes: a journal, the till's movement and one audit row. */
            val EFFECTS =
                mapOf("journal_entry" to 1L, "till_movement" to 1L, "audit_event" to 1L)
        }
    }

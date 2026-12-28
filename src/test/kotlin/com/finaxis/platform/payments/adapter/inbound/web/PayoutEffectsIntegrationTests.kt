package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.payments.PayoutFixture
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqPayoutPersonalData
import com.finaxis.platform.payments.application.actingFor
import com.finaxis.platform.payments.application.payout.PayoutExitClearance
import com.finaxis.platform.payments.application.payout.PayoutIssuing
import com.finaxis.platform.payments.application.settlement.SettlementAccountStore
import org.jooq.DSLContext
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a payout leaves behind (#572): one posting, what holds an exit, and what erasure keeps. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class PayoutEffectsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = PayoutFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val payouts = PayoutRequests(requests)

        @Test
        fun `issuing a payout again posts nothing more`() {
            val payer = fixture.payer()
            val member = fixture.member(payer, "M-0001")
            payouts.account(payer, member)
            val bank = payouts.bank(payer)
            val payout = fixture.owe(payer, member, "loan-1").payoutId
            approve(payer, bank)
            val account =
                assertNotNull(bean<SettlementAccountStore>().find(payer.tenant.id, bank))
            val effects = mapOf("journal_entry" to 1L, "issued" to 1L)
            atomicity(payer).assertDuplicateAppliesOnce(effects) {
                actingFor(payer.tenant.id, payer.tenant.checker, account.branchId) {
                    bean<PostingTransactions>().execute("Issuing a payout") {
                        bean<PayoutIssuing>().issue(account, payout, payer.tenant.checker)
                    }
                }
            }
        }

        @Test
        fun `an exit waits for a payout on its way and for a proposed account`() {
            val payer = fixture.payer()
            val member = fixture.member(payer, "M-0001")
            assertEquals(emptySet(), blockers(payer, member))
            with(requests) {
                val account = payouts.propose(payer, member).expect(201).id()
                assertEquals(setOf("payout_account_pending"), blockers(payer, member))
                payouts.decide(payer.checker(), member, account, "approve").expect(200)
            }
            assertEquals(emptySet(), blockers(payer, member))

            val bank = payouts.bank(payer)
            val payout = fixture.owe(payer, member, "loan-1").payoutId
            assertEquals(setOf("payout_open"), blockers(payer, member))
            issue(payer, approve(payer, bank))
            assertEquals(setOf("payout_open"), blockers(payer, member))
            with(requests) {
                payouts
                    .payout(payer.maker(), payout, "fail", mapOf("failure_code" to "RETURNED"))
                    .expect(200)
            }
            assertEquals(emptySet(), blockers(payer, member))
        }

        @Test
        fun `the export holds the details in full, and erasure leaves the amounts only`() {
            val payer = fixture.payer()
            val member = fixture.member(payer, "M-0001")
            payouts.account(payer, member)
            val bank = payouts.bank(payer)
            val payout = fixture.owe(payer, member, "loan-1").payoutId
            issue(payer, approve(payer, bank))
            with(requests) {
                payouts
                    .payout(payer.maker(), payout, "fail", mapOf("failure_code" to "RETURNED"))
                    .expect(200)
            }
            val before = held(payer, member)
            assertEquals(listOf("PAYOUT", "BANK_PAYOUT_ACCOUNT"), before.map { it.kind })
            assertEquals("0110234567", before.last().accountNumber)
            assertTrue(before.last().notes.any { "Asha Mwangi" in it })

            bean<TransactionTemplate>().executeWithoutResult {
                bean<JooqPayoutPersonalData>().erase(payer.tenant.id, member, payer.tenant.maker)
            }
            val stored =
                dsl
                    .selectFrom(PAYOUT_INSTRUCTION)
                    .where(PAYOUT_INSTRUCTION.ID.eq(payout))
                    .fetchSingle()
            assertNull(stored.beneficiaryEnc)
            assertEquals("FAILED", stored.status)
            val account =
                dsl
                    .selectFrom(MEMBER_PAYOUT_ACCOUNT)
                    .where(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(member))
                    .fetchSingle()
            assertNull(account.beneficiaryEnc)
            assertEquals("ENDED", account.status)
            val after = held(payer, member)
            assertEquals(before.first(), after.first())
            assertTrue(after.last().notes.none { "Mwangi" in it })
        }

        private fun held(
            payer: Payer,
            member: UUID,
        ): List<MemberHolding> =
            TenantDataScope.within(payer.tenant.id) {
                bean<JooqPayoutPersonalData>().of(payer.tenant.id, member)
            }

        private fun approve(
            payer: Payer,
            bank: UUID,
        ): UUID =
            with(requests) {
                val id = payouts.prepare(payer, bank).expect(201).id()
                payouts.batch(payer.checker(), id, "approve").expect(200)
                id
            }

        private fun issue(
            payer: Payer,
            batch: UUID,
        ) = bean<IssuePayoutBatchJobRequestHandler>().run(
            IssuePayoutBatchJobRequest(payer.tenant.id, batch),
        )

        private fun blockers(
            payer: Payer,
            member: UUID,
        ): Set<String> =
            bean<PayoutExitClearance>().blockers(
                MemberExitFacts(
                    organisationId = payer.tenant.id,
                    memberId = member,
                    exitId = uuidV7(),
                    homeBranchId = payer.tenant.branch,
                    kind = MemberExitKind.VOLUNTARY,
                    effectiveOn = payer.society.today,
                    noticeGivenOn = payer.society.today,
                ),
            )

        private fun atomicity(payer: Payer) =
            FinancialTransactionAtomicityFixture(
                dsl,
                bean<PlatformTransactionManager>(),
                listOf(
                    AtomicityProbe("journal_entry") {
                        it
                            .fetchCount(
                                JOURNAL_ENTRY,
                                JOURNAL_ENTRY.ORGANISATION_ID.eq(payer.tenant.id),
                            ).toLong()
                    },
                    AtomicityProbe("issued") {
                        it
                            .fetchCount(
                                PAYOUT_INSTRUCTION,
                                PAYOUT_INSTRUCTION.ORGANISATION_ID
                                    .eq(payer.tenant.id)
                                    .and(PAYOUT_INSTRUCTION.STATUS.eq("ISSUED")),
                            ).toLong()
                    },
                ),
                TransactionDefinition.ISOLATION_SERIALIZABLE,
            )

        private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)
    }

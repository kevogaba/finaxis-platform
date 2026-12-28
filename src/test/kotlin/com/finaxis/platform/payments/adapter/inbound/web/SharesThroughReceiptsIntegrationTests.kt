package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.lifecycle.application.CreateOrUpdateTenantSettingCommand
import com.finaxis.platform.lifecycle.application.TenantSettingsService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ShareReceiptsFixture
import com.finaxis.platform.payments.ShareReceiptsFixture.Setting
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.application.account.ShareReversalService
import com.finaxis.platform.shares.application.dividend.DividendApprovalService
import com.finaxis.platform.shares.application.dividend.DividendDeclarationService
import com.finaxis.platform.shares.application.dividend.DividendPayoutService
import com.finaxis.platform.shares.application.dividend.DividendRate
import com.finaxis.platform.shares.application.query.ShareActor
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Shares and dividends through payments (#583, ADR 0067 M1, M16): a receipt pays for shares and
 * takes them back, a society that switched over takes money no other way, and a dividend reaches
 * its member in a bulk file that a bank statement confirms.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class SharesThroughReceiptsIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val context: ApplicationContext,
        database: IsolatedPostgresDatabase,
    ) {
        private val transactions = context.getBean(PostingTransactionBoundary::class.java)
        private val dividends = DividendFixture(context, dsl, database)
        private val receipts = ReceiptFixture(context, dsl)
        private val keys = context.getBean(TenantDataKeyService::class.java)
        private val fixture = ShareReceiptsFixture(receipts, dividends.shares, keys)
        private val requests = PaymentRequests(mockMvc, codec)
        private val routes = ReceiptRequests(requests)
        private val payouts = PayoutRequests(requests)
        private val statements = StatementRequests(requests, context)

        @Test
        fun `a receipt pays the shares that are due and undoing it takes them back`() {
            val at = fixture.setting()
            val bank = routes.bank(at.receiver)
            val member = member(at)
            with(requests) {
                val open =
                    get(at.receiver.payer.maker(), "${ApiPaths.MEMBERS}/$member/obligations")
                        .expect(200)
                        .required("obligations")
                        .single()
                assertEquals(at.society.product.toString(), open.text("reference"))
                assertEquals("500.00", open.text("due"))
                assertTrue(open.text("name").isNotBlank())

                val receipt = routes.record(at.receiver, bank, member, "600").expect(201)
                // Half of the minimum of 1000 is due from admission; nothing asks for the rest.
                assertEquals(listOf("SHARES 500.00", "HELD 100.00"), receipt.parts())
                assertEquals(listOf("CONTRIBUTION 500"), movements(at))
                assertBalances(at, bank = "600", clearing = "0", shares = "-500")

                refusesToReverse(at)

                val id = receipt.required("receipt").id()
                val asked =
                    routes.requestReversal(at.receiver.payer.maker(), id).expect(201).id()
                routes.decide(at.receiver.payer.checker(), asked, "approve").expect(200)
                assertEquals(listOf("CONTRIBUTION 500", "REVERSAL -500"), movements(at))
                assertBalances(at, bank = "0", clearing = "0", shares = "0")
            }
        }

        /** Shares paid by a receipt are given back by undoing the receipt only. */
        private fun refusesToReverse(at: Setting) {
            val movement =
                dsl
                    .select(SHARE_MOVEMENT.ID)
                    .from(SHARE_MOVEMENT)
                    .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(at.society.id))
                    .fetchSingle()
                    .value1()!!
            val officer = dividends.shares.officer(at.society.id, "share_movement.reverse")
            val refusal =
                assertFailsWith<ApplicationException> {
                    fixture.asOfficer(at, officer) {
                        transactions.execute("test") {
                            context
                                .getBean(ShareReversalService::class.java)
                                .request(ShareActor(officer, at.society.id), movement, "Mistake")
                        }
                    }
                }
            assertEquals("shares.paid_through_receipt", refusal.code)
        }

        @Test
        fun `a stated split buys shares by choice, and never more than one member may hold`() {
            val at = fixture.setting()
            val bank = routes.bank(at.receiver)
            val member = member(at)
            val product = at.society.product.toString()
            with(requests) {
                val chosen = split(Triple("SHARES", product, "1200"))
                val bought =
                    routes
                        .record(at.receiver, bank, member, "1200", "split" to chosen)
                        .expect(201)
                assertEquals(listOf("SHARES 1200.00"), bought.parts())

                val unknown = split(Triple("SHARES", UUID(0, 1).toString(), "10"))
                routes
                    .record(
                        at.receiver,
                        bank,
                        member,
                        "10",
                        "split" to unknown,
                        "reference" to "FT2",
                    ).expect(422)
                assertEquals(listOf("CONTRIBUTION 1200"), movements(at))
            }
        }

        @Test
        fun `shares whose rule does not clear in receipts are never bought by one`() {
            val at = fixture.setting(cleared = false)
            val bank = routes.bank(at.receiver)
            val member = member(at)
            with(requests) {
                val receipt = routes.record(at.receiver, bank, member, "600").expect(201)
                assertEquals(listOf("HELD 600.00"), receipt.parts())
                val stated = split(Triple("SHARES", at.society.product.toString(), "600"))
                routes
                    .record(
                        at.receiver,
                        bank,
                        member,
                        "600",
                        "split" to stated,
                        "reference" to "FT2",
                    ).refused(409, "payments.receipt_part_declined")
                assertEquals(emptyList(), movements(at))
            }
        }

        @Test
        fun `a society switches over once its rules clear, and never back`() {
            val unready = fixture.setting(cleared = false)
            assertEquals("payments.cut_over_not_ready", refusedSetting(unready, "true"))

            val at = fixture.setting()
            val member = member(at)
            dividends.shares.contribute(at.society, member, "100", reference = "before")
            set(at, "true")
            val refusal =
                assertFailsWith<ApplicationException> {
                    dividends.shares.contribute(at.society, member, "100", reference = "after")
                }
            assertEquals("shares.pay_through_receipt", refusal.code)
            // What was taken before still replays.
            dividends.shares.contribute(at.society, member, "100", reference = "before")
            assertEquals(listOf("CONTRIBUTION 100"), movements(at))
            assertEquals(
                "lifecycle.payments_through_receipts_is_final",
                refusedSetting(at, "false"),
            )
            set(at, "true")

            with(requests) {
                val bank = routes.bank(at.receiver)
                val receipt = routes.record(at.receiver, bank, member, "400").expect(201)
                assertEquals(listOf("SHARES 400.00"), receipt.parts())
            }
        }

        @Test
        fun `a dividend paid in a bulk file is confirmed by the bank's statement`() {
            val at = fixture.setting(DIVIDEND, PAID_IN_CASH)
            val account = dividends.holder(at.society, "M-1", DividendFixture.YEAR_END to "1000")
            val member = memberOf(account)
            val payer = at.receiver.payer
            val bank =
                statements.bank(
                    at.receiver,
                    "payout_profile_id" to payouts.fileProfile(payer),
                )
            payouts.account(payer, member)
            val (declaration, checker) = posted(at)
            dividends.payOut(at.society, declaration, checker)

            assertEquals(
                "0",
                balance(
                    at,
                    at.society.tenant.accounts
                        .getValue(PAYABLE),
                ),
            )
            assertEquals("-80", balance(at, payer.clearing))
            with(requests) {
                val payout = waiting(at).single()
                assertEquals("80.00", payout.text("amount"))
                val batch = payouts.prepare(payer, bank).expect(201).id()
                payouts.batch(payer.checker(), batch, "approve").expect(200)
                issue(payer, batch)
                assertEquals("0", balance(at, payer.clearing))
                val number = payout.text("payout_number")
                val import =
                    statements.import(at.receiver, bank, line(number, "80.00", type = "DR"))
                assertEquals(
                    mapOf(number to "MATCHED"),
                    statements.statuses(payer.maker(), import),
                )
                val paid = get(payer.maker(), "${ApiPaths.PAYOUTS}/${payout.id()}").expect(200)
                assertTrue("CONFIRMED" in paid.toString())
            }
        }

        @Test
        fun `a dividend that did not arrive is owed again and is paid by the next payout`() {
            val at = fixture.setting(DIVIDEND, PAID_IN_CASH)
            dividends.holder(at.society, "M-1", DividendFixture.YEAR_END to "1000")
            val payer = at.receiver.payer
            val payable =
                at.society.tenant.accounts
                    .getValue(PAYABLE)
            val (declaration, checker) = posted(at)
            dividends.payOut(at.society, declaration, checker)
            // A repeat of the job pays nothing twice.
            dividends.payOut(at.society, declaration, checker)
            with(requests) {
                val first = waiting(at).single()
                payouts
                    .payout(payer.checker(), first.id(), "cancel", mapOf("reason" to "Wrong bank"))
                    .expect(200)
                assertEquals("-80", balance(at, payable))
                assertEquals("0", balance(at, payer.clearing))

                context.getBean(DividendPayoutService::class.java).let {
                    withRequestContext {
                        it.request(ShareActor(checker, at.society.id), declaration)
                    }
                }
                dividends.payOut(at.society, declaration, checker)
                val second = waiting(at).single()
                assertTrue(first.id() != second.id())
                assertEquals("0", balance(at, payable))
                assertEquals("-80", balance(at, payer.clearing))
            }
        }

        /** A dividend of 8 percent in the ledger of [at], and who approved it. */
        private fun posted(at: Setting): Pair<UUID, UUID> {
            val society = at.society
            val maker = ShareActor(dividends.preparer(society), society.id)
            val checker = ShareActor(dividends.checker(society), society.id)
            val declarations = context.getBean(DividendDeclarationService::class.java)
            val approvals = context.getBean(DividendApprovalService::class.java)
            val rates = listOf(DividendRate(society.product, BigDecimal("8")))
            return withRequestContext {
                val draft = declarations.declare(maker, dividends.appropriation(society), rates)
                dividends.compute(society, draft.id, draft.requestedRun)
                dividends.attachEvidence(society, draft.id)
                approvals.submit(maker, draft.id, null)
                approvals.approve(checker, draft.id)
                dividends.post(society, draft.id)
                draft.id to checker.actorId
            }
        }

        private fun waiting(at: Setting): List<JsonNode> =
            with(requests) {
                get(at.receiver.payer.maker(), "${ApiPaths.PAYOUTS}?status=PENDING")
                    .expect(200)
                    .required("items")
                    .toList()
            }

        private fun member(at: Setting): UUID =
            dividends.shares.member(at.society, "M-0001", admittedOn = LocalDate.of(2093, 5, 1))

        private fun memberOf(account: UUID): UUID =
            dsl
                .fetchSingle(
                    "SELECT member_id FROM public.share_account WHERE id = ?",
                    account,
                ).get(0, UUID::class.java)

        private fun set(
            at: Setting,
            value: String,
        ) = withRequestContext {
            context.getBean(TenantSettingsService::class.java).createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId = at.society.id,
                    key = "payments_through_receipts",
                    value = value,
                    actorId = at.society.tenant.maker,
                ),
            )
        }

        private fun refusedSetting(
            at: Setting,
            value: String,
        ): String = assertFailsWith<ApplicationException> { set(at, value) }.code

        private fun movements(at: Setting): List<String> =
            dsl
                .selectFrom(SHARE_MOVEMENT)
                .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(at.society.id))
                .orderBy(SHARE_MOVEMENT.ID)
                .fetch { "${it.movementType} ${it.amount!!.stripTrailingZeros().toPlainString()}" }

        private fun assertBalances(
            at: Setting,
            bank: String,
            clearing: String,
            shares: String,
        ) = assertEquals(
            listOf(bank, clearing, shares),
            listOf(
                at.receiver.payer.bank,
                at.receiver.clearing,
                at.society.tenant.accounts
                    .getValue(AccountRole.SHARE_CAPITAL),
            ).map { balance(at, it) },
        )

        private fun balance(
            at: Setting,
            account: UUID,
        ): String = receipts.payouts.balance(at.receiver.payer, account).toPlainString()

        private fun JsonNode.parts(): List<String> =
            required("parts").toList().map { "${it.text("type")} ${it.text("amount")}" }

        private companion object {
            val PAYABLE = AccountRole.MEMBER_PAYABLE
            val DIVIDEND =
                PackFlags(
                    maxOwnership = "100",
                    dividendBases = """["YEAR_END_BALANCE"]""",
                    dividendNeedsRegulator = false,
                    dividendTax = "0",
                )
            val PAID_IN_CASH: Map<String, Any> =
                mapOf(
                    "dividend_basis" to "YEAR_END_BALANCE",
                    "dividend_eligibility" to "HOLDER_AT_YEAR_END",
                    "dividend_default_payout_route" to "CASH",
                )
        }

        /** Does what the job does once the batch [id] is approved. */
        private fun issue(
            payer: Payer,
            id: UUID,
        ) = context
            .getBean(IssuePayoutBatchJobRequestHandler::class.java)
            .run(IssuePayoutBatchJobRequest(payer.tenant.id, id))
    }

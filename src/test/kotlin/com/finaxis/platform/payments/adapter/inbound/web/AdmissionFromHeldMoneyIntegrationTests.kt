package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.adapter.inbound.web.MemberEntranceFeeTestSupport
import com.finaxis.platform.member.application.MemberActCommand
import com.finaxis.platform.member.application.MemberAdmissionService
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.shares.application.product.CreateShareProductCommand
import com.finaxis.platform.shares.application.product.ShareProductService
import com.finaxis.platform.shares.application.product.ShareProductVersionService
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareRefundRule
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * An entrance fee paid before admission (#583, ADR 0067 M6): the money waits for the applicant, and
 * the admission pays the fee and the first shares out of it, all in one step or not at all.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class AdmissionFromHeldMoneyIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        codec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
        private val context: ApplicationContext,
    ) : MemberEntranceFeeTestSupport(mockMvc, dsl, codec, organisationProvisioningService) {
        private val receiving = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)

        /** The society as the member tests and the payment tests see it. */
        private inner class Setting(
            val society: Society,
            val receiver: Receiver,
            val bank: UUID,
            val income: UUID,
            val capital: UUID,
        )

        @Test
        fun `admission pays the fee and the first shares out of what the applicant paid in`() {
            val at = setting()
            // No proof of payment is asked for: the receipt is the proof.
            val member = approved(at.society)
            assertEquals(listOf(NOT_HELD), problems(at, member))
            assertEquals(NOT_HELD, act(officer(at), member, "admit").expect(409).text("code"))
            with(requests) {
                val paid =
                    receipts.record(at.receiver, at.bank, member, "1500").expect(201)
                assertEquals(listOf("HELD 1500.00"), paid.parts())
                assertEquals(emptyList(), problems(at, member))

                act(officer(at), member, "admit").expect(200)

                assertEquals("ACTIVE", status(member))
                val receipt = internalReceipt(at)
                assertEquals(listOf("FEE 500.00", "SHARES 800.00"), receipt.parts())
                assertBalances(at, held = "-200", income = "-500", capital = "-800")
                refusesToUndo(at, receipt.required("receipt").id())
            }
        }

        /** What an admission was paid with stays: its fee is never given back. */
        private fun refusesToUndo(
            at: Setting,
            receipt: UUID,
        ) = with(requests) {
            val asked =
                receipts.requestReversal(at.receiver.payer.maker(), receipt).expect(201).id()
            receipts
                .decide(at.receiver.payer.checker(), asked, "approve")
                .refused(409, "member.admission_fee_final")
            assertBalances(at, held = "-200", income = "-500", capital = "-800")
        }

        @Test
        fun `less than the fee admits nobody, and exactly the fee leaves nothing held`() {
            val at = setting()
            val member = approved(at.society)
            with(requests) {
                receipts.record(at.receiver, at.bank, member, "499").expect(201)
                assertEquals(NOT_HELD, act(officer(at), member, "admit").expect(409).text("code"))
                receipts
                    .record(at.receiver, at.bank, member, "1", "reference" to "FT2")
                    .expect(201)
                act(officer(at), member, "admit").expect(200)
                assertEquals(listOf("FEE 500.00"), internalReceipt(at).parts())
                assertBalances(at, held = "0", income = "-500", capital = "0")
            }
        }

        @Test
        fun `the admission, its fee and its shares are written together or not at all`() {
            val at = setting()
            val member = approved(at.society)
            with(requests) {
                receipts.record(at.receiver, at.bank, member, "1500").expect(201)
            }
            val officer = officer(at)
            assertFailsWith<IllegalStateException> {
                atomicity(at).assertLeavesNoTrace(emptyMap()) {
                    admit(at, officer, member) { error("The last step failed.") }
                }
            }
            // The fee, the money that left what is held, and the shares.
            val written =
                mapOf(
                    "journal_entry" to 3L,
                    "receipt" to 1L,
                    "share_movement" to 1L,
                    "admitted" to 1L,
                )
            atomicity(at).assertLeavesNoTrace(written) { admit(at, officer, member) }
        }

        private fun admit(
            at: Setting,
            officer: AppPrincipalAuthenticationToken,
            member: UUID,
            last: () -> Unit = {},
        ) = receiving.payouts.tills.asTeller(at.receiver.payer.society, officer.principal.userId) {
            context
                .getBean(PostingTransactionBoundary::class.java)
                .execute("admission test") {
                    val actor = MemberActor(officer.principal.userId, at.society.tenant.id)
                    val result =
                        context
                            .getBean(MemberAdmissionService::class.java)
                            .admit(MemberActCommand(actor, member, version(member)))
                    last()
                    result
                }
        }

        private fun atomicity(at: Setting): FinancialTransactionAtomicityFixture {
            val organisation = at.society.tenant.id
            return FinancialTransactionAtomicityFixture(
                dsl,
                context.getBean(PlatformTransactionManager::class.java),
                listOf(
                    AtomicityProbe("journal_entry") {
                        it
                            .fetchCount(
                                JOURNAL_ENTRY,
                                JOURNAL_ENTRY.ORGANISATION_ID.eq(organisation),
                            ).toLong()
                    },
                    AtomicityProbe("receipt") {
                        it.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(organisation)).toLong()
                    },
                    AtomicityProbe("share_movement") {
                        it
                            .fetchCount(
                                SHARE_MOVEMENT,
                                SHARE_MOVEMENT.ORGANISATION_ID.eq(organisation),
                            ).toLong()
                    },
                    AtomicityProbe("admitted") {
                        it
                            .fetchCount(
                                MEMBER,
                                MEMBER.ORGANISATION_ID
                                    .eq(organisation)
                                    .and(MEMBER.STATUS.eq("ACTIVE")),
                            ).toLong()
                    },
                ),
            )
        }

        /** The one receipt of [at] that brought no new money. */
        private fun internalReceipt(at: Setting): JsonNode {
            val id =
                dsl
                    .select(RECEIPT.ID)
                    .from(RECEIPT)
                    .where(RECEIPT.ORGANISATION_ID.eq(at.society.tenant.id))
                    .and(RECEIPT.CHANNEL.eq("INTERNAL"))
                    .fetchSingle()
                    .value1()
            return with(requests) {
                get(at.receiver.payer.maker(), "${ApiPaths.RECEIPTS}/$id").expect(200)
            }
        }

        private fun JsonNode.parts(): List<String> =
            required("parts").toList().map { "${it.text("type")} ${it.text("amount")}" }

        /** What the fee read says stands in the way, apart from the branch that is not selected. */
        private fun problems(
            at: Setting,
            member: UUID,
        ): List<String> =
            read(at.society.officer, "$member/admission-fee")
                .required("problems")
                .toList()
                .map { it.asString() }
                .filterNot { it == "member.admission_branch_not_selected" }

        private fun officer(at: Setting) =
            AppPrincipalAuthenticationToken(
                at.society.approver.principal
                    .copy(branchId = at.society.branch),
            )

        private fun assertBalances(
            at: Setting,
            held: String,
            income: String,
            capital: String,
        ) = assertEquals(
            listOf("0", held, income, capital),
            listOf(at.receiver.clearing, at.receiver.held, at.income, at.capital).map {
                receiving.payouts.balance(at.receiver.payer, it).toPlainString()
            },
        )

        /** A Kenyan society that charges 500, asks 800 in shares and takes money by receipts. */
        private fun setting(): Setting {
            val society = society(kenya, fee = "500", minimumShares = "800")
            val organisation = society.tenant.id
            bind(organisation, kenya, limits = SHARE_VALUES)
            val people = seedUser("held-maker") to seedUser("held-checker")
            val tills = receiving.payouts.tills
            val tenant = tills.payments.adopt(organisation, society.branch, people)
            val payer = receiving.payouts.payer(tills.society(tenant))
            val receiver = receiving.receiver(payer, bylaws = true)
            val schema = JournalSchemaFixture(dsl)
            val income = schema.insertAccount(organisation, "4010", "INCOME")
            val capital =
                schema.insertControlAccount(
                    organisation,
                    "3010",
                    "EQUITY",
                    ControlSubledgerKind.SHARE_CAPITAL,
                )
            rule(receiver, "MEMBER_ENTRANCE_FEE", AccountRole.FEES, "ENTRANCE_FEE")
            rule(receiver, "SHARE_CONTRIBUTION", AccountRole.SHARE_CAPITAL, "SHARE_CAPITAL")
            val clearing = AccountRole.CLEARING to receiver.clearing
            chooseMappingSet(
                society,
                receiving.set(payer, mapOf(clearing, AccountRole.FEES to income)),
            )
            // Share terms are approved once every offset has a rule, whether or not one is made.
            val offsets =
                mapOf(
                    "PRINCIPAL" to AccountRole.PRINCIPAL,
                    "INTEREST" to AccountRole.INTEREST_RECEIVABLE,
                    "FEES" to AccountRole.FEES_RECEIVABLE,
                )
            offsets.forEach { (part, role) ->
                rule(receiver, "SHARE_OFFSET_$part", role, "LOAN_PAID", AccountRole.SHARE_CAPITAL)
            }
            val loans = schema.insertAccount(organisation, "1310", "ASSET")
            shares(
                receiver,
                mapOf(clearing, AccountRole.SHARE_CAPITAL to capital) +
                    offsets.values.associateWith { loans },
            )
            return Setting(society, receiver, receipts.bank(receiver), income, capital)
        }

        /** The rule of [event]: from the account of [from] to the one of [role]. */
        private fun rule(
            receiver: Receiver,
            event: String,
            role: AccountRole,
            fact: String,
            from: AccountRole = AccountRole.CLEARING,
        ) = receiving.payouts.tills.approveRule(
            receiver.tenant,
            receiver.payer.society.today,
            event,
            listOf(
                roleLeg(1, PostingSide.DEBIT, from).copy(amountSource = fact),
                roleLeg(2, PostingSide.CREDIT, role).copy(amountSource = fact),
            ),
        )

        /** A compulsory share product of [receiver], posting through [accounts]. */
        private fun shares(
            receiver: Receiver,
            accounts: Map<AccountRole, UUID>,
        ) {
            val tenant = receiver.tenant
            listOf(
                tenant.maker to "share_product.propose",
                tenant.checker to "share_product.approve",
            ).forEach { (person, code) ->
                receiving.payouts.tills.payments
                    .grant(tenant, person, code)
            }
            val maker = ShareActor(tenant.maker, tenant.id)
            withRequestContext {
                val product =
                    context.getBean(ShareProductService::class.java).create(
                        CreateShareProductCommand(maker, "ORD", "Shares", ShareClass.COMPULSORY),
                    )
                val versions = context.getBean(ShareProductVersionService::class.java)
                val version =
                    versions.propose(
                        maker,
                        product.id,
                        ShareTerms(
                            effectiveFrom = receiver.payer.society.today,
                            parValue = BigDecimal("20"),
                            minimumPaid = BigDecimal("800"),
                            transferable = false,
                            refundRule = ShareRefundRule.NEVER,
                            seizableOnDefault = false,
                            mappingSetId = receiving.set(receiver.payer, accounts),
                            regulatorApprovalReference = null,
                        ),
                    )
                versions.approve(ShareActor(tenant.checker, tenant.id), version.id)
            }
        }

        private companion object {
            const val NOT_HELD = "member.admission_fee_not_held"

            /** What the pack says of shares; no published pack says it yet. */
            val SHARE_VALUES =
                mapOf(
                    "share_refund_allowed" to "false",
                    "compulsory_shares_seizable" to "false",
                    "share_terms_increase_requires_approval" to "false",
                    "max_share_ownership_percent" to "\"100\"",
                    "share_buildup_initial_percent" to "\"100\"",
                    "share_buildup_months" to "12",
                ).map { (key, value) ->
                    ProposedParameter(key, null, value, "LN 82 of 2020, reg 14(3)")
                }
        }
    }

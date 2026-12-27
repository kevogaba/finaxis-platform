package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantCiphertext
import com.finaxis.platform.common.datakeys.TenantDataKeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.payments.PayoutFixture
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.adapter.outbound.persistence.MemberPayoutAccountCiphertextSource
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountService
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of where a member is paid (#572, ADR 0067 M4): a second person approves it, the
 * old account stays in use until then, and the details leave the store only for who decides.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class MemberPayoutAccountApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val envelopes: MemberPayoutAccountCiphertextSource,
        private val keys: TenantDataKeyService,
        context: ApplicationContext,
    ) {
        private val transactions = context.getBean(TransactionTemplate::class.java)
        private val decisions = context.getBean(MemberPayoutAccountService::class.java)
        private val organisations = context.getBean(OrganisationProvisioningService::class.java)
        private val fixture = PayoutFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val payouts = PayoutRequests(requests)

        @Test
        fun `an account is used once a second person approves it, and replaces the one before`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val first = payouts.account(payer, member)
                val proposed = payouts.propose(payer, member, "account" to "99887766").expect(201)
                assertEquals("PENDING", proposed.text("status"))
                assertEquals("****7766", proposed.text("account_masked"))
                payouts
                    .propose(payer, member)
                    .refused(409, "payments.payout_account_already_proposed")
                assertEquals("APPROVED", statuses(payer, member).getValue(first))

                val approved = payouts.decide(payer.checker(), member, proposed.id(), "approve")
                assertEquals("false", approved.expect(200).text("self_approved"))
                assertEquals(
                    mapOf(first to "ENDED", proposed.id() to "APPROVED"),
                    statuses(payer, member),
                )
                payouts
                    .decide(payer.checker(), member, proposed.id(), "approve")
                    .refused(409, STATE)
                payouts.decide(payer.checker(), member, proposed.id(), "end").expect(200)
                assertEquals(setOf("ENDED"), statuses(payer, member).values.toSet())
            }

        @Test
        fun `a member has one account for each channel and prefers one`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val bank = payouts.account(payer, member)
                val phone = payouts.account(payer, member, *PHONE)
                val listed = get(payer.maker(), accounts(member)).expect(200).items()
                assertEquals(
                    mapOf(bank to "false", phone to "true"),
                    listed.associate { it.id() to it.text("preferred") },
                )
                assertEquals(setOf("APPROVED"), listed.map { it.text("status") }.toSet())
            }

        @Test
        fun `two accounts approved at once leave one preferred`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val bank = payouts.propose(payer, member).expect(201).id()
                val phone = payouts.propose(payer, member, *PHONE).expect(201).id()
                lateinit var second: CompletableFuture<ResultActionsDsl>
                transactions.executeWithoutResult {
                    val actor = PaymentActor(payer.tenant.checker, payer.tenant.id)
                    decisions.approve(actor, member, bank)
                    second =
                        CompletableFuture.supplyAsync {
                            payouts.decide(payer.checker(), member, phone, "approve")
                        }
                    // It waits for the first decision, which has not committed yet.
                    assertThrows<TimeoutException> { second.get(1, TimeUnit.SECONDS) }
                }
                second.get(WAIT_SECONDS, TimeUnit.SECONDS).expect(200)
                assertEquals(
                    mapOf(bank to "false", phone to "true"),
                    get(payer.maker(), accounts(member))
                        .expect(200)
                        .items()
                        .associate { it.id() to it.text("preferred") },
                )
            }

        @Test
        fun `who may approve but not see payouts does not open the details`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val proposed = payouts.propose(payer, member).expect(201)
                val blind = Caller(payer.tenant.id, fixture.tills.payments.outsider())
                TenantAdminOrganisationFixture(organisations, dsl).grantTenantPermissionsExactly(
                    payer.tenant.id,
                    blind.user,
                    PaymentPermissions.PAYOUT_ACCOUNT_APPROVE,
                )
                get(blind, "${accounts(member)}/${proposed.id()}/details").expect(403)
                assertEquals(0, audit(payer).count { it.first == "member_payout_account.open" })
            }

        @Test
        fun `the proposer decides nothing, only they withdraw, and each refusal has one row`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val id = payouts.propose(payer, member).expect(201).id()
                payouts.decide(payer.maker(), member, id, "approve").refused(403, SELF)
                payouts.decide(payer.maker(), member, id, "reject", "No").refused(403, SELF)
                payouts
                    .decide(payer.checker(), member, id, "withdraw")
                    .refused(403, "payments.payout_account_not_proposer")
                assertEquals(
                    listOf("approve", "reject", "withdraw").map { "member_payout_account.$it" },
                    audit(payer, outcome = "DENIED").map { it.first }.sorted(),
                )
                payouts.decide(payer.maker(), member, id, "withdraw").expect(200)

                val again = payouts.propose(payer, member).expect(201).id()
                payouts
                    .decide(payer.checker(), member, again, "reject", " ")
                    .refused(422, "payments.reason_required")
                val rejected =
                    payouts.decide(payer.checker(), member, again, "reject", "Wrong bank")
                assertTrue(rejected.expect(200).required("decision_reason").isNull)
                val listed = get(payer.maker(), accounts(member)).expect(200).items()
                assertEquals("Wrong bank", listed.first().text("decision_reason"))
            }

        @Test
        fun `with the switch off the proposer approves, marked, but never rejects`() =
            with(requests) {
                val payer = fixture.payer()
                fixture.tills.payments.switchOff(
                    payer.tenant,
                    "require_maker_checker_for_member_payout_accounts",
                )
                val member = fixture.member(payer, "M-0001")
                val id = payouts.propose(payer, member).expect(201).id()
                payouts.decide(payer.maker(), member, id, "reject", "No").refused(403, SELF)
                val approved = payouts.decide(payer.maker(), member, id, "approve").expect(200)
                assertEquals("true", approved.text("self_approved"))
                val row = audit(payer).single { it.first == "member_payout_account.approve" }
                assertTrue("selfApproved" in row.second)
            }

        @Test
        fun `an account is what a file can name, for a member who is still one`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                listOf(
                    arrayOf("channel" to "CASH"),
                    arrayOf("holder_name" to "=Asha"),
                    arrayOf("bank_code" to null),
                    arrayOf("channel" to "MOBILE_MONEY"),
                    PHONE + ("account" to "0712345678"),
                ).forEach {
                    payouts
                        .propose(payer, member, *it)
                        .refused(422, "payments.payout_account_invalid")
                }
                dsl
                    .update(MEMBER)
                    .set(MEMBER.STATUS, "EXITED")
                    .set(MEMBER.EXITED_ON, MEMBER.ADMITTED_ON)
                    .where(MEMBER.ID.eq(member))
                    .execute()
                payouts
                    .propose(payer, member)
                    .refused(409, "payments.payout_account_member_not_active")
            }

        @Test
        fun `the details open for who decides, audited, and in no other answer or row`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                val proposed = payouts.propose(payer, member).expect(201)
                val details = "${accounts(member)}/${proposed.id()}/details"
                val opened = get(payer.checker(), details).expect(200)
                assertEquals("0110234567", opened.text("account"))
                assertEquals("Asha Mwangi", opened.text("holder_name"))
                val reader = Caller(payer.tenant.id, fixture.tills.payments.outsider())
                fixture.tills.payments.grant(
                    payer.tenant,
                    reader.user,
                    PaymentPermissions.PAYOUT_VIEW,
                )
                get(reader, details).expect(403)
                get(reader, accounts(member)).expect(200)

                val rows = audit(payer)
                assertEquals(1, rows.count { it.first == "member_payout_account.open" })
                val everything = rows.map { it.second } + proposed.toString() + sealed(payer)
                listOf("0110234567", "Mwangi").forEach { secret ->
                    everything.forEach { assertFalse(secret in it, secret) }
                }
                payouts
                    .decide(payer.checker(), member, proposed.id(), "approve")
                    .expect(200)
                get(payer.checker(), details).refused(409, STATE)
            }

        @Test
        fun `the details are sealed again on a rotation`() {
            val payer = fixture.payer()
            val member = fixture.member(payer, "M-0001")
            with(requests) { payouts.propose(payer, member).expect(201) }
            keys.rotate(payer.tenant.id, payer.tenant.maker, "rotate")
            val moved =
                transactions.execute {
                    TenantDataScope.within(payer.tenant.id) {
                        envelopes.reencryptBatch(payer.tenant.id, 2, BATCH)
                    }
                }
            assertEquals(1, moved)
            assertEquals(2, sealed(payer).single().let(TenantCiphertext::keyVersionOf))
        }

        @Test
        fun `an act is at the member's branch, and another society finds nothing`() =
            with(requests) {
                val payer = fixture.payer()
                val away = fixture.tills.branch(payer.tenant, "PAY-2")
                val here = fixture.member(payer, "M-0001")
                val there = fixture.member(payer, "M-0002", away)
                val id = payouts.propose(payer, there).expect(201).id()
                val local = Caller(payer.tenant.id, fixture.tills.payments.outsider())
                fixture.tills.payments.grant(
                    payer.tenant,
                    local.user,
                    PaymentPermissions.PAYOUT_ACCOUNT_APPROVE,
                    PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE,
                    branch = payer.tenant.branch,
                )
                get(local, accounts(there)).expect(403)
                payouts.decide(local, there, id, "approve").expect(403)
                get(local, accounts(here)).expect(200)
                send(local, accounts(here), PayoutRequests.BANK_DETAILS).expect(201)
                get(local, QUEUE).expect(403)

                val other = fixture.payer()
                get(other.maker(), accounts(there)).expect(404)
                payouts.decide(other.checker(), there, id, "approve").expect(404)
                assertEquals(0, get(other.maker(), QUEUE).expect(200).items().size)
                val waiting = get(payer.maker(), "$QUEUE?status=PENDING").expect(200).items()
                assertEquals(setOf(here, there), waiting.map { it.member() }.toSet())
                assertEquals(0, get(payer.maker(), "$QUEUE?status=ENDED").expect(200).items().size)
            }

        private fun statuses(
            payer: Payer,
            member: UUID,
        ): Map<UUID, String> =
            with(requests) {
                get(payer.maker(), accounts(member))
                    .expect(200)
                    .items()
                    .associate { it.id() to it.text("status") }
            }

        /** Each row's action and metadata. */
        private fun audit(
            payer: Payer,
            outcome: String = "SUCCESS",
        ): List<Pair<String, String>> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(payer.tenant.id))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                .and(AUDIT_EVENT.ACTION.startsWith("member_payout_account."))
                .fetch()
                .map { it.action!! to it.metadataJsonb.toString() }

        private fun sealed(payer: Payer): List<String> =
            dsl
                .selectFrom(MEMBER_PAYOUT_ACCOUNT)
                .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(payer.tenant.id))
                .fetch()
                .mapNotNull { it.beneficiaryEnc }

        private fun JsonNode.items(): List<JsonNode> = required("items").toList()

        private fun JsonNode.member(): UUID = UUID.fromString(text("member_id"))

        private companion object {
            const val WAIT_SECONDS = 30L
            const val QUEUE = ApiPaths.MEMBER_PAYOUT_ACCOUNTS
            const val STATE = "payments.payout_account_wrong_status"
            const val SELF = "payments.payout_account_self_decision"
            const val BATCH = 50
            val PHONE =
                arrayOf<Pair<String, Any?>>(
                    "channel" to "MOBILE_MONEY",
                    "account" to "+254712345678",
                    "bank_code" to null,
                    "branch_code" to null,
                )
        }
    }

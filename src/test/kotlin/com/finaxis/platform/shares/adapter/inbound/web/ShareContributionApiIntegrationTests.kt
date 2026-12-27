package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareContributionRequest
import com.finaxis.platform.shares.ShareContributionResult
import com.finaxis.platform.shares.ShareContributions
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.transaction.IllegalTransactionStateException
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * How a payment for shares is taken (#555, ADR 0064 W1, D6): by an officer over the API, and by
 * another module through [ShareContributions].
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareContributionApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val contributions: ShareContributions,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)
        private val transactions = context.getBean(PostingTransactions::class.java)

        @Test
        fun `an officer records a payment and a receipt number pays once`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")

            val paid = society.pays(member, "1000.00", "RCT-1").expect(201)

            assertEquals("CONTRIBUTION", paid.text("movement_type"))
            assertEquals("1000.00", paid.text("amount"))
            assertEquals("officer:RCT-1", paid.text("source_reference"))
            // Sent again under another idempotency key: the same payment, not a second one.
            val again = society.pays(member, "1000.00", "RCT-1").expect(201)
            assertEquals(paid.text("id"), again.text("id"))
            assertEquals(0, BigDecimal("1000").compareTo(totalOf(society)))
            society.pays(member, "500.00", "RCT-1").refused(
                409,
                "accounting.posting_request_conflict",
            )
            society.pays(member, "500.00", "RCT-2").expect(201)
            assertEquals(0, BigDecimal("1500").compareTo(totalOf(society)))
        }

        @Test
        fun `the receipt of a reversed payment never pays again`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val member = fixture.member(society, "M-0001")
            val paid = society.pays(member, "1000", "RCT-1").expect(201)
            val corrector =
                fixture.officer(society.id, SharePermissions.MOVEMENT_REVERSE, "journal.reverse")
            society
                .post(
                    corrector,
                    "${ApiPaths.SHARE_MOVEMENTS}/${paid.text("id")}/reversals",
                    mapOf("reason" to "Wrong amount"),
                ).expect(201)

            society.pays(member, "1000", "RCT-1").refused(409, "shares.contribution_reversed")

            assertEquals(0, BigDecimal.ZERO.compareTo(totalOf(society)))
            society.pays(member, "1000", "RCT-1-B").expect(201)
        }

        @Test
        fun `a payment is refused for who asks, who pays and what the request says`() {
            val society = fixture.society(cap = "20")
            val member = fixture.member(society, "M-0001")
            val leaver = fixture.member(society, "M-0002", status = "EXITING")

            society.pays(leaver, "1000", "RCT-1").refused(409, "shares.member_not_eligible")
            society.pays(uuidV7(), "1000", "RCT-1").refused(404, "resource_not_found")
            val outsider = fixture.products.outsider()
            society.pays(member, "1000", "RCT-1", by = outsider).refused(403, "forbidden")
            listOf("-1", "0x10", "1,000", "").forEach {
                society.pays(member, it, "RCT-1").refused(400, "validation_failed")
            }
            // The ledger keeps the number for good, so it has no room for a sentence.
            listOf("", "Paid by Asha", "R".repeat(61)).forEach {
                society.pays(member, "1000", it).refused(400, "validation_failed")
            }
            society.pays(member, "0", "RCT-1").refused(422, "shares.amount_invalid")
            society.pays(member, "0.001", "RCT-1").refused(422, "shares.amount_invalid")

            val capped = society.pays(member, "1234.56", "RCT-1")
            capped.refused(422, "shares.ownership_cap_exceeded")
            assertFalse("1234" in capped.body, "a refusal names the rule, never an amount")
            assertEquals(0, dsl.fetchCount(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)))
        }

        @Test
        fun `payments made at once into two products cannot together pass the cap`() {
            val society = fixture.society(cap = "60")
            val voluntary = fixture.product(society.tenant, "VOL", ShareClass.VOLUNTARY)
            val (payer, other) = listOf("M-0001", "M-0002").map { fixture.member(society, it) }
            listOf(payer, other).forEach { fixture.contribute(society, it, "1000") }

            // Either 500 alone makes 1500 of 2500, exactly the cap; both make 2000 of 3000.
            val answers =
                listOf(society.product, voluntary)
                    .map { product ->
                        CompletableFuture.supplyAsync {
                            society.pays(payer, "500", "RCT-$product", product = product)
                        }
                    }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

            assertEquals(listOf(201, 422), answers.map { it.status }.sorted(), "$answers")
            answers.single { it.status == 422 }.refused(422, "shares.ownership_cap_exceeded")
            assertEquals(0, BigDecimal("2500").compareTo(totalOf(society)))
            assertEquals(0, BigDecimal("1500").compareTo(heldBy(payer)))
        }

        @Test
        fun `another module pays in through the port, once and in its own transaction`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val request =
                ShareContributionRequest(
                    organisationId = society.id,
                    actorId = society.poster,
                    memberId = member,
                    shareProductId = society.product,
                    amount = BigDecimal("1000"),
                    sourceModule = "receipts",
                    sourceReference = "RCT-1",
                )
            assertThrows<IllegalTransactionStateException> { contributions.contribute(request) }

            val first = society.asModule { contributions.contribute(request) }
            val repeat = society.asModule { contributions.contribute(request) }

            assertFalse(first.receipt.replayed)
            assertTrue(repeat.receipt.replayed)
            assertEquals(first.shareMovementId, repeat.shareMovementId)
            assertEquals(first.receipt.journalEntryId, repeat.receipt.journalEntryId)
            // An officer's receipt of the same number is another payment.
            val officer = society.pays(member, "1000", "RCT-1").expect(201)
            assertNotEquals("${first.shareMovementId}", officer.text("id"))
            assertEquals(0, BigDecimal("2000").compareTo(heldBy(member)))

            // Nothing of the payment stays when the module's own work fails after it.
            val before = counts(society)
            assertThrows<IllegalStateException> {
                society.asModule {
                    contributions.contribute(request.copy(sourceReference = "RCT-2"))
                    error("the module failed")
                }
            }
            assertEquals(before, counts(society))
            val reserved = listOf("officer", "offset", "opening", "reversal", "transfer")
            (reserved + listOf("Receipts", "")).forEach { module ->
                assertThrows<IllegalArgumentException> {
                    society.asModule {
                        contributions.contribute(request.copy(sourceModule = module))
                    }
                }
            }
            val capped = fixture.society(cap = "20")
            val refusal =
                assertThrows<ApplicationException> {
                    capped.asModule {
                        contributions.contribute(
                            request.copy(
                                organisationId = capped.id,
                                actorId = capped.poster,
                                memberId = fixture.member(capped, "M-0001"),
                                shareProductId = capped.product,
                                amount = BigDecimal("1001"),
                            ),
                        )
                    }
                }
            assertEquals("shares.ownership_cap_exceeded", refusal.code)
        }

        private fun Society.asModule(
            payment: () -> ShareContributionResult,
        ): ShareContributionResult {
            lateinit var result: ShareContributionResult
            fixture.asOfficer(this, poster, branch) {
                transactions.execute("module payment test") {
                    result = payment()
                    result.receipt
                }
            }
            return result
        }

        private fun counts(society: Society): List<Int> =
            listOf(
                dsl.fetchCount(SHARE_MOVEMENT, SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id)),
                dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)),
            )

        private fun totalOf(society: Society): BigDecimal =
            dsl
                .fetchSingle(
                    SHARE_CAPITAL_TOTAL,
                    SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id),
                ).paidAmount!!

        private fun heldBy(member: UUID): BigDecimal =
            dsl
                .select(SHARE_BALANCE.PAID_AMOUNT)
                .from(SHARE_BALANCE)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
                .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
                .fetch { it.value1()!! }
                .reduce(BigDecimal::add)

        @Suppress("LongParameterList") // Named at each call; most take the defaults.
        private fun Society.pays(
            member: UUID,
            amount: String,
            receipt: String,
            by: UUID = poster,
            product: UUID = this.product,
        ): Answer =
            post(
                by,
                ApiPaths.SHARE_CONTRIBUTIONS,
                mapOf(
                    "member_id" to member,
                    "share_product_id" to product,
                    "amount" to amount,
                    "receipt_number" to receipt,
                ),
            )

        private fun Society.post(
            by: UUID,
            path: String,
            body: Map<String, Any?>,
        ): Answer {
            val response =
                mockMvc
                    .post(path) {
                        with(authentication(token(by)))
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, "${uuidV7()}")
                        contentType = MediaType.APPLICATION_JSON
                        content = apiJsonCodec.mapper.writeValueAsString(body)
                    }.andReturn()
                    .response
            return Answer(response.status, response.contentAsString)
        }

        private data class Answer(
            val status: Int,
            val body: String,
        )

        private fun Answer.expect(expected: Int): JsonNode {
            assertEquals(expected, status, body)
            return apiJsonCodec.mapper.readTree(body)
        }

        private fun Answer.refused(
            status: Int,
            code: String,
        ) = assertEquals(code, expect(status).text("code"))

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun Society.token(user: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions =
                        setOf(SharePermissions.MOVEMENT_POST, SharePermissions.MOVEMENT_REVERSE),
                ),
            )

        private companion object {
            const val TIMEOUT_SECONDS = 60L
        }
    }

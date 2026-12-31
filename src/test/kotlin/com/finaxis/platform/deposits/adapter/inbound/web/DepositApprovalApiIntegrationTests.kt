package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DeclaredInterestFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The one list of what waits for a decision in deposits and savings (#585): each person sees what
 * they may decide, where they may, and never what they asked for themselves.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class DepositApprovalApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val apiJsonCodec: ApiJsonCodec,
        dsl: DSLContext,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val interest = DeclaredInterestFixture(context, dsl, database)
        private val fixture = interest.deposits

        /** A society where something of each kind waits, the oldest first in [waiting]. */
        private inner class Setting {
            val books = interest.books()
            val society = books.society
            val member = fixture.member(society, "M-0001")
            val savings = fixture.openSavings(society, member)
            val asker = person(society, *MAINTAIN)
            val everything = person(society, *APPROVE)
            val freeze: UUID
            val order: UUID
            val declaration: UUID
            val bosaTerms: UUID
            val savingsTerms: UUID

            init {
                fixture.credit(society, member, CreditTarget.Account(savings), "1000")
                fixture.contribute(society, member, "10000")
                freeze = ask(BosaPolicy, bosa(), "kind" to "FREEZE")
                order =
                    ask(
                        SavingsPolicy,
                        savings,
                        "kind" to "PLACE_HOLD",
                        "legal_order" to mapOf("amount" to "300", "reference" to "Case 7"),
                    )
                bosaTerms = terms(BosaPolicy, DepositProductType.MEMBER_DEPOSIT, "DEP2")
                savingsTerms = terms(SavingsPolicy, DepositProductType.ORDINARY, "SAV2")
                interest.endYear(society)
                declaration = interest.pending(books).id
            }

            val waiting = listOf(freeze, order, bosaTerms, savingsTerms, declaration)

            private fun bosa(): UUID =
                items(person(society, DepositPermissions.BOSA_DEPOSIT_VIEW), ApiPaths.BOSA_ACCOUNTS)
                    .single()
                    .id()

            private fun terms(
                policy: FamilyPolicy,
                type: DepositProductType,
                code: String,
            ): UUID = fixture.proposeTerms(society.tenant, policy, type, code).second

            private fun ask(
                policy: FamilyPolicy,
                account: UUID,
                vararg what: Pair<String, Any>,
            ): UUID {
                val accounts =
                    if (policy == BosaPolicy) ApiPaths.BOSA_ACCOUNTS else ApiPaths.SAVINGS_ACCOUNTS
                val asked =
                    mockMvc.post("$accounts/$account/requests") {
                        with(authentication(asker))
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            apiJsonCodec.mapper.writeValueAsString(
                                mapOf("reason" to "Court order", *what),
                            )
                    }
                return asked.expect(201).id()
            }
        }

        @Test
        fun `whoever decides everything sees every request once, the oldest first`() {
            val at = Setting()

            val rows = items(at.everything, PATH)

            assertEquals(at.waiting, rows.map { it.id("record_id") })
            assertEquals(
                listOf(
                    listOf("BOSA_ACCOUNT_REQUEST", "FREEZE", null),
                    listOf("SAVINGS_ACCOUNT_REQUEST", "PLACE_HOLD", "300.00"),
                    listOf("BOSA_PRODUCT_TERMS", null, null),
                    listOf("SAVINGS_PRODUCT_TERMS", null, null),
                    listOf("BOSA_INTEREST", "YEAR", "1000.00"),
                ),
                rows.map { row -> listOf("type", "kind", "amount").map { row.textOrNull(it) } },
            )
            val ofAccount = rows[1]
            assertEquals(at.savings, ofAccount.id("parent_record_id"))
            assertEquals(at.member, ofAccount.id("member_id"))
            assertEquals(at.society.branch, ofAccount.id("branch_id"))
            assertEquals("Product DEP2", rows[2].required("label").asString())
            assertTrue(rows.last().required("branch_id").isNull)
            assertTrue(rows.none { "Case 7" in "$it" || "Court order" in "$it" })
            assertEquals(5, count(at.everything).required("total").asInt())
        }

        @Test
        fun `one type or one branch is asked for, a page at a time`() {
            val at = Setting()
            val other = fixture.branch(at.society.id, "WEST")

            assertEquals(
                listOf(at.order),
                records(at.everything, "?type=SAVINGS_ACCOUNT_REQUEST"),
            )
            assertEquals(
                listOf(at.freeze, at.order),
                records(at.everything, "?branch_id=${at.society.branch}"),
            )
            assertEquals(emptyList(), records(at.everything, "?branch_id=$other"))
            assertEquals(at.waiting.drop(3).take(1), records(at.everything, "?page=3&size=1"))
            get(at.everything, "$PATH?type=REFUND").expect(400)
        }

        @Test
        fun `each family is decided with its own permission, at the branches where it is held`() {
            val at = Setting()
            val other = fixture.branch(at.society.id, "WEST")
            val savingsOnly = person(at.society, DepositPermissions.SAVINGS_APPROVE)
            assertEquals(listOf(at.order), records(savingsOnly))
            val counted = count(savingsOnly).required("by_type")
            assertEquals(listOf("SAVINGS_ACCOUNT_REQUEST"), counted.propertyNames().toList())

            val here =
                person(
                    at.society,
                    DepositPermissions.BOSA_DEPOSIT_APPROVE,
                    branch = at.society.branch,
                )
            assertEquals(listOf(at.freeze), records(here))
            assertEquals(emptyList(), records(here, "?branch_id=$other"))
            val elsewhere =
                person(at.society, DepositPermissions.BOSA_DEPOSIT_APPROVE, branch = other)
            assertEquals(emptyList(), records(elsewhere))
            get(savingsOnly, "$PATH?type=BOSA_INTEREST").expect(403)
            get(at.asker, PATH).expect(403)
        }

        @Test
        fun `what somebody asked for themselves is listed apart`() {
            val at = Setting()
            fixture.grant(at.society.id, at.asker.principal.userId, *APPROVE)
            val both = token(at.society, at.asker.principal.userId, *APPROVE)

            assertEquals(at.waiting.drop(2), records(both))
            assertEquals(at.waiting.take(2), records(both, "?own=true"))
            assertEquals(3, count(both).required("total").asInt())
            assertEquals(2, count(both, "?own=true").required("total").asInt())
        }

        @Test
        fun `another tenant's requests are never listed`() {
            Setting()
            val stranger = fixture.society()

            assertEquals(emptyList(), records(person(stranger, *APPROVE)))
        }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(by)) }

        private fun items(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): List<JsonNode> =
            get(by, path)
                .expect(200)
                .required("items")
                .values()
                .toList()

        private fun records(
            by: AppPrincipalAuthenticationToken,
            query: String = "",
        ): List<UUID> = items(by, "$PATH$query").map { it.id("record_id") }

        private fun count(
            by: AppPrincipalAuthenticationToken,
            query: String = "",
        ): JsonNode = get(by, "$PATH/pending-count$query").expect(200)

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.id(field: String = "id"): UUID =
            UUID.fromString(required(field).asString())

        private fun JsonNode.textOrNull(field: String): String? =
            required(field).takeUnless { it.isNull }?.asString()

        private fun person(
            society: Society,
            vararg codes: String,
            branch: UUID? = null,
        ) = token(society, fixture.officer(society.id, *codes, branch = branch), *codes)

        private fun token(
            society: Society,
            person: UUID,
            vararg codes: String,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = person,
                keycloakSubject = "subject-$person",
                organisationId = society.id,
                membershipId = uuidV7(),
                branchId = society.branch,
                email = "$person@deposits.test",
                fullName = "Deposit officer",
                permissions = codes.toSet(),
            ),
        )

        private companion object {
            const val PATH = ApiPaths.DEPOSIT_APPROVALS
            val MAINTAIN =
                arrayOf(
                    DepositPermissions.BOSA_DEPOSIT_MAINTAIN,
                    DepositPermissions.SAVINGS_MAINTAIN,
                )
            val APPROVE =
                arrayOf(
                    DepositPermissions.BOSA_DEPOSIT_APPROVE,
                    DepositPermissions.SAVINGS_APPROVE,
                    DepositPermissions.UNCLAIMED_ASSET_APPROVE,
                    DepositPermissions.BOSA_INTEREST_APPROVE,
                    DepositPermissions.BOSA_PRODUCT_APPROVE,
                    DepositPermissions.SAVINGS_PRODUCT_APPROVE,
                )
        }
    }

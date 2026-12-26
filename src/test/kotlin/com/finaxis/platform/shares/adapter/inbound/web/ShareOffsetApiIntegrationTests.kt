package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareOffsetRequest
import com.finaxis.platform.shares.ShareOffsets
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqSharePersonalData
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.SharePermissions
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
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Full-stack proof of `/api/v1/share-offsets` (#558, ADR 0064 S5, S17, S19): who reads an offset,
 * and how a person refuses or withdraws one that a lender asked for.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareOffsetApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)
        private val offsets = context.getBean(ShareOffsets::class.java)
        private val transactions = context.getBean(PostingTransactionBoundary::class.java)
        private val personalData = context.getBean(JooqSharePersonalData::class.java)
        private val transactionManager = context.getBean(PlatformTransactionManager::class.java)

        @Test
        fun `an offset is rejected with a reason or withdrawn by who asked`() {
            val society = society()
            val member = holder(society, society.branch)
            val (asker, checker) = society.officer() to society.officer()
            val (first, second) = List(2) { request(society, asker, member) }

            reject(checker, first, " ").expect(400)
            refused(403, "shares.offset_self_decision") { reject(asker, first) }
            val rejected = reject(checker, first, "The member has paid").expect(200)
            assertNoTypedReason(rejected)
            refused(403, "shares.offset_not_requester") { withdraw(checker, second) }
            val withdrawn = withdraw(asker, second).expect(200)
            assertNoTypedReason(withdrawn)
            assertEquals("WITHDRAWN", withdrawn.text("status"))
            refused(409, "shares.offset_not_pending") { reject(checker, second) }

            val page = get(asker, OFFSETS).expect(200).items()
            assertEquals(listOf("WITHDRAWN", "REJECTED"), page.map { it.text("status") })
            val one = get(asker, "$OFFSETS?status=REJECTED").expect(200).items().single()
            assertEquals(rejected.id(), one.id())
            assertEquals("The member has paid", one.text("decision_reason"))
            assertEquals(one, get(asker, "$OFFSETS/$first").expect(200))
            assertEquals("DEFAULT_SEIZURE", one.text("kind"))
            assertEquals("LOAN-1", one.text("loan_reference"))
            assertEquals("500.00", one.text("amount"))
            assertEquals("01-06-2093", one.text("notice_given_on"))
            assertEquals(1, one.required("approving_officers").size())
        }

        @Test
        fun `an offset is seen and refused at the branch of its account`() {
            val society = society()
            val two = fixture.branch(society.id, "TWO")
            val here = request(society, society.officer(), holder(society, society.branch))
            val there = society.officer(branch = two)

            assertEquals(emptyList(), get(there, OFFSETS).expect(200).items())
            get(there, "$OFFSETS/$here").expect(403)
            reject(there, here).expect(403)
            get(society().officer(), "$OFFSETS/$here").expect(404)
            get(there, "$OFFSETS?size=101").expect(400)
        }

        @Test
        fun `erasing the member keeps the offset without what was typed`() {
            val society = society()
            val member = holder(society, society.branch)
            val asker = society.officer()
            val offset = request(society, asker, member)
            reject(society.officer(), offset, "Asha has paid").expect(200)
            assertEquals(listOf("In arrears", "Asha has paid"), notes(society, member))

            TransactionTemplate(transactionManager).executeWithoutResult {
                personalData.erase(society.id, member, society.poster)
            }

            assertEquals(listOf("[erased]", "[erased]"), notes(society, member))
            assertEquals("500.00", get(asker, "$OFFSETS/$offset").expect(200).text("amount"))
        }

        private fun assertNoTypedReason(answer: JsonNode) =
            listOf("request_reason", "decision_reason").forEach {
                assertFalse(answer.has(it), "$it in $answer")
            }

        private fun notes(
            society: Society,
            member: UUID,
        ) = personalData.of(society.id, member).single().notes

        private fun society() =
            fixture.society(PackFlags(maxOwnership = "100", offsetNoticeDays = 0))

        /** A member of [branch] who paid 1500 for shares that may be seized. */
        private fun holder(
            society: Society,
            branch: UUID,
        ): UUID {
            val product = fixture.product(society.tenant, "SEZ", seizable = true)
            val member = fixture.member(society, "M-0001", branch = branch)
            fixture.contribute(society, member, "1500", product = product)
            return member
        }

        /** Asks as a lender would, for the person [by] names. */
        private fun request(
            society: Society,
            by: AppPrincipalAuthenticationToken,
            member: UUID,
        ): UUID {
            val asker = by.principal.userId
            val request =
                ShareOffsetRequest(
                    organisationId = society.id,
                    actorId = asker,
                    shareAccountId =
                        dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)).id!!,
                    kind = ShareOffsetKind.DEFAULT_SEIZURE,
                    loanReference = "LOAN-1",
                    amount = BigDecimal("500"),
                    noticeGivenOn = society.tenant.today,
                    approvingOfficers = setOf(asker),
                    reason = "In arrears",
                )
            return fixture.asOfficer(society, asker, society.branch) {
                transactions.execute("share offset test") { offsets.request(request) }
            }
        }

        private fun reject(
            by: AppPrincipalAuthenticationToken,
            offset: UUID,
            reason: String = "No",
        ) = post(by, "$OFFSETS/$offset/reject", mapOf("reason" to reason))

        private fun withdraw(
            by: AppPrincipalAuthenticationToken,
            offset: UUID,
        ) = post(by, "$OFFSETS/$offset/withdraw", null)

        private fun post(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>?,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(by)) }

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        /** Someone who may ask for and decide offsets, tenant-wide or at [branch] only. */
        private fun Society.officer(branch: UUID? = null) =
            token(
                fixture.officer(
                    id,
                    SharePermissions.OFFSET_REQUEST,
                    SharePermissions.OFFSET_APPROVE,
                    branch = branch,
                ),
                session = branch ?: this.branch,
            )

        private fun Society.token(
            user: UUID,
            session: UUID = branch,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = id,
                membershipId = uuidV7(),
                branchId = session,
                email = "$user@shares.test",
                fullName = "Share test",
                permissions =
                    setOf(
                        SharePermissions.ACCOUNT_VIEW,
                        SharePermissions.OFFSET_REQUEST,
                        SharePermissions.OFFSET_APPROVE,
                    ),
            ),
        )

        private companion object {
            const val OFFSETS = ApiPaths.SHARE_OFFSETS
        }
    }

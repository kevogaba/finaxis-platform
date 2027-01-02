package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanAccountFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.LoanProductRows
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.application.capital.CoreCapitalService
import com.finaxis.platform.lending.application.capital.CoreCapitalTerms
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyService
import com.finaxis.platform.lending.application.policy.LoanPolicyTerms
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.domain.StageScope
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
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
import java.util.UUID
import kotlin.test.assertEquals

/**
 * What waits for one person in lending (#603): the applications they may still decide on, and the
 * list of every other decision, each at the branches where they may take it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanWorkListsApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        private val context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)
        private val reviews = LoanReviewFixture(context, dsl, database, api)
        private val accounts = LoanAccountFixture(context, dsl, database)
        private val payouts = LoanPayoutFixture(context, dsl, database, api)
        private val lending = reviews.offices.lending

        @Test
        fun `an application waits for whoever may decide at its open stage`() {
            val at = reviews.office()
            val id = reviews.handedIn(at)
            val appraiser = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            val reader = reviews.officer(at, LendingPermissions.LOAN_VIEW)

            assertEquals(listOf(id), waiting(at, appraiser))
            listOf(board, reader, at.captor).forEach { assertEquals(emptyList(), waiting(at, it)) }

            reviews.decide(at, id, appraiser, "CONFIRM").expect(200)
            assertEquals(emptyList(), waiting(at, appraiser))
            assertEquals(listOf(id), waiting(at, board))

            reviews.decide(at, id, board, "APPROVE").expect(200)
            assertEquals(emptyList(), waiting(at, board))
        }

        @Test
        fun `it never waits for who took part in this round`() {
            val at = reviews.office()
            val every =
                lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_APPRAISE,
                    LendingPermissions.LOAN_BOARD_APPROVE,
                    LendingPermissions.APPLICATION_CAPTURE,
                )
            reviews.handedIn(at.copy(captor = every))
            assertEquals(emptyList(), waiting(at, every))

            val id = reviews.handedIn(at)
            assertEquals(listOf(id), waiting(at, every))
            reviews.decide(at, id, every, "CONFIRM").expect(200)
            assertEquals(emptyList(), waiting(at, every))
        }

        @Test
        fun `it never waits for the applicant, a relative or who signs for a group`() {
            val at = payouts.office()
            val member = lending.member(at.tenant)
            val relative = lending.member(at.tenant)
            val (own, related) = insider(at, member, null) to insider(at, relative, member)
            val stranger = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            val group = payouts.group(at, listOf(member, lending.member(at.tenant)))
            val ofMember = reviews.handedIn(at, member = member)
            val ofRelative = reviews.handedIn(at, member = relative)
            val ofGroup = reviews.handedIn(at, member = group)
            val ofOther = reviews.handedIn(at)

            listOf(own, related).forEach {
                assertEquals(listOf(ofOther), waiting(at, it))
                reviews
                    .decide(at, ofGroup, it, "CONFIRM")
                    .refused(403, "lending.decider_is_interested")
            }
            assertEquals(
                setOf(ofMember, ofRelative, ofGroup, ofOther),
                waiting(at, stranger).toSet(),
            )
        }

        @Test
        fun `at one branch only its applications wait, and none for the whole society`() {
            val local = LoanProductFixture.BOARD.copy(type = LoanStageType.RECOMMENDATION)
            val at =
                reviews.office(
                    listOf(
                        local.copy(scope = StageScope.BRANCH),
                        LoanProductFixture.BOARD.copy(sequence = 2, scope = StageScope.TENANT),
                    ),
                )
            val id = reviews.handedIn(at)
            reviews.appraise(at, id)
            val codes =
                arrayOf(LendingPermissions.LOAN_RECOMMEND, LendingPermissions.LOAN_BOARD_APPROVE)
            val here = atBranch(at, at.tenant.branch, *codes)
            val elsewhere = atBranch(at, MemberSchemaFixture(dsl).branch(at.tenant.id, "W"), *codes)

            assertEquals(listOf(id), waiting(at, here))
            assertEquals(emptyList(), waiting(at, elsewhere))
            val officer = reviews.officer(at, LendingPermissions.LOAN_RECOMMEND)
            reviews.decide(at, id, officer, "RECOMMEND").expect(200)
            assertEquals(emptyList(), waiting(at, here))
            val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
            assertEquals(listOf(id), waiting(at, board))
        }

        @Test
        fun `every other decision is in one list, the oldest first`() {
            val at = accounts.office()
            askEverything(at)
            val checker = lending.officer(at.tenant.id, *APPROVE)

            val rows = records(at, checker)
            assertEquals(
                listOf("WAIVER", "PRODUCT_TERMS", "APPROVAL_POLICY", "CORE_CAPITAL") +
                    listOf("INSIDER_END", "INSIDER"),
                rows.map { it.text("type") },
            )
            val capital = rows.single { it.text("type") == "CORE_CAPITAL" }
            assertEquals("9000000.00" to "KES", capital.amountAndCurrency())
            assertEquals(at.tenant.today.asApiDate(), capital.text("label"))
            val insider = rows.single { it.text("type") == "INSIDER" }
            assertEquals(true, insider.required("label").isNull)
            assertEquals("EMPLOYEE", insider.text("kind"))
            val waiver = rows.single { it.text("type") == "WAIVER" }
            assertEquals("56.00" to "KES", waiver.amountAndCurrency())
            assertEquals("${at.tenant.branch}", waiver.text("branch_id"))

            val counted = api.get(at.tenant.id, checker, "$APPROVALS/pending-count").expect(200)
            assertEquals("6", counted.text("total"))
            assertEquals("1", counted.required("by_type").text("INSIDER_END"))
            val terms = records(at, checker, "?type=PRODUCT_TERMS")
            assertEquals(listOf("School fees"), terms.map { it.text("label") })
            val here = records(at, checker, "?branch_id=${at.tenant.branch}")
            assertEquals(listOf("WAIVER"), here.map { it.text("type") })
        }

        @Test
        fun `each sees what they may decide, and their own apart`() {
            val at = accounts.office()
            askEverything(at)
            val maker = at.tenant.maker
            assertEquals(5, records(at, maker, "?own=true").size)
            assertEquals(emptyList(), records(at, maker))

            val waivers = atBranch(at, at.tenant.branch, LendingPermissions.LOAN_WAIVER_APPROVE)
            assertEquals(listOf("WAIVER"), records(at, waivers).map { it.text("type") })
            api.get(at.tenant.id, waivers, "$APPROVALS?type=INSIDER").expect(403)
            val capital = atBranch(at, at.tenant.branch, LendingPermissions.CORE_CAPITAL_APPROVE)
            api.get(at.tenant.id, capital, APPROVALS).expect(403)
            val reader = reviews.officer(at, LendingPermissions.LOAN_VIEW)
            listOf("", "/pending-count").forEach {
                api.get(at.tenant.id, reader, "$APPROVALS$it").expect(403)
            }
            val foreign = accounts.office()
            assertEquals(emptyList(), records(foreign, foreign.tenant.checker))
        }

        /** Asks for one of each kind; all but the waiver are the maker's. */
        private fun askEverything(at: Office) {
            val tenant = at.tenant
            val loan = accounts.paidOut(at)
            val penalty = LoanParts(penalty = BigDecimal("56"))
            accounts.move(at, loan, LoanPostingEvent.LOAN_PENALTY, penalty)
            val asker = reviews.officer(at, LendingPermissions.LOAN_WAIVER_REQUEST)
            val waiver = mapOf("kind" to "PENALTY_WAIVER", "amount" to "56", "reason" to "Ours")
            api
                .post(tenant.id, asker, "${ApiPaths.LOANS}/${loan.id}/waivers", waiver)
                .expect(201)
            val rows = LoanProductRows(dsl)
            val product =
                rows.product(tenant.id) {
                    code = "SCHOOL"
                    name = "School fees"
                }
            val references =
                LoanProductRows.References(at.society.mappingSet, at.society.policy)
            rows.version(product, references, tenant.maker, tenant.today)
            val actor = LendingActor(tenant.maker, tenant.id)
            withRequestContext {
                val stages = listOf(LoanProductFixture.BOARD)
                context
                    .getBean(LoanApprovalPolicyService::class.java)
                    .propose(actor, LoanPolicyTerms("NEW", "New", tenant.today, stages))
                context
                    .getBean(CoreCapitalService::class.java)
                    .propose(actor, CoreCapitalTerms(tenant.today, CAPITAL, "Audited"))
            }
            val ending = entry(at, lending.member(tenant), null, null)
            api
                .post(tenant.id, tenant.checker, "${ApiPaths.LOAN_INSIDERS}/$ending/approve")
                .expect(200)
            val end = mapOf("ends_on" to tenant.today.asApiDate())
            api
                .post(tenant.id, tenant.maker, "${ApiPaths.LOAN_INSIDERS}/$ending/end", end)
                .expect(200)
            entry(at, lending.member(tenant), null, null)
        }

        /** Enters somebody in the register who may appraise, and returns their login. */
        private fun insider(
            at: Office,
            member: UUID,
            relative: UUID?,
        ): UUID {
            val login = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
            entry(at, member, relative, login)
            return login
        }

        private fun entry(
            at: Office,
            member: UUID,
            relative: UUID?,
            login: UUID?,
        ): UUID {
            val body =
                mapOf(
                    "member_id" to member,
                    "capacity" to if (relative == null) "EMPLOYEE" else "RELATED",
                    "related_to_member_id" to relative,
                    "relationship" to relative?.let { "SPOUSE" },
                    "user_account_id" to login,
                    "effective_from" to at.tenant.today.asApiDate(),
                )
            return api
                .post(at.tenant.id, at.tenant.maker, ApiPaths.LOAN_INSIDERS, body)
                .expect(201)
                .id()
        }

        /** Somebody who holds [codes] at [branch] alone. */
        private fun atBranch(
            at: Office,
            branch: UUID,
            vararg codes: String,
        ): UUID {
            val person = lending.outsider()
            withRequestContext {
                TenantAdminOrganisationFixture(
                    context.getBean(OrganisationProvisioningService::class.java),
                    dsl,
                ).grantBranchPermissionsWithViews(at.tenant.id, branch, person, *codes)
            }
            return person
        }

        private fun waiting(
            at: Office,
            person: UUID,
        ): List<UUID> =
            api
                .get(at.tenant.id, person, "${ApiPaths.LOAN_APPLICATIONS}?waiting_for_me=true")
                .expect(200)
                .items()
                .map { it.id() }

        private fun records(
            at: Office,
            person: UUID,
            query: String = "",
        ): List<JsonNode> = api.get(at.tenant.id, person, "$APPROVALS$query").expect(200).items()

        private fun JsonNode.amountAndCurrency() = text("amount") to text("currency_code")

        private companion object {
            val CAPITAL = BigDecimal("9000000")
            const val APPROVALS = ApiPaths.LOAN_APPROVALS
            val APPROVE =
                arrayOf(
                    LendingPermissions.LOAN_WAIVER_APPROVE,
                    LendingPermissions.PRODUCT_APPROVE,
                    LendingPermissions.POLICY_APPROVE,
                    LendingPermissions.INSIDER_APPROVE,
                    LendingPermissions.CORE_CAPITAL_APPROVE,
                )
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                    LendingPermissions.LOAN_WAIVER_REQUEST,
                )
        }
    }

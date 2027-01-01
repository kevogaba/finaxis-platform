package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Companion.ANSWERS
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanProductFixture
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.AmountBand
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of the loan application routes (#608, ADR 0069 N4): a draft its author
 * completes, a submission that fixes who has to look at it, and a withdrawal.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanApplicationApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = LoanApplicationFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)

        @Test
        fun `a draft is written down, changed by its author and handed in once`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val started =
                start(at, member, mapOf("amount" to "50000.00", "instalments" to 12)).expect(201)
            assertEquals(listOf("DRAFT", "0"), started.said("status", "row_version"))
            val id = started.id()
            submit(at, id, 0).refused(422, "lending.application_incomplete")

            val other = fixture.captor(at.tenant.id)
            val answers = mapOf("row_version" to 0, "answers" to ANSWERS)
            api
                .put(at.tenant.id, other, "$PATH/$id", answers)
                .refused(403, "lending.application_not_captor")
            assertEquals(1, denied(at, "loan_application.amend"))
            assertEquals(
                "1",
                api
                    .put(at.tenant.id, at.captor, "$PATH/$id", answers)
                    .expect(200)
                    .text("row_version"),
            )
            submit(at, id, 0).refused(409, "lending.application_stale")

            // Anyone who may capture there may hand it in.
            val submitted = submit(at, id, 1, other).expect(200)
            assertEquals("IN_REVIEW", submitted.text("status"))
            submit(at, id, submitted.version()).refused(409, "lending.application_wrong_state")

            val read = get(at, "/$id").expect(200)
            val application = read.required("application")
            assertListedWithItsProduct(at, application)
            assertEquals(
                listOf("50000.00", "KES", "1", "A dairy cow", "AGRICULTURE"),
                application.said(
                    "requested_amount",
                    "currency_code",
                    "round",
                    "purpose",
                    "economic_sector",
                ),
            )
            assertEquals(
                listOf(
                    "$other",
                    "${at.captor}",
                    at.tenant.today
                        .plusDays(14)
                        .asApiDate(),
                ),
                application.said("submitted_by", "captured_by", "decide_by"),
            )
            assertEquals(listOf("APPRAISAL OPEN", "BOARD WAITING"), read.stages())
            assertFalse(read.toString().contains("finances"))
            assertEquals(
                listOf("SUBMIT", "OPEN_REVIEW"),
                dsl
                    .selectFrom(LOAN_APPLICATION_TRANSITION_LOG)
                    .where(LOAN_APPLICATION_TRANSITION_LOG.ENTITY_ID.eq(id))
                    .orderBy(LOAN_APPLICATION_TRANSITION_LOG.ID)
                    .fetch(LOAN_APPLICATION_TRANSITION_LOG.TRANSITION_NAME),
            )
        }

        private fun assertListedWithItsProduct(
            at: Office,
            application: JsonNode,
        ) {
            val id = application.text("id")
            val listed = get(at, "").expect(200).items().first { it.text("id") == id }
            assertEquals(application.text("loan_product_id"), listed.text("loan_product_id"))
            assertTrue(listed.text("loan_product_name").isNotBlank())
        }

        @Test
        fun `the policy decides who looks at a loan by its amount and by who asks`() {
            val limit = BigDecimal("100000")
            val board = LoanProductFixture.BOARD
            val stages =
                listOf(
                    board.copy(
                        type = LoanStageType.APPROVAL,
                        band = AmountBand(BigDecimal.ZERO, limit),
                    ),
                    board.copy(type = LoanStageType.COMMITTEE, band = AmountBand(limit, null)),
                    board.copy(sequence = 2, flags = setOf(LoanFlag.INSIDER)),
                )
            val at =
                fixture.office(stages) {
                    route = arrayOf("EMPLOYER_CONFIRMATION", "APPRAISAL")
                }
            val small = submitted(at, "100000.00")
            val large = submitted(at, "100000.01")
            val declared = submitted(at, "5000.00", mapOf("insider_declared" to true))
            val registered = fixture.lending.member(at.tenant)
            register(at, registered)
            val found = submitted(at, "5000.00", member = registered)

            val own = listOf("EMPLOYER_CONFIRMATION OPEN", "APPRAISAL WAITING")
            assertEquals(own + "APPROVAL WAITING", small.stages())
            assertEquals(own + "COMMITTEE WAITING", large.stages())
            listOf(declared, found).forEach {
                assertEquals(own + listOf("APPROVAL WAITING", "BOARD WAITING"), it.stages())
                assertEquals(
                    listOf("INSIDER"),
                    it
                        .required("application")
                        .required("flags")
                        .values()
                        .map(JsonNode::asString),
                )
            }
        }

        @Test
        fun `what the law, the product and the member's standing ask is checked when handed in`() {
            val at = fixture.office()

            fun handIn(
                changes: Map<String, Any?>,
                member: UUID = fixture.lending.member(at.tenant),
            ): LendingApi.Answer {
                val id = start(at, member, ANSWERS + changes).expect(201).id()
                return submit(at, id, 0)
            }
            listOf(
                mapOf("purpose" to null) to "purpose",
                mapOf("insider_declared" to null) to "insider_declared",
                mapOf("credit_consent" to false) to "credit_consent",
                mapOf("finances" to mapOf("dependants" to 1)) to "finances.monthly_income",
            ).forEach { (changes, field) ->
                val refused = handIn(changes).expect(422)
                assertEquals("lending.application_incomplete", refused.text("code"))
                assertTrue(refused.toString().contains("\"$field\""), "$refused names $field")
            }
            handIn(mapOf("amount" to "500000.01")).refused(422, "lending.application_invalid")
            handIn(mapOf("instalments" to 13)).refused(422, "lending.application_invalid")

            val suspended = fixture.lending.member(at.tenant)
            val id = start(at, suspended).expect(201).id()
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUSPENDED")
                .where(MEMBER.ID.eq(suspended))
                .execute()
            submit(at, id, 0).refused(409, "lending.member_not_eligible")
        }

        @Test
        fun `what cannot be right is refused before anything is written`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val finances = ANSWERS.getValue("finances") as Map<*, *>
            listOf(
                mapOf("amount" to "0.00"),
                mapOf("amount" to "10.001"),
                mapOf("purpose" to " "),
                mapOf("economic_sector" to "farming"),
                mapOf("finances" to finances + ("monthly_income" to "1.234")),
            ).forEach {
                start(at, member, ANSWERS + it).refused(422, "lending.application_invalid")
            }
            start(at, member, ANSWERS + ("instalments" to 0)).expect(400)
            start(at, uuidV7()).expect(404)
            start(at, fixture.lending.member(at.tenant, number = null)).expect(404)
            val body = body(member, ANSWERS) + ("loan_product_id" to uuidV7())
            api
                .post(at.tenant.id, at.captor, PATH, body)
                .refused(422, "lending.product_not_found")
            val idle =
                fixture.office {
                    status = "PENDING"
                    decidedBy = null
                    decidedAt = null
                }
            start(idle, fixture.lending.member(idle.tenant))
                .refused(409, "lending.product_not_in_force")
            assertEquals(0, applications(at))
        }

        @Test
        fun `an application is taken back before it is decided, with a reason`() {
            val at = fixture.office()
            val draft = start(at, fixture.lending.member(at.tenant)).expect(201).id()
            withdraw(at, draft, 0, " ").refused(422, "lending.reason_required")
            assertEquals("WITHDRAWN", withdraw(at, draft, 0).expect(200).text("status"))
            withdraw(at, draft, 1).refused(409, "lending.application_wrong_state")

            val review = submitted(at, "5000.00").required("application")
            withdraw(at, review.id(), review.version()).expect(200)
            val read = get(at, "/${review.id()}").expect(200)
            assertEquals("No longer needed", read.required("application").text("status_reason"))
            assertEquals(listOf("APPRAISAL SKIPPED", "BOARD SKIPPED"), read.stages())
        }

        @Test
        fun `the finances are sealed and every reading of them is recorded`() {
            val at = fixture.office()
            val id = start(at, fixture.lending.member(at.tenant)).expect(201).id()
            val sealed =
                assertNotNull(
                    dsl
                        .select(LOAN_APPLICATION.FINANCES_ENC)
                        .from(LOAN_APPLICATION)
                        .where(LOAN_APPLICATION.ID.eq(id))
                        .fetchSingle()
                        .value1(),
                )
            assertFalse(sealed.contains("80000") || sealed.contains("Village"))

            val own = get(at, "/$id/finances").expect(200)
            assertEquals(
                listOf("MARRIED", "80000.00"),
                own.said("marital_status", "monthly_income"),
            )
            assertEquals(
                "Village bank",
                own
                    .required("other_loans")
                    .values()
                    .first()
                    .text("lender"),
            )
            val viewer = fixture.lending.officer(at.tenant.id, LendingPermissions.LOAN_VIEW)
            get(at, "/$id", viewer).expect(200)
            get(at, "/$id/finances", viewer).refused(403, "forbidden")
            val appraiser =
                fixture.lending.officer(
                    at.tenant.id,
                    LendingPermissions.LOAN_VIEW,
                    LendingPermissions.LOAN_FINANCES_VIEW,
                )
            get(at, "/$id/finances", appraiser).expect(200)
            assertEquals(2, audited(at, "loan_finances.view", "SUCCESS"))

            // Once handed in, its author reads them no more than anybody else.
            submit(at, id, 0).expect(200)
            get(at, "/$id/finances").refused(403, "forbidden")
        }

        @Test
        fun `the list is kept to its filters, and another tenant sees nothing`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val draft = start(at, member).expect(201).id()
            val review = submitted(at, "5000.00").required("application").id()

            assertEquals(listOf(review, draft), list(at, ""))
            assertEquals(listOf(draft), list(at, "?status=DRAFT"))
            assertEquals(listOf(draft), list(at, "?member_id=$member"))
            assertEquals(listOf(review, draft), list(at, "?branch_id=${at.tenant.branch}"))
            assertEquals(emptyList(), list(at, "?overdue=true"))
            dsl
                .update(LOAN_APPLICATION)
                .set(LOAN_APPLICATION.DECIDE_BY, at.tenant.today.minusDays(1))
                .where(LOAN_APPLICATION.ID.eq(review))
                .execute()
            assertEquals(listOf(review), list(at, "?overdue=true"))

            val elsewhere = fixture.office()
            get(elsewhere, "/$draft").expect(404)
            submit(elsewhere, draft, 0).expect(404)
            val nobody = fixture.lending.officer(at.tenant.id, LendingPermissions.POLICY_VIEW)
            get(at, "/$draft", nobody).refused(403, "forbidden")
            get(at, "", nobody).refused(403, "forbidden")
            start(at, member, captor = nobody).refused(403, "forbidden")
        }

        private fun submitted(
            at: Office,
            amount: String,
            changes: Map<String, Any?> = emptyMap(),
            member: UUID = fixture.lending.member(at.tenant),
        ): JsonNode {
            val id = start(at, member, ANSWERS + ("amount" to amount) + changes).expect(201).id()
            submit(at, id, 0).expect(200)
            return get(at, "/$id").expect(200)
        }

        private fun body(
            member: UUID,
            answers: Map<String, Any?>,
        ) = mapOf("member_id" to member, "answers" to answers)

        private fun start(
            at: Office,
            member: UUID,
            answers: Map<String, Any?> = ANSWERS,
            captor: UUID = at.captor,
        ) = api.post(
            at.tenant.id,
            captor,
            PATH,
            body(member, answers) + ("loan_product_id" to at.product),
        )

        private fun submit(
            at: Office,
            id: UUID,
            version: Long,
            person: UUID = at.captor,
        ) = api.post(at.tenant.id, person, "$PATH/$id/submit", mapOf("row_version" to version))

        private fun withdraw(
            at: Office,
            id: UUID,
            version: Long,
            reason: String = "No longer needed",
        ) = api.post(
            at.tenant.id,
            at.captor,
            "$PATH/$id/withdraw",
            mapOf("row_version" to version, "reason" to reason),
        )

        private fun get(
            at: Office,
            path: String,
            person: UUID = at.captor,
        ) = api.get(at.tenant.id, person, "$PATH$path")

        private fun list(
            at: Office,
            query: String,
        ): List<UUID> = get(at, query).expect(200).items().map { it.id() }

        /** Puts [member] on the insider register, as two people do. */
        private fun register(
            at: Office,
            member: UUID,
        ) {
            val entry =
                api
                    .post(
                        at.tenant.id,
                        at.tenant.maker,
                        ApiPaths.LOAN_INSIDERS,
                        mapOf(
                            "member_id" to member,
                            "capacity" to "BOARD",
                            "effective_from" to at.tenant.today.asApiDate(),
                        ),
                    ).expect(201)
                    .id()
            val path = "${ApiPaths.LOAN_INSIDERS}/$entry/approve"
            api.post(at.tenant.id, at.tenant.checker, path).expect(200)
        }

        private fun denied(
            at: Office,
            action: String,
        ) = audited(at, action, "DENIED")

        private fun audited(
            at: Office,
            action: String,
            outcome: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                AUDIT_EVENT.ACTION.eq(action),
                AUDIT_EVENT.OUTCOME.eq(outcome),
            )

        private fun applications(at: Office): Int =
            dsl.fetchCount(LOAN_APPLICATION, LOAN_APPLICATION.ORGANISATION_ID.eq(at.tenant.id))

        private fun JsonNode.said(vararg fields: String): List<String> = fields.map(::text)

        private fun JsonNode.version(): Long = required("row_version").asLong()

        private fun JsonNode.stages(): List<String> =
            required("stages").values().map { "${it.text("stage_type")} ${it.text("status")}" }

        private companion object {
            const val PATH = ApiPaths.LOAN_APPLICATIONS
            val AUTHORITIES =
                setOf(
                    LendingPermissions.APPLICATION_CAPTURE,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                )
        }
    }

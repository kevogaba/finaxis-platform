package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LendingFixture
import com.finaxis.platform.lending.LendingFixture.Tenant
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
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
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * Full-stack proof of the lending set-up routes (#606, ADR 0069 N2, N3, N5): approval policies and
 * core capital figures, each stated by one person and approved by another.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LendingSetUpApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = LendingFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)

        @Test
        fun `a second person approves a policy, and the next version supersedes it`() {
            val tenant = fixture.tenant()
            val first = propose(tenant, "name" to "Personal loans").expect(201)
            assertEquals("PENDING", first.text("status"))
            propose(tenant).refused(409, "lending.pending_exists")
            act(tenant, tenant.checker, first.id(), "approve").expect(200)
            act(tenant, tenant.checker, first.id(), "approve").refused(409, "lending.not_pending")

            propose(tenant, "effective_from" to tenant.today.asApiDate())
                .refused(422, "lending.starts_before_predecessor")
            val start = tenant.today.plusDays(10)
            val second = propose(tenant, "effective_from" to start.asApiDate()).expect(201)
            act(tenant, tenant.checker, second.id(), "approve").expect(200)

            val old = get(tenant, "$POLICIES/${first.id()}").expect(200)
            assertEquals("Personal loans", old.text("name"))
            assertEquals("SUPERSEDED", old.required("decision").text("status"))
            assertEquals(tenant.checker.toString(), old.required("decision").text("decided_by"))
            assertEquals(start.minusDays(1).asApiDate(), old.text("effective_to"))
            assertEquals(
                listOf("2", "1"),
                get(tenant, "$POLICIES?code=STANDARD").expect(200).items().map {
                    it.text("version_number")
                },
            )
            assertEquals(
                listOf(second.id()),
                get(tenant, "$POLICIES?status=APPROVED").expect(200).items().map { it.id() },
            )
            assertEquals(
                mapOf("loan_policy.propose" to 2, "loan_policy.approve" to 2),
                audited(tenant, "SUCCESS").groupingBy { it }.eachCount(),
            )
            assertEquals(true, changes(tenant, "approval_policy") > 0)
        }

        @Test
        fun `the route of an amount follows its bands and flags`() {
            val tenant = fixture.tenant()
            val policy = propose(tenant).expect(201).id()

            listOf(
                "amount=100000" to listOf("RECOMMENDATION", "APPROVAL"),
                "amount=100000.01" to listOf("RECOMMENDATION", "BOARD"),
                "amount=5&flags=INSIDER" to listOf("RECOMMENDATION", "APPROVAL", "BOARD"),
            ).forEach { (query, expected) ->
                val route = get(tenant, "$POLICIES/$policy/route?$query").expect(200)
                assertEquals(
                    expected,
                    route.required("stages").values().map { it.text("stage_type") },
                    query,
                )
                assertEquals("KES", route.text("currency_code"))
            }
            listOf("0", "0.001").forEach {
                get(tenant, "$POLICIES/$policy/route?amount=$it")
                    .refused(422, "lending.field_invalid")
            }
        }

        @Test
        fun `a policy says what the law asks, and only what it can mean`() {
            val tenant = fixture.tenant(committeeRequired = true)
            propose(tenant).refused(422, "lending.policy_stages_invalid")
            propose(tenant, "stages" to listOf(stage(1, "COMMITTEE"), stage(2, "BOARD")))
                .expect(201)

            propose(fixture.tenant(committeeRequired = null))
                .refused(409, "regulatory.parameter_missing")
            val free = fixture.tenant()
            listOf("standard", "1A", "A".repeat(21)).forEach {
                propose(free, "code" to it).refused(422, "lending.field_invalid")
            }
            propose(free, "name" to " ").refused(422, "lending.field_invalid")
            propose(free, "stages" to listOf(stage(1, "APPROVAL")))
                .refused(422, "lending.policy_stages_invalid")
            propose(free, "effective_from" to free.today.minusDays(1).asApiDate())
                .refused(422, "lending.effective_from_past")
            propose(free, "effective_from" to free.today.plusYears(2).asApiDate())
                .refused(422, "lending.effective_from_too_far")
            propose(free).expect(201)
        }

        @Test
        fun `nobody approves or rejects their own policy, unless the society switched that off`() {
            val tenant = fixture.tenant()
            val policy = propose(tenant).expect(201).id()
            act(tenant, tenant.maker, policy, "approve").refused(403, "lending.self_decision")
            act(tenant, tenant.maker, policy, "reject", "No").refused(403, "lending.self_decision")
            act(tenant, tenant.checker, policy, "withdraw").refused(403, "lending.not_proposer")
            assertEquals(
                listOf("loan_policy.approve", "loan_policy.reject", "loan_policy.withdraw"),
                audited(tenant, "DENIED").sorted(),
            )
            act(tenant, tenant.checker, policy, "reject", " ")
                .refused(422, "lending.reason_required")
            act(tenant, tenant.checker, policy, "reject", "x".repeat(501))
                .refused(422, "lending.reason_too_long")
            act(tenant, tenant.checker, policy, "reject", "Too few stages").expect(200)
            val rejected = get(tenant, "$POLICIES/$policy").expect(200).required("decision")
            assertEquals("Too few stages", rejected.text("decision_reason"))

            fixture.switchOff(tenant, "require_maker_checker_for_loan_policies")
            val own = propose(tenant).expect(201).id()
            act(tenant, tenant.maker, own, "reject", "No").refused(403, "lending.self_decision")
            act(tenant, tenant.maker, own, "approve").expect(200)
            assertEquals(
                "true",
                get(tenant, "$POLICIES/$own").expect(200).required("decision").text(
                    "self_approved",
                ),
            )
            assertEquals(
                "HIGH",
                dsl
                    .select(AUDIT_EVENT.SEVERITY)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("loan_policy.approve"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .fetchSingle()
                    .value1(),
            )
        }

        @Test
        fun `each act needs its own code, and another society's record is not found`() {
            val tenant = fixture.tenant()
            val other = fixture.tenant()
            val policy = propose(tenant).expect(201).id()
            val figure = state(tenant).expect(201).id()
            val viewer =
                fixture.officer(
                    tenant.id,
                    LendingPermissions.POLICY_VIEW,
                    LendingPermissions.CORE_CAPITAL_VIEW,
                )
            listOf(POLICIES to policy, FIGURES to figure).forEach { (path, id) ->
                api.get(tenant.id, viewer, path).expect(200)
                api.get(tenant.id, fixture.officer(tenant.id), path).refused(403, "forbidden")
                api.post(tenant.id, viewer, "$path/$id/approve").refused(403, "forbidden")
                api.post(tenant.id, viewer, "$path/$id/withdraw").refused(403, "forbidden")
                get(other, "$path/$id").expect(404)
                api.post(other.id, other.checker, "$path/$id/approve").expect(404)
            }
        }

        @Test
        fun `a figure is of a day that came, and the next of the same day supersedes it`() {
            val tenant = fixture.tenant()
            state(tenant, "as_of" to tenant.today.plusDays(1).asApiDate())
                .refused(422, "lending.as_of_in_future")
            listOf("0", "10.001").forEach {
                state(tenant, "amount" to it).refused(422, "lending.field_invalid")
            }
            state(tenant, "source_note" to " ").refused(422, "lending.field_invalid")

            val first = state(tenant).expect(201).id()
            state(tenant).refused(409, "lending.pending_exists")
            decide(tenant, tenant.maker, first, "approve").refused(403, "lending.self_decision")
            decide(tenant, tenant.checker, first, "approve").expect(200)
            val second = state(tenant, "amount" to "900").expect(201).id()
            decide(tenant, tenant.checker, second, "approve").expect(200)
            val withdrawn = state(tenant).expect(201).id()
            decide(tenant, tenant.maker, withdrawn, "withdraw").expect(200)

            val figures = get(tenant, FIGURES).expect(200).items().associateBy { it.id() }
            assertEquals(
                mapOf(first to "SUPERSEDED", second to "APPROVED", withdrawn to "WITHDRAWN"),
                figures.mapValues { it.value.required("decision").text("status") },
            )
            assertEquals("900.00", figures.getValue(second).text("amount"))
            assertEquals("KES", figures.getValue(second).text("currency_code"))
        }

        @Test
        fun `a repeated request answers the first, and only one of two approvals counts`() {
            val tenant = fixture.tenant()
            val key = uuidV7()
            val body = policy(tenant)
            val first = api.post(tenant.id, tenant.maker, POLICIES, body, key).expect(201)
            assertEquals(first, api.post(tenant.id, tenant.maker, POLICIES, body, key).expect(201))

            val statuses =
                (1..2)
                    .map {
                        CompletableFuture.supplyAsync {
                            act(tenant, tenant.checker, first.id(), "approve").status
                        }
                    }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            assertEquals(listOf(200, 409), statuses.sorted())
        }

        private fun propose(
            tenant: Tenant,
            vararg changes: Pair<String, Any?>,
        ) = api.post(tenant.id, tenant.maker, POLICIES, policy(tenant) + changes)

        private fun policy(tenant: Tenant): Map<String, Any?> =
            mapOf(
                "code" to "STANDARD",
                "name" to "Standard",
                "effective_from" to tenant.today.asApiDate(),
                "stages" to
                    listOf(
                        stage(1, "RECOMMENDATION"),
                        stage(2, "APPROVAL") + ("band_to" to "100000"),
                        stage(2, "BOARD") + ("band_from" to "100000"),
                        stage(3, "BOARD") + ("flags" to listOf("INSIDER")) +
                            ("band_to" to "100000"),
                    ),
            )

        private fun stage(
            sequence: Int,
            type: String,
        ): Map<String, Any?> =
            mapOf("sequence" to sequence, "stage_type" to type, "scope" to "TENANT", "quorum" to 1)

        private fun act(
            tenant: Tenant,
            person: UUID,
            policy: UUID,
            verb: String,
            reason: String? = null,
        ) = api.post(
            tenant.id,
            person,
            "$POLICIES/$policy/$verb",
            reason?.let { mapOf("reason" to it) },
        )

        private fun state(
            tenant: Tenant,
            vararg changes: Pair<String, Any?>,
        ) = api.post(
            tenant.id,
            tenant.maker,
            FIGURES,
            mapOf(
                "as_of" to AS_OF.asApiDate(),
                "amount" to "1000000",
                "source_note" to "Audited accounts",
            ) + changes,
        )

        private fun decide(
            tenant: Tenant,
            person: UUID,
            figure: UUID,
            verb: String,
        ) = api.post(tenant.id, person, "$FIGURES/$figure/$verb")

        private fun get(
            tenant: Tenant,
            path: String,
        ) = api.get(tenant.id, tenant.maker, path)

        private fun audited(
            tenant: Tenant,
            outcome: String,
        ): List<String> =
            dsl
                .select(AUDIT_EVENT.ACTION)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                .and(AUDIT_EVENT.ACTION.startsWith("loan_policy."))
                .fetch { it.value1()!! }

        private fun changes(
            tenant: Tenant,
            table: String,
        ): Int =
            dsl.fetchCount(
                CONFIGURATION_CHANGE,
                CONFIGURATION_CHANGE.ORGANISATION_ID
                    .eq(tenant.id)
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq(table)),
            )

        private companion object {
            const val POLICIES = ApiPaths.LOAN_APPROVAL_POLICIES
            const val FIGURES = ApiPaths.CORE_CAPITAL_FIGURES
            const val TIMEOUT_SECONDS = 30L
            val AS_OF: LocalDate = LocalDate.of(2093, 5, 31)
            val AUTHORITIES =
                setOf(
                    LendingPermissions.POLICY_VIEW,
                    LendingPermissions.POLICY_PROPOSE,
                    LendingPermissions.POLICY_APPROVE,
                    LendingPermissions.CORE_CAPITAL_VIEW,
                    LendingPermissions.CORE_CAPITAL_PROPOSE,
                    LendingPermissions.CORE_CAPITAL_APPROVE,
                )
        }
    }

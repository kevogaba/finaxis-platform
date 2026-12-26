package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/tenant/bylaws` and of `SocietyPolicy` (#534, ADR 0062): a version
 * is proposed by one person and decided by another, supersedes its predecessor, and is read by
 * date without crossing tenants.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class BylawApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val policy: SocietyPolicy,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Test
        fun `a second person approves, the successor supersedes and each date reads its own`() {
            val tenant = tenant()
            val first = propose(tenant, tenant.today, notice = 30).expect(201)
            assertEquals("PENDING", first.text("status"))
            assertEquals("1", first.text("version_number"))
            val firstId = first.id()

            val approved = act(tenant.checker, firstId, "approve").expect(200)
            assertEquals("APPROVED", approved.text("status"))
            assertEquals("KES", approved.value("entrance_fee").required("currency").asString())
            assertEquals("500", approved.value("entrance_fee").required("amount").asString())

            val start = tenant.today.plusDays(10)
            val secondId = propose(tenant, start, notice = 45).expect(201).id()
            act(tenant.checker, secondId, "approve").expect(200)

            val predecessor = read(tenant.maker, firstId).expect(200)
            assertEquals("SUPERSEDED", predecessor.text("status"))
            assertEquals(
                listOf(tenant.maker.principal.userId, tenant.checker.principal.userId),
                predecessor.required("people").toList().map { it.id() },
            )
            assertEquals(format(start.minusDays(1)), predecessor.text("effective_to"))

            val before = policy.forTenant(tenant.id, start.minusDays(1))
            assertEquals(firstId, before.policyVersionId)
            assertEquals(30, before.exitNoticeDays)
            val after = policy.forTenant(tenant.id, start)
            assertEquals(secondId, after.policyVersionId)
            assertEquals(45, after.exitNoticeDays)
            assertEquals(12, after.dormancyMonths)
            assertEquals(setOf(MemberType.INDIVIDUAL), after.allowedMemberTypes)
            assertEquals(0, BigDecimal(500).compareTo(after.entranceFee.amount))
            assertEquals("KES", after.entranceFee.currencyCode)
            assertEquals(0, BigDecimal(1000).compareTo(after.minimumShareCapital.amount))

            assertMissing { policy.forTenant(tenant.id, tenant.today.minusDays(1)) }
            assertMissing { policy.forTenant(tenant().id, start) }

            val page = list(tenant.maker).expect(200)
            assertEquals(2, page.required("items").size())
            assertEquals("2", page.required("items").get(0).text("version_number"))
        }

        @Test
        fun `the proposer decides nothing, only they withdraw, and each refusal has one row`() {
            val tenant = tenant()
            val id = propose(tenant, tenant.today).expect(201).id()

            listOf("approve", "reject").forEach { verb ->
                assertEquals(
                    "member.bylaw_self_decision",
                    act(tenant.maker, id, verb, reason = "No").expect(403).text("code"),
                )
            }
            assertEquals(
                "member.bylaw_not_proposer",
                act(tenant.checker, id, "withdraw").expect(403).text("code"),
            )
            assertEquals(
                listOf("bylaw.approve", "bylaw.reject", "bylaw.withdraw"),
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .orderBy(AUDIT_EVENT.ACTION)
                    .fetch(AUDIT_EVENT.ACTION),
            )

            assertEquals(
                "WITHDRAWN",
                act(tenant.maker, id, "withdraw").expect(200).text("status"),
            )
            assertEquals(
                "member.bylaw_not_pending",
                act(tenant.checker, id, "approve").expect(409).text("code"),
            )
        }

        @Test
        fun `with the switch off the proposer approves and rejects, audited as their own`() {
            val tenant = tenant()
            dsl.switchSecondPersonOff(tenant.id, SWITCH)
            val first = propose(tenant, tenant.today).expect(201).id()
            assertEquals(
                "APPROVED",
                act(tenant.maker, first, "approve").expect(200).text("status"),
            )
            val second = propose(tenant, tenant.today.plusDays(10)).expect(201).id()
            assertEquals(
                "REJECTED",
                act(tenant.maker, second, "reject", reason = "No").expect(200).text("status"),
            )
            listOf("bylaw.approve", "bylaw.reject").forEach { action ->
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(tenant.id, action))
            }
        }

        @Test
        fun `with the switch off a second person's decision is not a self-approval`() {
            val tenant = tenant()
            dsl.switchSecondPersonOff(tenant.id, SWITCH)
            val id = propose(tenant, tenant.today).expect(201).id()
            act(tenant.checker, id, "approve").expect(200)
            assertEquals(listOf("HIGH" to false), dsl.selfApprovals(tenant.id, "bylaw.approve"))
        }

        @Test
        fun `with the switch off a proposer without the approve permission is still refused`() {
            val tenant = tenant()
            dsl.switchSecondPersonOff(tenant.id, SWITCH)
            val user = seedUser("bylaw-proposer-only")
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                user,
                MemberPermissions.BYLAW_PROPOSE,
            )
            // The token passes the route gate; the service reads the grants.
            val proposer = tenant.copy(maker = token(tenant.id, user))
            val id = propose(proposer, tenant.today).expect(201).id()

            act(proposer.maker, id, "approve").expect(403)
            act(proposer.maker, id, "reject", reason = "No").expect(403)
            assertEquals("PENDING", read(tenant.maker, id).expect(200).text("status"))
        }

        @Test
        fun `a rejection needs a reason and no audit row or change row holds it`() {
            val tenant = tenant()
            val id = propose(tenant, tenant.today).expect(201).id()

            assertEquals(
                "member.bylaw_reason_required",
                act(tenant.checker, id, "reject", reason = " ").expect(422).text("code"),
            )
            assertEquals(
                "member.bylaw_reason_too_long",
                act(tenant.checker, id, "reject", reason = "x".repeat(501))
                    .expect(422)
                    .text("code"),
            )
            val rejected =
                act(tenant.checker, id, "reject", reason = "Secret grounds").expect(200)
            assertEquals("Secret grounds", rejected.text("decision_reason"))

            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.like("bylaw.%"))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.ENTITY_ID.eq(id))
                    .fetch()
            assertTrue("bylaw.propose" in audit && "bylaw.reject" in audit)
            assertTrue("Secret grounds" !in audit)
            assertTrue("Secret grounds" !in changes.formatJSON())
            assertEquals(
                setOf(
                    "effective_from",
                    "status",
                    "entrance_fee",
                    "exit_notice_days",
                    "dormancy_months",
                    "allowed_member_types",
                    "minimum_share_capital",
                ),
                changes.map { it.columnAffected }.toSet(),
            )
        }

        @Test
        fun `a start that is past, or not after the approved one, is refused`() {
            val tenant = tenant()
            assertEquals(
                "member.bylaw_effective_from_past",
                propose(tenant, tenant.today.minusDays(1)).expect(422).text("code"),
            )
            val later = tenant.today.plusDays(5)
            act(tenant.checker, propose(tenant, later).expect(201).id(), "approve").expect(200)
            listOf(later, later.minusDays(1)).forEach {
                assertEquals(
                    "member.bylaw_starts_before_predecessor",
                    propose(tenant, it).expect(422).text("code"),
                )
            }
        }

        @Test
        fun `a start more than one year ahead is refused`() {
            val tenant = tenant()
            val limit = tenant.today.plusYears(1)
            assertEquals(
                "member.bylaw_effective_from_too_far",
                propose(tenant, limit.plusDays(1)).expect(422).text("code"),
            )
            propose(tenant, limit).expect(201)
        }

        @Test
        fun `a proposal that went stale is refused at approval and can be withdrawn`() {
            val tenant = tenant()
            val id = propose(tenant, tenant.today).expect(201).id()
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, tenant.today.plusDays(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.id))
                .execute()

            assertEquals(
                "member.bylaw_effective_from_past",
                act(tenant.checker, id, "approve").expect(422).text("code"),
            )
            act(tenant.maker, id, "withdraw").expect(200)
            assertEquals(1, dsl.fetchCount(BYLAW_POLICY_VERSION.where(versionsOf(tenant.id))))
        }

        @Test
        fun `invalid values and a foreign currency are refused`() {
            val tenant = tenant()
            assertEquals(
                "member.bylaw_currency_not_functional",
                propose(tenant, tenant.today, currency = "USD").expect(422).text("code"),
            )
            assertEquals(
                "member.bylaw_value_invalid",
                propose(tenant, tenant.today, notice = 400).expect(422).text("code"),
            )
        }

        @Test
        fun `a proposal replays by key and the permissions gate every route`() {
            val tenant = tenant()
            val key = uuidV7()
            val first = propose(tenant, tenant.today, key = key).expect(201)
            val replay = propose(tenant, tenant.today, key = key).expect(201)
            assertEquals(first.id(), replay.id())
            assertEquals(1, dsl.fetchCount(BYLAW_POLICY_VERSION.where(versionsOf(tenant.id))))

            val outsider = token(tenant.id, seedUser("bylaw-outsider"))
            list(outsider).expect(403)
            read(outsider, first.id()).expect(403)
            propose(tenant.copy(maker = outsider), tenant.today).expect(403)
            listOf("approve", "reject", "withdraw").forEach {
                act(outsider, first.id(), it, reason = "No").expect(403)
            }

            val other = tenant()
            read(other.maker, first.id()).expect(404)
            act(other.checker, first.id(), "approve").expect(404)
        }

        @Test
        fun `two simultaneous proposals make one pending version`() {
            val tenant = tenant()
            val responses =
                simultaneously { propose(tenant, tenant.today).andReturn().response.status }

            assertEquals(listOf(201, 409), responses.sorted())
        }

        @Test
        fun `two simultaneous approvals decide the version once`() {
            val tenant = tenant()
            val id = propose(tenant, tenant.today).expect(201).id()
            val responses =
                simultaneously {
                    act(tenant.checker, id, "approve").andReturn().response.status
                }

            assertEquals(listOf(200, 409), responses.sorted())
        }

        private fun simultaneously(request: () -> Int): List<Int> =
            (1..2)
                .map { CompletableFuture.supplyAsync(request) }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

        private fun assertMissing(block: () -> Unit) {
            val error =
                assertFailsWith<com.finaxis.platform.common.application.ConflictException> {
                    block()
                }
            assertEquals(SocietyPolicyErrors.VERSION_MISSING, error.code)
        }

        private fun versionsOf(organisation: UUID) =
            BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisation)

        private data class Tenant(
            val id: UUID,
            val today: LocalDate,
            val maker: AppPrincipalAuthenticationToken,
            val checker: AppPrincipalAuthenticationToken,
        )

        /** A Kenyan tenant with a proposer and a separate approver. */
        private fun tenant(): Tenant {
            val admin = fixture.createPlatformOperator("bylaw-admin")
            val organisation =
                withRequestContext { fixture.createActiveOrganisation("bylaw", admin) }
            val maker = seedUser("bylaw-maker")
            val checker = seedUser("bylaw-checker")
            fixture.grantTenantPermissionsWithViews(
                organisation,
                maker,
                MemberPermissions.BYLAW_PROPOSE,
                MemberPermissions.BYLAW_APPROVE,
            )
            fixture.grantTenantPermissionsWithViews(
                organisation,
                checker,
                MemberPermissions.BYLAW_APPROVE,
                MemberPermissions.BYLAW_PROPOSE,
            )
            val today =
                dsl
                    .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                    .from(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
                    .fetchSingle()
                    .value1()!!
            return Tenant(
                organisation,
                today,
                token(organisation, maker),
                token(organisation, checker),
            )
        }

        private fun propose(
            tenant: Tenant,
            from: LocalDate,
            notice: Int = 60,
            currency: String = "KES",
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            post(tenant.maker, ApiPaths.BYLAWS, key) {
                """
                {"effective_from": "${format(from)}", "parameters": [
                  {"parameter_key": "entrance_fee",
                   "value": {"amount": "500.00", "currency": "$currency"}},
                  {"parameter_key": "exit_notice_days", "value": $notice},
                  {"parameter_key": "dormancy_months", "value": 12},
                  {"parameter_key": "allowed_member_types", "value": ["INDIVIDUAL"]},
                  {"parameter_key": "minimum_share_capital",
                   "value": {"amount": "1000.00", "currency": "KES"}}]}
                """.trimIndent()
            }

        private fun act(
            principal: AppPrincipalAuthenticationToken,
            id: UUID,
            verb: String,
            reason: String? = null,
        ): ResultActionsDsl =
            post(principal, "${ApiPaths.BYLAWS}/$id/$verb", uuidV7()) {
                if (verb ==
                    "reject"
                ) {
                    apiJsonCodec.mapper.writeValueAsString(mapOf("reason" to reason))
                } else {
                    ""
                }
            }

        private fun post(
            principal: AppPrincipalAuthenticationToken,
            path: String,
            key: UUID,
            body: () -> String,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(principal))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body()
            }

        private fun read(
            principal: AppPrincipalAuthenticationToken,
            id: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.BYLAWS}/$id") { with(authentication(principal)) }

        private fun list(principal: AppPrincipalAuthenticationToken): ResultActionsDsl =
            mockMvc.get(ApiPaths.BYLAWS) { with(authentication(principal)) }

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        private fun JsonNode.value(key: String): JsonNode = required("parameters").required(key)

        private fun format(date: LocalDate): String =
            date.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))

        private fun token(
            organisation: UUID,
            user: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = organisation,
                membershipId = uuidV7(),
                email = "$user@bylaws.test",
                fullName = "By-law test",
                permissions =
                    setOf(
                        MemberPermissions.BYLAW_VIEW,
                        MemberPermissions.BYLAW_PROPOSE,
                        MemberPermissions.BYLAW_APPROVE,
                    ),
            ),
        )

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@bylaws.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private companion object {
            const val TIMEOUT_SECONDS = 30L
            const val SWITCH = "require_maker_checker_for_bylaws"
        }
    }

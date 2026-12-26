package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.application.MakerCheckerPolicy
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.StoredSetting
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequestStore
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchAuditActions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchPermissions
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Turning a maker-checker switch off over HTTP (ADR 0066), with a switch declared as a flow would
 * declare one: a second holder approves, ordinary writes cannot store `false`, and a reader of the
 * switch is serialised with a change of it.
 */
@Import(PostgresTestConfiguration::class, MakerCheckerSwitchIntegrationTests.Probe::class)
@SpringBootTest
@AutoConfigureMockMvc
class MakerCheckerSwitchIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Autowired private lateinit var switches: MakerCheckerSwitches

        @Autowired private lateinit var policy: MakerCheckerPolicy

        @Autowired private lateinit var switch: ProbeSwitch

        @Autowired private lateinit var requests: MakerCheckerSwitchRequestStore

        @Autowired private lateinit var transactions: PlatformTransactionManager

        @TestConfiguration(proxyBeanMethods = false)
        class Probe {
            @Bean
            fun probeSwitch() = ProbeSwitch()
        }

        class ProbeSwitch :
            MakerCheckerSwitch("require_maker_checker_for_probe", "Probe", "A test decision.")

        @Test
        fun `a second holder turns the switch off and turning it on is immediate`() {
            val scene = scene("flow")
            assertTrue(required(scene.tenant))

            val direct = putSetting(scene.maker, "false").expect(409)
            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL,
                direct.text("code"),
            )

            val id = propose(scene.maker).expect(201).text("id")
            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_PENDING,
                propose(scene.checker).expect(409).text("code"),
            )
            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_SELF_DECISION,
                act(scene.maker, id, "approve").expect(403).text("code"),
            )
            assertEquals(1, auditCount(id, MakerCheckerSwitchAuditActions.APPROVE, "DENIED"))
            assertTrue(required(scene.tenant))

            assertEquals("APPROVED", act(scene.checker, id, "approve").expect(200).text("status"))

            assertFalse(required(scene.tenant))
            val read =
                mockMvc.get("$ROUTE/$id") { with(authentication(scene.maker.token)) }.expect(200)
            assertEquals(
                listOf("${scene.maker.userId}", "${scene.checker.userId}"),
                read.required("people").toList().map { it.text("id") },
            )
            assertEquals(1, auditCount(id, MakerCheckerSwitchAuditActions.APPROVE, "SUCCESS"))
            assertEquals(
                scene.checker.userId,
                dsl
                    .select(CONFIGURATION_CHANGE.APPROVED_BY)
                    .from(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(scene.tenant))
                    .and(CONFIGURATION_CHANGE.COLUMN_AFFECTED.eq(switch.key))
                    .fetchOne(CONFIGURATION_CHANGE.APPROVED_BY),
            )
            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_ALREADY_OFF,
                propose(scene.maker).expect(409).text("code"),
            )
            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_NOT_PENDING,
                act(scene.checker, id, "approve").expect(409).text("code"),
            )

            putSetting(scene.maker, "true").expect(200)
            assertTrue(required(scene.tenant))
        }

        @Test
        fun `any member reads which decisions need a second person`() {
            val scene = scene("states")
            switchOff(scene)

            fun states(tenant: UUID) =
                mockMvc
                    .get(ApiPaths.MAKER_CHECKER_SWITCHES) {
                        val member = person(tenant, "states-member", "iam.profile.read")
                        with(authentication(member.token))
                    }.expect(200)
                    .required("switches")
                    .associate {
                        it.text("setting") to it.required("second_person_required").asBoolean()
                    }
            val own = states(scene.tenant)
            assertEquals(false, own[switch.key])
            // Never stored: on, except period close, which a tenant turns on.
            assertEquals(true, own["require_maker_checker_for_user_invites"])
            assertEquals(false, own["require_maker_checker_for_period_close"])
            assertEquals(true, states(scene("states-other").tenant)[switch.key])
        }

        @Test
        fun `deleting the setting turns the switch on again`() {
            val scene = scene("delete")
            switchOff(scene)

            mockMvc
                .delete("${ApiPaths.TENANT_SETTINGS}/${switch.key}") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    with(authentication(scene.maker.token))
                }.andExpect { status { is2xxSuccessful() } }

            assertTrue(required(scene.tenant))
        }

        @Test
        fun `only the requester withdraws and only another holder rejects`() {
            val scene = scene("decide")
            val id = propose(scene.maker).expect(201).text("id")

            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NOT_REQUESTER,
                act(scene.checker, id, "withdraw").expect(403).text("code"),
            )
            act(scene.maker, id, "reject", REASON_BODY).expect(403)
            assertEquals(
                "REJECTED",
                act(scene.checker, id, "reject", REASON_BODY).expect(200).text("status"),
            )
            val second = propose(scene.maker).expect(201).text("id")
            assertEquals(
                "WITHDRAWN",
                act(scene.maker, second, "withdraw").expect(200).text("status"),
            )
            assertTrue(required(scene.tenant))
            val listed =
                mockMvc
                    .get("$ROUTE?status=REJECTED") { with(authentication(scene.maker.token)) }
                    .expect(200)
            assertEquals(1, listed.path("items").size())
        }

        @Test
        fun `settings update alone neither asks nor approves, and only a switch can be asked`() {
            val scene = scene("perm")
            val editor = person(scene.tenant, "editor", "settings.update")
            propose(editor).expect(403)
            val id = propose(scene.maker).expect(201).text("id")
            act(editor, id, "approve").expect(403)

            listOf("business_date_auto_advance_enabled", "default_timezone", "nothing")
                .forEach { key ->
                    assertEquals(
                        LifecycleErrorCodes.MAKER_CHECKER_SWITCH_UNKNOWN,
                        propose(scene.checker, key).expect(422).text("code"),
                        key,
                    )
                }
        }

        @Test
        fun `another tenant's request is unknown`() {
            val scene = scene("own")
            val other = scene("other")
            val id = propose(scene.maker).expect(201).text("id")

            act(other.checker, id, "approve").expect(404)
            assertTrue(required(scene.tenant))
        }

        @Test
        fun `a request whose requester no longer holds the permission cannot be approved`() {
            val scene = scene("stale")
            val gone = seedUser("stale-gone")
            val id = requests.insert(scene.tenant, switch.key, "Left the team", gone).id

            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_REQUEST_STALE,
                act(scene.checker, id.toString(), "approve").expect(409).text("code"),
            )
            assertTrue(required(scene.tenant))
        }

        @Test
        fun `a tenant draft cannot carry a switch`() {
            assertFailsWith<RuntimeException> { StoredSetting.fromCatalog(switch.key, "false") }
        }

        @Test
        fun `each older switch is turned off by two people and on by one`() {
            val scene = scene("older")
            val older =
                mapOf<String, (UUID) -> Boolean>(
                    TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY to
                        policy::requiredForUserInvites,
                    TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY to
                        policy::requiredForBranchCreation,
                    TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY to
                        policy::requiredForPeriodClose,
                )

            older.forEach { (key, isRequired) ->
                putSetting(scene.maker, "true", key).expect(200)
                assertTrue(isRequired(scene.tenant), key)
                assertEquals(
                    LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL,
                    putSetting(scene.maker, "false", key).expect(409).text("code"),
                    key,
                )

                val id = propose(scene.maker, key).expect(201).text("id")
                act(scene.maker, id, "approve").expect(403)
                act(scene.checker, id, "approve").expect(200)
                assertFalse(isRequired(scene.tenant), key)

                putSetting(scene.maker, "true", key).expect(200)
                assertTrue(isRequired(scene.tenant), key)
            }
        }

        @Test
        fun `period close cannot be deleted off, and cannot be asked off while off`() {
            val scene = scene("period")
            val key = TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY

            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_ALREADY_OFF,
                propose(scene.maker, key).expect(409).text("code"),
            )
            putSetting(scene.maker, "false", key).expect(200)
            putSetting(scene.maker, "true", key).expect(200)
            val refused =
                mockMvc
                    .delete("${ApiPaths.TENANT_SETTINGS}/$key") {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        with(authentication(scene.maker.token))
                    }.expect(409)

            assertEquals(
                LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL,
                refused.text("code"),
            )
            assertTrue(policy.requiredForPeriodClose(scene.tenant))
        }

        @Test
        fun `a draft cannot turn an older switch off`() {
            val refusal =
                assertFailsWith<ConflictException> {
                    StoredSetting.fromCatalog(
                        TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY,
                        "false",
                    )
                }

            assertEquals(LifecycleErrorCodes.MAKER_CHECKER_SWITCH_NEEDS_APPROVAL, refusal.code)
        }

        @Test
        fun `a change of the switch waits for an act that has read it`() {
            val scene = scene("race")
            val id = propose(scene.maker).expect(201).text("id")
            val approval =
                TransactionTemplate(transactions).execute {
                    assertTrue(switches.requiresSecondPerson(scene.tenant, switch))
                    val pending =
                        CompletableFuture.supplyAsync {
                            act(scene.checker, id, "approve").expect(200)
                        }
                    assertFailsWith<java.util.concurrent.TimeoutException> {
                        pending.get(1, TimeUnit.SECONDS)
                    }
                    pending
                }

            checkNotNull(approval).get(30, TimeUnit.SECONDS)
            assertFalse(required(scene.tenant))
        }

        @Test
        fun `an older serializable snapshot cannot act on a switch turned on since`() {
            val scene = scene("snapshot")
            switchOff(scene)
            val serializable = TransactionTemplate(transactions)
            serializable.isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE

            assertFailsWith<ConcurrencyFailureException> {
                serializable.execute {
                    dsl.fetchCount(USER_ACCOUNT, USER_ACCOUNT.ID.eq(scene.maker.userId))
                    CompletableFuture
                        .runAsync { putSetting(scene.maker, "true").expect(200) }
                        .get(30, TimeUnit.SECONDS)
                    switches.requiresSecondPerson(scene.tenant, switch)
                }
            }
        }

        private fun switchOff(scene: Scene) {
            val id = propose(scene.maker).expect(201).text("id")
            act(scene.checker, id, "approve").expect(200)
        }

        private fun required(tenant: UUID): Boolean =
            checkNotNull(
                TransactionTemplate(transactions).execute {
                    switches.requiresSecondPerson(tenant, switch)
                },
            )

        private fun scene(label: String): Scene {
            val admin = fixture.createPlatformOperator("$label-admin")
            val tenant = withRequestContext { fixture.createActiveOrganisation(label, admin) }
            val codes = arrayOf(MakerCheckerSwitchPermissions.DISABLE, "settings.update")
            return Scene(
                tenant,
                person(tenant, "$label-maker", *codes),
                person(tenant, "$label-checker", *codes),
            )
        }

        private fun person(
            tenant: UUID,
            label: String,
            vararg codes: String,
        ): Person {
            val id = seedUser(label)
            fixture.grantTenantPermissionsWithViews(tenant, id, *codes)
            val principal =
                AppPrincipal(
                    userId = id,
                    keycloakSubject = "user-$id",
                    organisationId = tenant,
                    membershipId = uuidV7(),
                    email = "user@switch.test",
                    fullName = "Switch User",
                    permissions = codes.toSet() + "settings.view",
                )
            return Person(id, AppPrincipalAuthenticationToken(principal))
        }

        private fun propose(
            person: Person,
            key: String = switch.key,
        ): ResultActionsDsl =
            mockMvc.post(ROUTE) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"setting":"$key","reason":"One officer only"}"""
                with(authentication(person.token))
            }

        private fun act(
            person: Person,
            id: String,
            action: String,
            body: String? = null,
        ): ResultActionsDsl =
            mockMvc.post("$ROUTE/$id/$action") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                if (body != null) {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }
                with(authentication(person.token))
            }

        private fun putSetting(
            person: Person,
            value: String,
            key: String = switch.key,
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.TENANT_SETTINGS}/$key") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"value":"$value"}"""
                with(authentication(person.token))
            }

        private fun auditCount(
            requestId: String,
            action: String,
            outcome: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ENTITY_ID
                    .eq(UUID.fromString(requestId))
                    .and(AUDIT_EVENT.ACTION.eq(action))
                    .and(AUDIT_EVENT.OUTCOME.eq(outcome)),
            )

        private fun ResultActionsDsl.expect(code: Int): JsonNode {
            val result = andReturn()
            val body = result.response.contentAsString
            assertEquals(code, result.response.status, body)
            return apiJsonCodec.mapper.readTree(body.ifEmpty { "{}" })
        }

        private fun JsonNode.text(field: String): String = path(field).asString()

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@switch.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private data class Person(
            val userId: UUID,
            val token: AppPrincipalAuthenticationToken,
        )

        private data class Scene(
            val tenant: UUID,
            val maker: Person,
            val checker: Person,
        )

        private companion object {
            const val ROUTE = ApiPaths.MAKER_CHECKER_SWITCH_REQUESTS
            const val REASON_BODY = """{"reason":"Keep two officers"}"""
        }
    }

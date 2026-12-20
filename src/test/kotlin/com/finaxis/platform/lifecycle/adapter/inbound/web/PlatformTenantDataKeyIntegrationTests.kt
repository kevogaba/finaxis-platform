package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.datakeys.TenantDataRekeyService
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.authorization.EffectivePermissionResolver
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.cache.CacheManager
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `/platform/tenants/{id}/data-keys` and `/platform/data-keys/kek-rewrap` (#505): a platform
 * administrator lists, rotates, destroys and re-wraps tenant data keys, under the platform
 * permissions, and no route returns key material.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PlatformTenantDataKeyIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        organisationProvisioningService: OrganisationProvisioningService,
        private val settings: OrganisationSettingsStore,
        private val rekeys: TenantDataRekeyService,
        transactionManager: PlatformTransactionManager,
    ) {
        @Autowired
        private lateinit var cacheManager: CacheManager

        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
        private val transaction = TransactionTemplate(transactionManager)

        @Test
        fun `the list never carries key material`() {
            val tenant = fixture.createActiveOrganisation("data-keys-list", seedUser("maker"))
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW)
            val wrapped = wrappedKey(tenant, 1)

            val body =
                mockMvc
                    .get("$base/$tenant/data-keys") { with(authentication(token)) }
                    .andExpect {
                        status { isOk() }
                        jsonPath("$.items[0].version") { value(1) }
                        jsonPath("$.items[0].status") { value("ACTIVE") }
                        jsonPath("$.items[0].kek_reference") { value("config:local1") }
                        jsonPath("$.items[0].ciphertext_count") { value(0) }
                        jsonPath("$.page.total_items") { value(1) }
                    }.andReturn()
                    .response
                    .contentAsString

            assertFalse("wrapped" in body, "the list names no wrapped field")
            assertFalse(Base64.getEncoder().encodeToString(wrapped) in body)
            assertFalse(Base64.getUrlEncoder().withoutPadding().encodeToString(wrapped) in body)
        }

        @Test
        fun `rotation answers the new version and destroy waits for the re-key`() {
            val tenant = fixture.createActiveOrganisation("data-keys-rotate", seedUser("maker"))
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW, ROTATE)
            transaction.execute {
                TenantDataScope.within(tenant) {
                    settings.upsertSetting(
                        tenant,
                        SECRET_KEY,
                        "value",
                        "STRING",
                        true,
                        SystemActor.ID,
                    )
                }
            }

            post("$base/$tenant/data-keys/rotate", REASON, token)
                .andExpect {
                    status { isOk() }
                    jsonPath("$.version") { value(2) }
                    jsonPath("$.previous_version") { value(1) }
                }
            post("$base/$tenant/data-keys/2/destroy", REASON, token).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("data_keys.version_not_retired") }
            }
            post("$base/$tenant/data-keys/1/destroy", REASON, token).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("data_keys.ciphertext_remains") }
            }
            post("$base/$tenant/data-keys/99/destroy", REASON, token).andExpect {
                status { isNotFound() }
                jsonPath("$.code") { value("data_keys.version_not_found") }
            }

            rekeys.rekey(tenant)

            post("$base/$tenant/data-keys/1/destroy", REASON, token).andExpect {
                status { isNoContent() }
            }
            mockMvc
                .get("$base/$tenant/data-keys") { with(authentication(token)) }
                .andExpect {
                    jsonPath("$.items[1].version") { value(1) }
                    jsonPath("$.items[1].status") { value("DESTROYED") }
                    jsonPath("$.items[1].destroyed_at") { exists() }
                }
        }

        @Test
        fun `a repeated rotate with the same idempotency key replays and rotates once`() {
            val tenant = fixture.createActiveOrganisation("data-keys-replay", seedUser("maker"))
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW, ROTATE)
            val idempotencyKey = uuidV7().toString()

            val first = rotate(tenant, token, idempotencyKey)
            val second = rotate(tenant, token, idempotencyKey)

            assertEquals(first, second)
            assertEquals(2, versionCount(tenant))
        }

        @Test
        fun `the key routes refuse a caller without the permission and name it`() {
            val tenant = fixture.createActiveOrganisation("data-keys-denied", seedUser("maker"))
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val holder = seedUser("no-grant")

            // The route's own authority is missing: refused before the service runs.
            post("$base/$tenant/data-keys/rotate", REASON, platformToken(admin, VIEW))
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("forbidden") }
                }
            mockMvc
                .get("$base/$tenant/data-keys") { with(authentication(platformToken(admin, null))) }
                .andExpect { status { isForbidden() } }
            // The authority is claimed but the user holds no grant: the service names the code.
            post("$base/$tenant/data-keys/rotate", REASON, platformToken(holder, VIEW, ROTATE))
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.detail") { value("Missing permission: tenant_data_key.rotate.") }
                }
            // A tenant-context caller never reaches the service.
            post("$base/$tenant/data-keys/rotate", REASON, tenantToken(admin, tenant))
                .andExpect {
                    status { isForbidden() }
                    jsonPath("$.code") { value("platform_context_required") }
                }
        }

        @Test
        fun `the reserved platform organisation and an unknown tenant are refused`() {
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW, ROTATE)
            val platform = PlatformOrganisation.ID

            post("$base/$platform/data-keys/rotate", REASON, token).andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("lifecycle.platform_organisation_protected") }
            }
            assertEquals(
                1,
                dsl
                    .selectCount()
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(platform))
                    .and(AUDIT_EVENT.ACTOR_USER_ID.eq(admin))
                    .and(AUDIT_EVENT.ACTION.eq("tenant_data_key.rotate"))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .and(AUDIT_EVENT.REASON.eq("lifecycle.platform_organisation_protected"))
                    .fetchOne(0, Int::class.java),
                "the refused rotation is recorded DENIED in the platform organisation",
            )
            mockMvc
                .get("$base/$platform/data-keys") { with(authentication(token)) }
                .andExpect {
                    status { isConflict() }
                    jsonPath("$.code") { value("lifecycle.platform_organisation_protected") }
                }
            mockMvc
                .get("$base/${uuidV7()}/data-keys") { with(authentication(token)) }
                .andExpect { status { isNotFound() } }
            post("$base/${uuidV7()}/data-keys/rotate", REASON, token).andExpect {
                status { isNotFound() }
            }
        }

        @Test
        fun `kek rewrap answers counts under a single kek`() {
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW, ROTATE)

            post("${ApiPaths.PLATFORM_DATA_KEYS}/kek-rewrap", REASON, token).andExpect {
                status { isOk() }
                jsonPath("$.rewrapped") { value(0) }
                jsonPath("$.remaining") { value(0) }
            }
        }

        @Test
        fun `a reason is required and bounded, and a page outside its bounds is refused`() {
            val tenant = fixture.createActiveOrganisation("data-keys-reason", seedUser("maker"))
            val admin = seedUser("platform")
            fixture.grantPlatformSuperAdmin(admin)
            val token = platformToken(admin, VIEW, ROTATE)

            post("$base/$tenant/data-keys/rotate", "{}", token).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
            post("$base/$tenant/data-keys/rotate", """{"reason":"   "}""", token).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
            post("$base/$tenant/data-keys/rotate", reasonOf("x".repeat(501)), token).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("validation_failed") }
            }
            mockMvc
                .get("$base/$tenant/data-keys?size=0") { with(authentication(token)) }
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("invalid_parameter") }
                }
            assertEquals(1, versionCount(tenant), "no refused rotation changed the key")
        }

        @Test
        fun `each key mutation also needs the view, and a refusal changes nothing`() {
            val tenant = fixture.createActiveOrganisation("data-keys-no-view", seedUser("maker"))
            val actor = seedUser("rotate-only")
            fixture.grantPlatformPermissionsWithViews(actor, ROTATE)
            revokeView(actor)
            val token = platformToken(actor, ROTATE)
            val before = versionCount(tenant)

            post("$base/$tenant/data-keys/rotate", REASON, token).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: tenant_data_key.view.") }
            }
            post("$base/$tenant/data-keys/1/destroy", REASON, token).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: tenant_data_key.view.") }
            }
            post("${ApiPaths.PLATFORM_DATA_KEYS}/kek-rewrap", REASON, token).andExpect {
                status { isForbidden() }
                jsonPath("$.detail") { value("Missing permission: tenant_data_key.view.") }
            }
            assertEquals(before, versionCount(tenant))
        }

        /** Removes the view from the actor's roles, then drops the cached effective permissions. */
        private fun revokeView(actor: UUID) {
            dsl.execute(
                "DELETE FROM role_permission WHERE organisation_id = ? " +
                    "AND permission_id = (SELECT id FROM permission " +
                    "WHERE permission_code = ?) " +
                    "AND role_id IN (SELECT role_id FROM user_role_assignment " +
                    "WHERE user_id = ? AND organisation_id = ?)",
                PlatformOrganisation.ID,
                VIEW,
                actor,
                PlatformOrganisation.ID,
            )
            // invalidate() deletes synchronously; the Redis cache's clear() may run asynchronously.
            cacheManager.getCache(EffectivePermissionResolver.CACHE_NAME)?.invalidate()
        }

        private fun rotate(
            tenant: UUID,
            token: AppPrincipalAuthenticationToken,
            idempotencyKey: String,
        ): String =
            mockMvc
                .post("$base/$tenant/data-keys/rotate") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, idempotencyKey)
                    contentType = MediaType.APPLICATION_JSON
                    content = REASON
                    with(authentication(token))
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
                .contentAsString

        private fun post(
            path: String,
            body: String,
            token: AppPrincipalAuthenticationToken,
        ) = mockMvc.post(path) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
            with(authentication(token))
        }

        private fun versionCount(tenant: UUID): Int =
            dsl
                .selectCount()
                .from(TENANT_DATA_KEY)
                .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(tenant))
                .fetchOne(0, Int::class.java) ?: 0

        private fun wrappedKey(
            tenant: UUID,
            version: Int,
        ): ByteArray {
            val row =
                dsl
                    .selectFrom(TENANT_DATA_KEY)
                    .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(tenant))
                    .and(TENANT_DATA_KEY.KEY_VERSION.eq(version))
                    .fetchSingle()
            return assertNotNull(row.wrappedKey, "the key is wrapped")
        }

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@data-keys.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private fun platformToken(
            userId: UUID,
            vararg permissions: String?,
        ) = principal(userId, PlatformOrganisation.ID, permissions.filterNotNull().toSet())

        private fun tenantToken(
            userId: UUID,
            tenant: UUID,
        ) = principal(userId, tenant, setOf(VIEW, ROTATE))

        private fun principal(
            userId: UUID,
            organisationId: UUID,
            permissions: Set<String>,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "user-$userId",
                organisationId = organisationId,
                membershipId = uuidV7(),
                email = "user@data-keys.test",
                fullName = "Data Keys User",
                permissions = permissions,
            ),
        )

        private companion object {
            const val VIEW = "tenant_data_key.view"
            const val ROTATE = "tenant_data_key.rotate"
            const val SECRET_KEY = "test_platform_data_key_secret"
            const val REASON = """{"reason":"Scheduled rotation for the audit"}"""
            val base = ApiPaths.PLATFORM_TENANTS

            fun reasonOf(text: String) = """{"reason":"$text"}"""
        }
    }

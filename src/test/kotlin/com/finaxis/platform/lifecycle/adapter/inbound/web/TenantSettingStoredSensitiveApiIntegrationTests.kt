package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.jayway.jsonpath.JsonPath
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tenant's own settings routes answer a stored sensitive row correctly end to end (#505,
 * finding F6): a stored envelope under a key the catalogue no longer marks sensitive is masked,
 * and an envelope the codec cannot read (tampered, destroyed version, malformed) is a `409
 * data_keys.unavailable` through MVC's exception-handler selection, never a `500` and never a
 * body that names the tenant or a plaintext.
 *
 * Every test takes a fresh tenant with its own provisioned key and admin, so the rows and key
 * versions a test changes belong to that tenant alone; the shared context's other tenants are
 * never read or altered.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class TenantSettingStoredSensitiveApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val store: OrganisationSettingsStore,
        private val database: IsolatedPostgresDatabase,
        transactionManager: PlatformTransactionManager,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
        private val transaction = TransactionTemplate(transactionManager)

        /** A fresh tenant and the seeded user the fixture granted its TENANT_ADMIN role. */
        private data class Tenant(
            val id: UUID,
            val admin: UUID,
        )

        @Test
        fun `a stored sensitive row under a non-sensitive key is masked on both routes`() {
            val tenant = tenantWithAdmin("settings-api-masked")
            writeSensitive(tenant, NON_SENSITIVE_KEY, SECRET)
            val token = tenantToken(tenant)

            mockMvc
                .get("$ITEM_PATH") { with(authentication(token)) }
                .andExpect {
                    status { isOk() }
                    jsonPath("$.key") { value(NON_SENSITIVE_KEY) }
                    jsonPath("$.value") { value(MASK) }
                    jsonPath("$.sensitive") { value(true) }
                }.andReturn()
                .response.contentAsString
                .also { assertFalse(SECRET in it, "the item leaks the plaintext") }

            val list =
                mockMvc
                    .get(ApiPaths.TENANT_SETTINGS) { with(authentication(token)) }
                    .andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString
            val item =
                JsonPath
                    .parse(list)
                    .read<List<Map<String, Any?>>>(
                        "$.items[?(@.key == '$NON_SENSITIVE_KEY')]",
                    ).single()
            assertEquals(MASK, item["value"])
            assertEquals(true, item["sensitive"])
            assertFalse(SECRET in list, "the list leaks the plaintext")
            assertTrue(MASK in list, "the list does not mask the row")
        }

        @Test
        fun `a tampered envelope is a 409 data_keys_unavailable on the item and the list`() {
            val tenant = tenantWithAdmin("settings-api-tampered")
            writeSensitive(tenant, NON_SENSITIVE_KEY, SECRET)
            tamperEnvelope(tenant, NON_SENSITIVE_KEY)

            expectUnavailable(tenant, ITEM_PATH)
            expectUnavailable(tenant, ApiPaths.TENANT_SETTINGS)
        }

        @Test
        fun `a sensitive row that is not an envelope is a 409 data_keys_unavailable`() {
            val tenant = tenantWithAdmin("settings-api-malformed")
            writeSensitive(tenant, NON_SENSITIVE_KEY, SECRET)
            database.ownerDsl.execute(
                "UPDATE organisation_setting SET setting_value = '\"not-an-envelope\"', " +
                    "is_sensitive = TRUE " +
                    "WHERE organisation_id = '${tenant.id}' " +
                    "AND setting_key = '$NON_SENSITIVE_KEY' " +
                    "AND effective_to IS NULL",
            )

            expectUnavailable(tenant, ITEM_PATH)
            expectUnavailable(tenant, ApiPaths.TENANT_SETTINGS)
        }

        @Test
        fun `an envelope under a destroyed key version is a 409 data_keys_unavailable`() {
            val tenant = tenantWithAdmin("settings-api-destroyed")
            writeSensitive(tenant, NON_SENSITIVE_KEY, SECRET)
            // A destroyed row is legal only with its destroyed_at and retired_at set and no
            // wrapped key (chk_tenant_data_key_material and chk_tenant_data_key_dates); the
            // partial unique index admits it, since the row is no longer ACTIVE.
            database.ownerDsl.execute(
                "UPDATE tenant_data_key SET status = 'DESTROYED', wrapped_key = NULL, " +
                    "retired_at = now(), destroyed_at = now(), updated_at = now(), " +
                    "row_version = row_version + 1 " +
                    "WHERE organisation_id = '${tenant.id}' AND status = 'ACTIVE'",
            )

            expectUnavailable(tenant, ITEM_PATH)
            expectUnavailable(tenant, ApiPaths.TENANT_SETTINGS)
        }

        private fun expectUnavailable(
            tenant: Tenant,
            path: String,
        ) {
            val body =
                mockMvc
                    .get(path) { with(authentication(tenantToken(tenant))) }
                    .andExpect {
                        status { isConflict() }
                        jsonPath("$.code") { value("data_keys.unavailable") }
                    }.andReturn()
                    .response.contentAsString
            assertFalse(tenant.id.toString() in body, "$path names the tenant")
            assertFalse(SECRET in body, "$path leaks the plaintext")
        }

        private fun writeSensitive(
            tenant: Tenant,
            key: String,
            value: String,
        ) {
            transaction.execute {
                TenantDataScope.within(tenant.id) {
                    store.upsertSetting(tenant.id, key, value, "STRING", true, SystemActor.ID)
                }
            }
        }

        /** Flips the first payload character of the stored envelope (the GCM nonce). */
        private fun tamperEnvelope(
            tenant: Tenant,
            key: String,
        ) {
            val stored =
                database.ownerDsl
                    .select(ORGANISATION_SETTING.SETTING_VALUE)
                    .from(ORGANISATION_SETTING)
                    .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(tenant.id))
                    .and(ORGANISATION_SETTING.SETTING_KEY.eq(key))
                    .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
                    .fetchSingle()
                    .value1()!!
                    .data()
            val envelope = stored.trim('"')
            val index = envelope.lastIndexOf('.') + 1
            val flipped = if (envelope[index] == 'A') 'B' else 'A'
            val tampered = envelope.substring(0, index) + flipped + envelope.substring(index + 1)
            database.ownerDsl.execute(
                "UPDATE organisation_setting SET setting_value = '\"$tampered\"' " +
                    "WHERE organisation_id = '${tenant.id}' AND setting_key = '$key' " +
                    "AND effective_to IS NULL",
            )
        }

        /**
         * A fresh tenant, provisioned with its own key, whose TENANT_ADMIN is a seeded user. The
         * admin is granted that role through the real fixture, so the route's permission check
         * runs against the database rather than the token.
         */
        private fun tenantWithAdmin(label: String): Tenant {
            val admin = seedUser(label)
            return Tenant(fixture.createActiveOrganisation(label, admin), admin)
        }

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@stored-sensitive.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private fun tenantToken(tenant: Tenant): AppPrincipalAuthenticationToken =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = tenant.admin,
                    keycloakSubject = "tenant-user-${tenant.admin}",
                    organisationId = tenant.id,
                    membershipId = uuidV7(),
                    email = "admin@stored-sensitive.test",
                    fullName = "Tenant Admin",
                    permissions = setOf("settings.update"),
                ),
            )

        private companion object {
            const val NON_SENSITIVE_KEY = "default_timezone"
            const val ITEM_PATH = "${ApiPaths.TENANT_SETTINGS}/$NON_SENSITIVE_KEY"
            const val SECRET = "stored-secret-hunter2"

            /** The wire mask a sensitive value answers with (the service's private constant). */
            const val MASK = "***REDACTED***"
        }
    }

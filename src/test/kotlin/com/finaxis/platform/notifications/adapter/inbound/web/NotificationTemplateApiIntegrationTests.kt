package com.finaxis.platform.notifications.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_TEMPLATE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.notifications.application.template.NotificationTemplateResolver
import com.finaxis.platform.notifications.application.template.NotificationTemplateStore
import com.finaxis.platform.notifications.application.template.TemplateFilter
import com.finaxis.platform.notifications.application.template.render
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.notifications.domain.NotificationPermissions
import com.finaxis.platform.notifications.domain.TemplateText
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
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Full-stack proof of `/api/v1/tenant/notification-templates` and the seeded defaults (#536). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class NotificationTemplateApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        private val resolver: NotificationTemplateResolver,
        private val store: NotificationTemplateStore,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

        @Test
        fun `every event has a valid default in both languages on each of its channels`() {
            val defaults =
                store
                    .search(uuidV7(), TemplateFilter(null, null, null, 0, 100))
                    .items
            val expected =
                NotificationEvent.entries.flatMap { event ->
                    event.channels.flatMap { channel ->
                        listOf("en", "sw").map { Triple(event.code, channel, it) }
                    }
                }

            assertEquals(
                expected.toSet(),
                defaults.map { Triple(it.eventCode, it.channel, it.language) }.toSet(),
            )
            defaults.forEach { template ->
                val event = assertNotNull(NotificationEvent.of(template.eventCode))
                listOfNotNull(template.subject, template.body).forEach {
                    assertTrue(TemplateText.usesOnly(it, event.placeholders), it)
                }
                event.required.forEach { assertTrue(TemplateText.holds(template.body, it)) }
                template.render(event.placeholders.associateWith { "x" })
            }
        }

        @Test
        fun `a Tanzanian member who prefers Kiswahili receives Kiswahili text`() {
            val tenant = tenant(TenantMarket.TANZANIA)

            val message =
                assertNotNull(
                    resolver.resolve(
                        tenant.id,
                        NotificationEvent.MEMBER_ADMITTED,
                        NotificationChannel.SMS,
                        "sw",
                    ),
                ).render(
                    mapOf(
                        "society_name" to "Umoja",
                        "member_name" to "Asha",
                        "member_number" to "M-1",
                    ),
                )

            assertEquals(
                "Umoja: Ndugu Asha. Karibu. Sasa wewe ni mwanachama. " +
                    "Namba yako ya uanachama ni M-1.",
                message.body,
            )
            assertEquals(
                "en",
                resolver
                    .resolve(
                        tenant.id,
                        NotificationEvent.MEMBER_ADMITTED,
                        NotificationChannel.SMS,
                        null,
                    )?.language,
            )
        }

        @Test
        fun `a tenant's own text is set, replaced, switched off and recorded`() {
            val tenant = tenant()
            val path = path("member.admitted", "SMS", "en")

            val created = set(tenant, path, "Karibu {member_name}").expect(200)
            assertEquals("TENANT", created.text("scope"))
            assertEquals("0", created.text("row_version"))
            val repeated = set(tenant, path, "Karibu {member_name}").expect(200)
            assertEquals("0", repeated.text("row_version"))
            assertEquals("Karibu {member_name}", resolved(tenant))

            val off = set(tenant, path, "Karibu {member_name}", active = false).expect(200)
            assertEquals(created.text("id"), off.text("id"))
            assertEquals("1", off.text("row_version"))
            assertTrue(resolved(tenant).startsWith("{society_name}: Dear"))

            val listed =
                list(tenant.editor, "?event_code=member.admitted&channel=SMS&language=en")
                    .expect(200)
                    .required("items")
            assertEquals(
                listOf("TENANT", "PLATFORM"),
                (0 until listed.size()).map { listed.get(it).text("scope") },
            )
            val other = list(tenant().editor, "?event_code=member.admitted&language=en")
            assertEquals(2, other.expect(200).required("items").size())

            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq(NotificationPermissions.TEMPLATE_MANAGE))
                    .fetch()
            assertEquals(2, audit.size)
            assertTrue("Karibu" !in audit.formatJSON())
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(tenant.id))
                    .and(CONFIGURATION_CHANGE.ENTITY_TYPE.eq("NOTIFICATION_TEMPLATE"))
                    .fetch()
            assertEquals(
                listOf("active", "active", "body"),
                changes.map { it.columnAffected!! }.sorted(),
            )
        }

        @Test
        fun `a listed template names its event's placeholders`() {
            val row =
                list(tenant().editor, "?event_code=member.acknowledgement.requested&language=en")
                    .expect(200)
                    .required("items")
                    .get(0)

            fun names(field: String) =
                row.required(field).let { names ->
                    (0 until names.size()).map { names.get(it).asString() }
                }

            assertEquals(listOf("code", "member_name", "society_name"), names("placeholders"))
            assertEquals(listOf("code"), names("required_placeholders"))
        }

        @Test
        fun `a save naming an old row_version is refused`() {
            val tenant = tenant()
            val path = path("member.admitted", "SMS", "en")

            fun save(
                body: String,
                rowVersion: Long,
            ) = set(tenant, path, body, rowVersion = rowVersion)

            // Nothing of the tenant's to have read yet.
            save("One", 0).expect(409)
            set(tenant, path, "One").expect(200)
            assertEquals("1", save("Two", 0).expect(200).text("row_version"))
            assertEquals("notification.template_stale", save("Three", 0).expect(409).text("code"))
            assertEquals("Two", resolved(tenant))
        }

        @Test
        fun `inadmissible templates are refused`() {
            val tenant = tenant()
            val sms = path("member.admitted", "SMS", "en")
            val email = path("member.admitted", "EMAIL", "en")

            fun code(
                result: ResultActionsDsl,
                status: Int = 422,
            ) = result.expect(status).text("code").removePrefix("notification.template_")

            assertEquals("placeholder_invalid", code(set(tenant, sms, "{code}")))
            assertEquals("placeholder_invalid", code(set(tenant, sms, "{member_name")))
            assertEquals("body_invalid", code(set(tenant, sms, "x".repeat(481))))
            assertEquals("subject_invalid", code(set(tenant, sms, "Hi", subject = "Hi")))
            assertEquals("subject_invalid", code(set(tenant, email, "Hi")))
            assertEquals("subject_invalid", code(set(tenant, email, "Hi", subject = "a\nb")))
            assertEquals(
                "language_unsupported",
                code(set(tenant, path("member.admitted", "SMS", "fr"), "Salut")),
            )
            assertEquals(
                "placeholder_invalid",
                code(
                    set(
                        tenant,
                        path("member.acknowledgement.requested", "SMS", "en"),
                        "No code here",
                    ),
                ),
            )
            set(tenant, path("member.acknowledgement.requested", "EMAIL", "en"), "{code}", "S")
                .expect(404)
            set(tenant, path("member.unknown", "SMS", "en"), "Hi").expect(404)
        }

        @Test
        fun `a subject holding a line or paragraph separator is refused`() {
            val tenant = tenant()
            val email = path("member.admitted", "EMAIL", "en")

            listOf("a\u2028b", "a\u2029b").forEach {
                val refused = set(tenant, email, "Hi", subject = it).expect(422)
                assertEquals("notification.template_subject_invalid", refused.text("code"))
            }
        }

        @Test
        fun `an override whose language the pack dropped can still be switched off`() {
            val tenant = tenant()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(NOTIFICATION_TEMPLATE)
                .set(NOTIFICATION_TEMPLATE.ORGANISATION_ID, tenant.id)
                .set(NOTIFICATION_TEMPLATE.EVENT_CODE, "member.admitted")
                .set(NOTIFICATION_TEMPLATE.CHANNEL, "SMS")
                .set(NOTIFICATION_TEMPLATE.LANGUAGE, "fr")
                .set(NOTIFICATION_TEMPLATE.BODY, "Salut")
                .set(NOTIFICATION_TEMPLATE.ACTIVE, true)
                .set(NOTIFICATION_TEMPLATE.CREATED_AT, now)
                .set(NOTIFICATION_TEMPLATE.UPDATED_AT, now)
                .execute()
            val path = path("member.admitted", "SMS", "fr")

            set(tenant, path, "Salut").expect(422)
            assertEquals(
                "false",
                set(tenant, path, "Salut", active = false).expect(200).text("active"),
            )
        }

        @Test
        fun `a platform administrator rewrites a default, checked and recorded without text`() {
            val admin = fixture.createPlatformOperator("default-template-admin")
            val platform = token(PlatformOrganisation.ID, admin)
            val tenant = tenant()
            val before =
                mockMvc
                    .get(
                        "${ApiPaths.PLATFORM_NOTIFICATION_TEMPLATES}" +
                            "?event_code=member.admitted&channel=SMS&language=en",
                    ) { with(authentication(platform)) }
                    .expect(200)
                    .required("items")
            assertEquals(1, before.size())
            val original = before.get(0).text("body")
            val version = before.get(0).required("row_version").asLong()

            try {
                assertEquals(
                    "notification.template_placeholder_invalid",
                    rewrite(platform, "{code}", version).expect(422).text("code"),
                )
                assertEquals(
                    "notification.template_stale",
                    rewrite(platform, "Karibu", version + 1).expect(409).text("code"),
                )
                rewrite(platform, "Karibu", 0, language = "fr").expect(404)
                // A tenant's editor has no way in.
                rewrite(tenant.editor, "Karibu", version).expect(403)

                val changed = rewrite(platform, "Karibu {member_name}", version).expect(200)
                assertEquals("PLATFORM", changed.text("scope"))
                assertEquals("${version + 1}", changed.text("row_version"))
                assertEquals("Karibu {member_name}", resolved(tenant))

                assertRecordedForThePlatform(admin)
            } finally {
                restoreDefault(original, version)
            }
        }

        private fun rewrite(
            principal: AppPrincipalAuthenticationToken,
            body: String,
            rowVersion: Long,
            language: String = "en",
        ): ResultActionsDsl =
            mockMvc.put(
                "${ApiPaths.PLATFORM_NOTIFICATION_TEMPLATES}/member.admitted/SMS/$language",
            ) {
                with(authentication(principal))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    apiJsonCodec.mapper.writeValueAsString(
                        mapOf("body" to body, "row_version" to rowVersion),
                    )
            }

        private fun assertRecordedForThePlatform(admin: UUID) {
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ACTOR_USER_ID.eq(admin))
                    .and(
                        AUDIT_EVENT.ACTION.eq(NotificationPermissions.DEFAULT_TEMPLATE_MANAGE),
                    ).fetch()
            assertEquals(PlatformOrganisation.ID, audit.single().organisationId)
            assertTrue("Karibu" !in audit.formatJSON())
            val logged =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ACTOR_USER_ID.eq(admin))
                    .fetch()
            assertEquals(listOf("body"), logged.map { it.columnAffected })
            assertEquals(PlatformOrganisation.ID, logged.single().organisationId)
        }

        /** The default is shared seed data. */
        private fun restoreDefault(
            body: String,
            rowVersion: Long,
        ) {
            dsl
                .update(NOTIFICATION_TEMPLATE)
                .set(NOTIFICATION_TEMPLATE.BODY, body)
                .set(NOTIFICATION_TEMPLATE.ROW_VERSION, rowVersion)
                .where(NOTIFICATION_TEMPLATE.ORGANISATION_ID.isNull)
                .and(NOTIFICATION_TEMPLATE.EVENT_CODE.eq("member.admitted"))
                .and(NOTIFICATION_TEMPLATE.CHANNEL.eq("SMS"))
                .and(NOTIFICATION_TEMPLATE.LANGUAGE.eq("en"))
                .execute()
        }

        @Test
        fun `the permissions gate the routes`() {
            val tenant = tenant()
            val outsider = token(tenant.id, seedUser())

            list(outsider).expect(403)
            set(tenant.copy(editor = outsider), path("member.admitted", "SMS", "en"), "Hi")
                .expect(403)
        }

        private data class Tenant(
            val id: UUID,
            val editor: AppPrincipalAuthenticationToken,
        )

        private fun tenant(market: TenantMarket = TenantMarket.KENYA): Tenant {
            val admin = fixture.createPlatformOperator("template-admin")
            val organisation =
                withRequestContext {
                    fixture.createActiveOrganisation("template", admin, market)
                }
            val editor = seedUser()
            fixture.grantTenantPermissionsWithViews(
                organisation,
                editor,
                NotificationPermissions.TEMPLATE_MANAGE,
            )
            return Tenant(organisation, token(organisation, editor))
        }

        private fun resolved(tenant: Tenant): String =
            assertNotNull(
                resolver.resolve(
                    tenant.id,
                    NotificationEvent.MEMBER_ADMITTED,
                    NotificationChannel.SMS,
                    "en",
                ),
            ).body

        private fun path(
            event: String,
            channel: String,
            language: String,
        ) = "${ApiPaths.NOTIFICATION_TEMPLATES}/$event/$channel/$language"

        @Suppress("LongParameterList") // A test request, one field each.
        private fun set(
            tenant: Tenant,
            path: String,
            body: String,
            subject: String? = null,
            active: Boolean = true,
            rowVersion: Long? = null,
        ): ResultActionsDsl =
            mockMvc.put(path) {
                with(authentication(tenant.editor))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    apiJsonCodec.mapper.writeValueAsString(
                        mapOf(
                            "subject" to subject,
                            "body" to body,
                            "active" to active,
                            "row_version" to rowVersion,
                        ),
                    )
            }

        private fun list(
            principal: AppPrincipalAuthenticationToken,
            query: String = "",
        ): ResultActionsDsl =
            mockMvc.get(ApiPaths.NOTIFICATION_TEMPLATES + query) {
                with(authentication(principal))
            }

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun token(
            organisation: UUID,
            user: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = organisation,
                membershipId = uuidV7(),
                email = "$user@templates.test",
                fullName = "Template test",
                permissions =
                    setOf(
                        NotificationPermissions.TEMPLATE_VIEW,
                        NotificationPermissions.TEMPLATE_MANAGE,
                        NotificationPermissions.DEFAULT_TEMPLATE_MANAGE,
                    ),
            ),
        )

        private fun seedUser(): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "template-$id")
                .set(USER_ACCOUNT.EMAIL, "$id@templates.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, "Template editor")
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }
    }

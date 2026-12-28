package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tenants, people and requests the `/api/v1/members` suites share. */
open class MemberApiTestSupport(
    protected val mockMvc: MockMvc,
    protected val dsl: DSLContext,
    protected val apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    protected val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    protected data class Tenant(
        val id: UUID,
        val maker: AppPrincipalAuthenticationToken,
    )

    /** A Tanzanian tenant (English, Swahili) and a maker holding the capture tenant-wide. */
    protected fun tenant(): Tenant {
        val admin = fixture.createPlatformOperator("member-admin")
        val organisation =
            withRequestContext {
                fixture.createActiveOrganisation("member", admin, TenantMarket.TANZANIA)
            }
        val maker = seedUser("member-maker")
        fixture.grantTenantPermissionsWithViews(organisation, maker, MemberPermissions.CAPTURE)
        return Tenant(organisation, token(organisation, maker))
    }

    protected fun branch(
        organisation: UUID,
        status: String = "ACTIVE",
    ): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BRANCH)
            .set(BRANCH.ID, id)
            .set(BRANCH.ORGANISATION_ID, organisation)
            .set(BRANCH.BRANCH_CODE, "B-$id")
            .set(BRANCH.BRANCH_NAME, "Member branch")
            .set(BRANCH.BRANCH_TYPE, "BRANCH")
            .set(BRANCH.STATUS, status)
            .set(BRANCH.TIMEZONE, "Africa/Nairobi")
            .set(BRANCH.CREATED_AT, now)
            .set(BRANCH.UPDATED_AT, now)
            .execute()
        return id
    }

    protected fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@members.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .execute()
        return id
    }

    protected fun token(
        organisation: UUID,
        user: UUID,
        permissions: Set<String> = setOf(MemberPermissions.CAPTURE, MemberPermissions.VIEW),
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = user,
            keycloakSubject = "subject-$user",
            organisationId = organisation,
            membershipId = uuidV7(),
            email = "$user@members.test",
            fullName = "Member test",
            permissions = permissions,
        ),
    )

    /** A member as the client states them; [capture] and [amendment] are the two bodies. */
    protected data class Form(
        val branch: UUID,
        val firstName: String = "Zawadi",
        val lastName: String = "Mollel",
        val language: String? = null,
        val dateOfBirth: String = "31-01-1990",
        val locality: String = "Moshi",
    ) {
        fun capture(type: String = "INDIVIDUAL"): String = """{"member_type":"$type",${fields()}}"""

        fun amendment(rowVersion: Long): String = """{"row_version":$rowVersion,${fields()}}"""

        private fun fields(): String {
            val preferred = language?.let { """"preferred_language":"$it",""" }.orEmpty()
            return """"home_branch_id":"$branch",$preferred
                "person":{"first_name":"$firstName","middle_name":"Neema",
                "last_name":"$lastName","date_of_birth":"$dateOfBirth",
                "place_of_birth":"Ubetu","occupation":"Farmer","gender":"FEMALE",
                "marital_status":"SINGLE","nationality":"KE"},
                "addresses":[{"address_type":"PHYSICAL","line1":"Plot 17 Kibo Road",
                "locality":"$locality","country_code":"KE"}]"""
        }
    }

    protected fun capture(
        token: AppPrincipalAuthenticationToken,
        content: String,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        mockMvc.post(ApiPaths.MEMBERS) {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
            contentType = MediaType.APPLICATION_JSON
            this.content = content
            with(authentication(token))
        }

    protected fun captureId(
        token: AppPrincipalAuthenticationToken,
        content: String,
    ): UUID = UUID.fromString(capture(token, content).expect(201).text("id"))

    protected fun ResultActionsDsl.expect(status: Int): JsonNode {
        val response = andReturn().response
        assertEquals(status, response.status, response.contentAsString)
        return apiJsonCodec.mapper.readTree(response.contentAsString)
    }

    protected fun JsonNode.text(field: String): String = required(field).asString()

    protected fun JsonNode.fields(): Set<String> = propertyNames().toSet()

    /** The value of [field], or null when it is absent or null. */
    protected fun JsonNode.nullable(field: String): String? =
        get(field)?.takeUnless { it.isNull }?.asString()

    /** The ids of the people a record names, each of whom must carry a name. */
    protected fun JsonNode.people(): List<UUID> =
        required("people").toList().map {
            assertTrue(it.text("display_name").isNotBlank(), it.toString())
            UUID.fromString(it.text("id"))
        }
}

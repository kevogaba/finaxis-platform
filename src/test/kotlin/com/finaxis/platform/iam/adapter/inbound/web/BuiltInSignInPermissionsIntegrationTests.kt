package com.finaxis.platform.iam.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.context.ActiveOrganisationContextService
import com.finaxis.platform.jooq.tables.references.KEYCLOAK_IDENTITY_LINK
import com.finaxis.platform.jooq.tables.references.MEMBERSHIP_PERMISSION
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.ROLE_PERMISSION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.jayway.jsonpath.JsonPath
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.empty
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR 0065: every active member can choose their organisation and read their profile, whatever
 * roles they hold, and only an active membership gives it.
 *
 * Each test signs in a user of its own, so the seed stays as it is.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class BuiltInSignInPermissionsIntegrationTests(
    @Autowired private val dsl: DSLContext,
    @Autowired private val mockMvc: MockMvc,
) {
    @Test
    fun `a member with no role can select the organisation and read their profile`() {
        val member = member("ACTIVE")

        assertCanSignIn(member)
        profile(member).andExpect {
            jsonPath("$.roles") { value(empty<Any>()) }
            jsonPath("$.permissions") { value(contains(*BUILT_IN)) }
            jsonPath("$.permission_scopes[*].code") { value(contains(*BUILT_IN)) }
        }
    }

    @Test
    fun `a member whose only role is branch scoped can select the organisation`() {
        val member = member("ACTIVE")
        assignBranchRole(member)

        assertCanSignIn(member)
    }

    @Test
    fun `a direct deny of the built-in codes does not stop an active member`() {
        val member = member("ACTIVE")
        BUILT_IN.forEach { deny(member, it) }

        assertCanSignIn(member)
        profile(member).andExpect { jsonPath("$.permissions") { value(contains(*BUILT_IN)) } }
    }

    @Test
    fun `a member who is not active is still refused`() {
        for (status in listOf("PENDING_APPROVAL", "SUSPENDED", "REVOKED")) {
            val member = member(status)

            organisations(member).andExpect {
                status { isOk() }
                jsonPath("$.items") { value(empty<Any>()) }
                jsonPath("$.page.total_items") { value(0) }
            }
            selectOrganisation(member).andExpect { status { isForbidden() } }
        }
    }

    private fun assertCanSignIn(member: Member) {
        organisations(member).andExpect {
            status { isOk() }
            jsonPath("$.items[*].organisation_id") { value(contains(ORGANISATION_ID.toString())) }
            jsonPath("$.page.total_items") { value(1) }
        }
        profile(member).andExpect { status { isOk() } }
    }

    private fun organisations(member: Member): ResultActionsDsl =
        mockMvc.get("/api/v1/auth/organisations") { with(member.token()) }

    private fun selectOrganisation(member: Member): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/select-organisation") {
            with(member.token())
            contentType = MediaType.APPLICATION_JSON
            content = """{"organisation_id":"$ORGANISATION_ID"}"""
        }

    /** The profile read with the context that selecting the organisation issued. */
    private fun profile(member: Member): ResultActionsDsl {
        val selection =
            selectOrganisation(member).andExpect { status { isOk() } }.andReturn().response
        val context = JsonPath.read<String>(selection.contentAsString, "$.context_token")
        return mockMvc.get("/api/v1/auth/me") {
            with(member.token())
            header(ActiveOrganisationContextService.HEADER, context)
        }
    }

    private fun member(status: String): Member {
        val member = Member(uuidV7(), uuidV7())
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, member.userId)
            .set(USER_ACCOUNT.USERNAME, "user-${member.userId}")
            .set(USER_ACCOUNT.EMAIL, "user-${member.userId}@example.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Member")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(KEYCLOAK_IDENTITY_LINK)
            .set(KEYCLOAK_IDENTITY_LINK.USER_ID, member.userId)
            .set(KEYCLOAK_IDENTITY_LINK.PROVIDER, "KEYCLOAK")
            .set(KEYCLOAK_IDENTITY_LINK.SUBJECT, member.userId.toString())
            .set(KEYCLOAK_IDENTITY_LINK.LINKED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.CREATED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ID, member.membershipId)
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, ORGANISATION_ID)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, member.userId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, status)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, "STAFF")
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                TestMemberNumbers.forStatus(dsl, ORGANISATION_ID, status),
            ).set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            .execute()
        return member
    }

    /** A role that grants one unrelated code at one branch, and nothing about signing in. */
    private fun assignBranchRole(member: Member) {
        val roleId = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(ROLE)
            .set(ROLE.ID, roleId)
            .set(ROLE.ORGANISATION_ID, ORGANISATION_ID)
            .set(ROLE.ROLE_CODE, "branch-only-$roleId")
            .set(ROLE.ROLE_NAME, "Branch only")
            .set(ROLE.STATUS, "ACTIVE")
            .set(ROLE.CREATED_AT, now)
            .set(ROLE.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(ROLE_PERMISSION)
            .set(ROLE_PERMISSION.ORGANISATION_ID, ORGANISATION_ID)
            .set(ROLE_PERMISSION.ROLE_ID, roleId)
            .set(ROLE_PERMISSION.PERMISSION_ID, permissionId("branch.view"))
            .set(ROLE_PERMISSION.GRANTED_AT, now)
            .set(ROLE_PERMISSION.CREATED_AT, now)
            .set(ROLE_PERMISSION.UPDATED_AT, now)
            .execute()
        dsl
            .insertInto(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.ORGANISATION_ID, ORGANISATION_ID)
            .set(USER_ROLE_ASSIGNMENT.USER_ID, member.userId)
            .set(USER_ROLE_ASSIGNMENT.ROLE_ID, roleId)
            .set(USER_ROLE_ASSIGNMENT.BRANCH_ID, HEAD_OFFICE_BRANCH_ID)
            .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, "BRANCH")
            .set(USER_ROLE_ASSIGNMENT.STATUS, "ACTIVE")
            .set(USER_ROLE_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.CREATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .execute()
    }

    private fun deny(
        member: Member,
        code: String,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBERSHIP_PERMISSION)
            .set(MEMBERSHIP_PERMISSION.ORGANISATION_ID, ORGANISATION_ID)
            .set(MEMBERSHIP_PERMISSION.MEMBERSHIP_ID, member.membershipId)
            .set(MEMBERSHIP_PERMISSION.PERMISSION_ID, permissionId(code))
            .set(MEMBERSHIP_PERMISSION.EFFECT, "DENY")
            .set(MEMBERSHIP_PERMISSION.GRANTED_AT, now)
            .set(MEMBERSHIP_PERMISSION.CREATED_AT, now)
            .set(MEMBERSHIP_PERMISSION.UPDATED_AT, now)
            .execute()
    }

    private fun permissionId(code: String): UUID =
        requireNotNull(
            dsl
                .select(PERMISSION.ID)
                .from(PERMISSION)
                .where(PERMISSION.PERMISSION_CODE.eq(code))
                .fetchOne(PERMISSION.ID),
        )

    private data class Member(
        val userId: UUID,
        val membershipId: UUID,
    ) {
        fun token() = jwt().jwt { it.subject(userId.toString()) }
    }

    private companion object {
        val BUILT_IN = arrayOf("auth.select_branch", "auth.select_organisation", "iam.profile.read")
        val ORGANISATION_ID: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val HEAD_OFFICE_BRANCH_ID: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}

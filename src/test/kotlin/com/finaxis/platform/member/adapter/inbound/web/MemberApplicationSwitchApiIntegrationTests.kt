package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The identity-verification and applications switches (ADR 0066, #550): what each lets the captor
 * or a submitter do when it is off, and that neither relaxes the other.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberApplicationSwitchApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @ParameterizedTest(name = "identity off={0}, applications off={1}")
        @CsvSource("false,false", "true,false", "false,true", "true,true")
        fun `each switch governs only its own decisions`(
            identityOff: Boolean,
            applicationsOff: Boolean,
        ) {
            val society = society()
            val maker = insider(society)
            if (identityOff) switchOff(society, IDENTITY_SWITCH)
            if (applicationsOff) switchOff(society, APPLICATION_SWITCH)
            val member = complete(society)
            submit(society, member).expect(200)

            if (identityOff) {
                verifyAll(society, member, token = maker)
                act(maker, member, "complete-verification").expect(200)
            } else {
                refused(maker, member, "complete-verification", "member.verifier_is_maker")
                verifyAll(society, member)
                act(society.verifier, member, "complete-verification").expect(200)
            }
            listOf("approve", "admit").forEach { route ->
                if (applicationsOff) {
                    act(maker, member, route).expect(200)
                } else {
                    refused(maker, member, route, "member.checker_is_maker")
                    act(society.approver, member, route).expect(200)
                }
            }

            assertEquals("ACTIVE", status(member))
            val organisation = society.tenant.id
            assertSelfApprovals(organisation, "member.identifier_verify", identityOff)
            assertSelfApprovals(organisation, "member.complete_verification", identityOff)
            assertSelfApprovals(organisation, "member.approve", applicationsOff)
            assertSelfApprovals(organisation, "member.admit", applicationsOff)
        }

        @Test
        fun `a maker's own identity check is refused while the switch is on`() {
            val society = society()
            val maker = insider(society)
            switchOff(society, APPLICATION_SWITCH)
            val member = complete(society)
            submit(society, member).expect(200)

            refused(maker, member, "complete-verification", "member.verifier_is_maker")
            assertEquals(1, denials(society, "member.complete_verification"))
        }

        @Test
        fun `with the switch off the maker returns and rejects, audited as their own`() {
            val society = society()
            val maker = insider(society)
            switchOff(society, APPLICATION_SWITCH)
            val member = underReview(society)

            act(maker, member, "return", reason = "Again").expect(200)
            submit(society, member).expect(200)
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(maker, member, "reject", reason = "No").expect(200)

            listOf("member.return", "member.reject").forEach {
                assertEquals(listOf("HIGH" to true), dsl.selfApprovals(society.tenant.id, it))
            }
        }

        @Test
        fun `with both switches off a maker without the permission is still refused`() {
            val society = society()
            switchOff(society, IDENTITY_SWITCH)
            switchOff(society, APPLICATION_SWITCH)
            val member = complete(society)
            submit(society, member).expect(200)

            act(society.maker, member, "complete-verification").expect(403)
            listOf("approve", "admit").forEach { act(society.maker, member, it).expect(403) }
            act(society.maker, member, "return", reason = "No").expect(403)
            assertEquals("SUBMITTED", status(member))
        }

        @Test
        fun `a past submitter is covered as well as the captor`() {
            val society = society()
            val member = underReview(society)
            val submitter = society.approver.principal.userId
            submittedOnce(society, member, submitter)

            refused(society.approver, member, "approve", "member.checker_is_maker")

            switchOff(society, APPLICATION_SWITCH)
            act(society.approver, member, "approve").expect(200)
            assertEquals(
                listOf("HIGH" to true),
                dsl.selfApprovals(society.tenant.id, "member.approve"),
            )
        }

        @Test
        fun `a repeated self-admission answers as the first did, whatever the switch says now`() {
            val society = society()
            val maker = insider(society)
            switchOff(society, APPLICATION_SWITCH)
            val member = approved(society)
            val attempt = Attempt(version(member))

            val first = act(maker, member, "admit", attempt = attempt).expect(200)

            assertEquals(first, act(maker, member, "admit", attempt = attempt).expect(200))
            dsl
                .deleteFrom(ORGANISATION_SETTING)
                .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(society.tenant.id))
                .and(ORGANISATION_SETTING.SETTING_KEY.eq(APPLICATION_SWITCH))
                .execute()
            val again = Attempt(attempt.rowVersion)
            assertEquals(first, act(maker, member, "admit", attempt = again).expect(200))
            assertEquals(1, dsl.selfApprovals(society.tenant.id, "member.admit").size)
        }

        /** Every [action] row is a `HIGH` self-approval exactly when [own]. */
        private fun assertSelfApprovals(
            organisation: UUID,
            action: String,
            own: Boolean,
        ) {
            val rows = dsl.selfApprovals(organisation, action)
            assertTrue(rows.isNotEmpty(), action)
            rows.forEach { (severity, selfApproved) ->
                assertEquals(own, selfApproved, action)
                assertEquals(own, severity == "HIGH", action)
            }
        }

        /** The society's captor, also holding the deciding permissions. */
        private fun insider(society: Society): AppPrincipalAuthenticationToken {
            // Before the author's first request: what a user may do is cached.
            val author = society.maker.principal.userId
            val codes = arrayOf(MemberPermissions.APPROVE, MemberPermissions.IDENTITY_VERIFY)
            fixture.grantTenantPermissionsWithViews(society.tenant.id, author, *codes)
            return token(
                society.tenant.id,
                author,
                codes.toSet() + MemberPermissions.CAPTURE + MemberPermissions.VIEW,
            )
        }

        private fun switchOff(
            society: Society,
            key: String,
        ) = dsl.switchSecondPersonOff(society.tenant.id, key)

        private fun refused(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            route: String,
            code: String,
        ) = assertEquals(code, act(token, member, route).expect(403).text("code"))

        /** An earlier `SUBMIT` log row, as if [actor] had once submitted the application. */
        private fun submittedOnce(
            society: Society,
            member: UUID,
            actor: UUID,
        ) {
            val now = OffsetDateTime.now()
            dsl
                .insertInto(MEMBER_TRANSITION_LOG)
                .set(MEMBER_TRANSITION_LOG.ID, uuidV7())
                .set(MEMBER_TRANSITION_LOG.ORGANISATION_ID, society.tenant.id)
                .set(MEMBER_TRANSITION_LOG.ENTITY_ID, member)
                .set(MEMBER_TRANSITION_LOG.TRANSITION_NAME, "SUBMIT")
                .set(MEMBER_TRANSITION_LOG.STATUS_FROM, "DRAFT")
                .set(MEMBER_TRANSITION_LOG.STATUS_TO, "SUBMITTED")
                .set(MEMBER_TRANSITION_LOG.CREATED_AT, now)
                .set(MEMBER_TRANSITION_LOG.CREATED_BY, actor)
                .set(MEMBER_TRANSITION_LOG.UPDATED_AT, now)
                .set(MEMBER_TRANSITION_LOG.UPDATED_BY, actor)
                .execute()
        }

        private companion object {
            const val IDENTITY_SWITCH = "require_maker_checker_for_identity_verification"
            const val APPLICATION_SWITCH = "require_maker_checker_for_member_applications"
        }
    }

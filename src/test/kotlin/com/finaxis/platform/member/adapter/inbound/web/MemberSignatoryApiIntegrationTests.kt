package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberMandates
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberSignatoryCompleteness
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.put
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of joint, group and corporate members (#541, ADR 0062): the by-laws decide
 * which kinds are captured, signatories are individual members replaced by the draft's author, the
 * completeness check refuses a mandate without enough of them, and a signatory who leaves is
 * flagged on every member they sign for.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberSignatoryApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var bylaws: BylawPolicyService

        @Autowired private lateinit var businessDates: MemberBusinessDateLookup

        @Autowired private lateinit var members: MemberStore

        @Autowired private lateinit var completeness: MemberSignatoryCompleteness

        @Autowired private lateinit var mandates: MemberMandates

        @Autowired private lateinit var standings: MemberStandings

        @Autowired private lateinit var policy: RegulatoryPolicy

        @Autowired private lateinit var societyPolicy: SocietyPolicy

        @Autowired private lateinit var transactions: TransactionTemplate

        @Test
        fun `the by-laws decide which kinds are captured, each with its own details`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "GROUP", "CORPORATE")

            assertEquals(
                "member.member_type_not_allowed",
                capture(tenant.maker, entity(branch, "JOINT")).expect(422).text("code"),
            )
            assertEquals(
                "member.member_type_not_allowed",
                capture(tenant.maker, Form(branch).capture()).expect(422).text("code"),
            )
            assertEquals(
                "member.details_not_for_type",
                capture(tenant.maker, Form(branch).capture("GROUP")).expect(422).text("code"),
            )
            val id = captureId(tenant.maker, entity(branch, "GROUP"))
            val read = read(tenant.maker, "${ApiPaths.MEMBERS}/$id").expect(200)
            assertEquals("Umoja Traders", read.text("display_name"))
            assertTrue(read.required("person").isNull)
        }

        @Test
        fun `signatories are individual members, replaced by the author, kept when unchanged`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "GROUP")
            val first = captureId(tenant.maker, Form(branch).capture())
            val second = captureId(tenant.maker, Form(branch).capture())
            val group = captureId(tenant.maker, entity(branch, "GROUP"))

            val written =
                replace(tenant.maker, group, body(0, first to "Secretchair")).expect(200)
            assertEquals(setOf("id", "status", "row_version"), written.fields())
            replace(
                tenant.maker,
                group,
                body(1, first to "Secretchair", second to "Treasurer", rule = "ANY_TWO"),
            ).expect(200)

            val read = signatories(tenant.maker, group)
            assertEquals("ANY_TWO", read.text("mandate_rule"))
            assertEquals("2", read.text("required_signatories"))
            assertEquals("2", read.text("row_version"))
            assertEquals(2, read.required("signatories").size())
            assertEquals(2, rows(group).size)

            fun code(
                member: UUID,
                content: String,
                status: Int = 422,
            ) = replace(tenant.maker, member, content).expect(status).text("code")

            fun entry(content: String) =
                replace(tenant.maker, group, content)
                    .expect(422)
                    .required("violations")
                    .get(0)
                    .text("field")
            assertEquals("signatories[1]", entry(body(2, first to "a", first to "b")))
            assertEquals("member.signatories_not_allowed", code(first, body(0, second to "x")))
            assertEquals(
                "member.signatory_repeated",
                code(group, body(2, first to "a", first to "b")),
            )
            assertEquals("member.signatory_not_eligible", code(group, body(2, group to "a")))
            assertEquals("member.signatory_not_eligible", code(group, body(2, uuidV7() to "a")))
            assertEquals("member.stale", code(group, body(0), 409))
            // An erased person signs for nobody, and cannot be named again.
            dsl
                .update(MEMBER)
                .set(MEMBER.ERASED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(second))
                .execute()
            assertEquals(
                "member.signatory_not_eligible",
                code(group, body(2, second to "Treasurer")),
            )

            val other = seedUser("signatory-other")
            fixture.grantTenantPermissionsWithViews(tenant.id, other, MemberPermissions.CAPTURE)
            assertEquals(
                "member.not_author",
                replace(token(tenant.id, other), group, body(2)).expect(403).text("code"),
            )

            assertTrailWithoutRoles(tenant.id)

            assertFailsWith<DataIntegrityViolationException> {
                dsl
                    .update(MEMBER)
                    .set(MEMBER.MANDATE_RULE, "ALL")
                    .where(MEMBER.ID.eq(first))
                    .execute()
            }
        }

        @Test
        fun `admission counts only those who still sign, submission wants each one active`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "JOINT")
            val holders = List(3) { captureId(tenant.maker, Form(branch).capture()) }
            holders.forEachIndexed { index, holder -> activate(holder, "${index + 1}") }
            val joint = captureId(tenant.maker, entity(branch, "JOINT"))
            replace(
                tenant.maker,
                joint,
                body(0, *holders.map { it to "Holder" }.toTypedArray(), rule = "ALL"),
            ).expect(200)

            fun counted() = signatories(tenant.maker, joint).text("counted_signatories")

            status(holders[0], "DORMANT")
            assertEquals("3", counted())
            assertEquals("member.signatory_not_active", refusal(tenant, joint))
            assertEquals(null, refusal(tenant, joint, admission = true))

            status(holders[1], "SUSPENDED")
            assertEquals("2", counted())
            assertEquals(null, refusal(tenant, joint, admission = true))

            status(holders[2], "EXITING")
            assertEquals("1", counted())
            assertEquals(
                setOf(holders[0]),
                assertNotNull(mandates.of(tenant.id, joint)).signatoryMemberIds,
            )
            assertEquals(
                "member.signatories_insufficient",
                refusal(tenant, joint, admission = true),
            )
        }

        @Test
        fun `a name and a role are trimmed, and one of spaces only is refused`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "GROUP")
            val blank = "\u00a0\u2007 "

            assertEquals(
                "member.text_blank",
                capture(tenant.maker, entity(branch, "GROUP", blank)).expect(422).text("code"),
            )
            val group =
                captureId(tenant.maker, entity(branch, "GROUP", "\u00a0Umoja Traders\u00a0"))
            assertEquals(
                "Umoja Traders",
                read(tenant.maker, "${ApiPaths.MEMBERS}/$group").expect(200).text("display_name"),
            )

            val holder = captureId(tenant.maker, Form(branch).capture())
            assertEquals(
                "member.text_blank",
                replace(tenant.maker, group, body(0, holder to blank)).expect(422).text("code"),
            )
            replace(tenant.maker, group, body(0, holder to "Chair")).expect(200)
            val kept = rows(group).map { it.id }
            replace(tenant.maker, group, body(1, holder to "\u00a0Chair ")).expect(200)
            assertEquals(kept, rows(group).map { it.id })
            assertEquals(listOf("Chair"), rows(group).map { it.role })
        }

        @Test
        fun `a branch-scoped caller learns no name from, and changes nothing of, another branch`() {
            val tenant = tenant()
            val own = branch(tenant.id)
            val elsewhere = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "GROUP")
            val mine = captureId(tenant.maker, Form(own).capture())
            val theirs = captureId(tenant.maker, Form(elsewhere).capture())
            activate(mine, "1")
            activate(theirs, "2")
            val group = captureId(tenant.maker, entity(own, "GROUP"))
            val hidden = captureId(tenant.maker, entity(elsewhere, "GROUP"))
            replace(tenant.maker, group, body(0, mine to "Chair", theirs to "Treasurer"))
                .expect(200)
            val scoped = seedUser("signatory-branch")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                own,
                scoped,
                MemberPermissions.CAPTURE,
            )
            val scopedToken = token(tenant.id, scoped)

            val seen =
                signatories(scopedToken, group)
                    .required("signatories")
                    .associateBy { it.text("member_id") }
            val near = assertNotNull(seen["$mine"])
            val far = assertNotNull(seen["$theirs"])
            assertEquals("1", near.text("member_number"))
            assertFalse(near.required("display_name").isNull)
            assertTrue(far.required("member_number").isNull)
            assertTrue(far.required("display_name").isNull)
            assertEquals("ACTIVE", far.text("status"))

            read(scopedToken, "${ApiPaths.MEMBERS}/$hidden/signatories").expect(403)
            replace(scopedToken, hidden, body(0, mine to "Chair")).expect(403)
            assertEquals(0, rows(hidden).size)
        }

        @Test
        fun `amending a group and replacing its identifiers keep the mandate rule`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "GROUP")
            val group = captureId(tenant.maker, entity(branch, "GROUP"))
            replace(tenant.maker, group, body(0, rule = "ANY_TWO")).expect(200)

            amend(
                tenant.maker,
                group,
                "",
                """{"row_version":1,"home_branch_id":"$branch","name":"Umoja Group"}""",
            ).expect(200)
            assertEquals("ANY_TWO", signatories(tenant.maker, group).text("mandate_rule"))

            amend(
                tenant.maker,
                group,
                "/identifiers",
                """{"row_version":2,"identifiers":[
                    {"identifier_type":"REGISTRATION_NUMBER","value":"CS-12345"}]}""",
            ).expect(200)
            val read = signatories(tenant.maker, group)
            assertEquals("ANY_TWO", read.text("mandate_rule"))
            assertEquals("3", read.text("row_version"))
        }

        @Test
        fun `a joint member needs two active holders, and one who leaves is flagged`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "JOINT", "GROUP")
            val first = captureId(tenant.maker, Form(branch).capture())
            val second = captureId(tenant.maker, Form(branch).capture())
            val joint = captureId(tenant.maker, entity(branch, "JOINT"))
            val group = captureId(tenant.maker, entity(branch, "GROUP"))

            assertEquals("member.mandate_rule_missing", refusal(tenant, joint))
            replace(tenant.maker, joint, body(0, first to "Holder")).expect(200)
            replace(tenant.maker, group, body(0, first to "Chair")).expect(200)
            assertEquals("member.signatory_not_active", refusal(tenant, joint))
            activate(first, "1")
            assertEquals("member.signatories_insufficient", refusal(tenant, joint))
            replace(tenant.maker, joint, body(1, first to "Holder", second to "Holder"))
                .expect(200)
            assertEquals("member.signatory_not_active", refusal(tenant, joint))
            activate(second, "2")
            // No registration or tax number is asked of a joint member.
            assertEquals(null, refusal(tenant, joint))
            // No pack version states the entity identifiers yet, so a group fails closed.
            assertEquals("regulatory.parameter_missing", refusal(tenant, group))
            assertTrue(assertNotNull(mandates.of(tenant.id, joint)).satisfied)

            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "EXITED")
                .set(MEMBER.EXITED_ON, LocalDate.parse("2027-06-01"))
                .where(MEMBER.ID.eq(first))
                .execute()

            listOf(joint to false, group to false).forEach { (member, satisfied) ->
                val read = signatories(tenant.maker, member)
                assertEquals(satisfied.toString(), read.text("mandate_satisfied"))
                val left =
                    read.required("signatories").first { it.text("member_id") == "$first" }
                assertEquals("EXITED", left.text("status"))
                assertEquals("false", left.text("counts_towards_mandate"))
            }
            assertEquals("member.signatory_not_active", refusal(tenant, joint))
            val mandate = assertNotNull(mandates.of(tenant.id, joint))
            assertEquals(setOf(second), mandate.signatoryMemberIds)
            assertFalse(mandate.satisfied)

            val standing =
                read(tenant.maker, "${ApiPaths.MEMBERS}/$joint/standing").expect(200)
            assertEquals(
                listOf("NOT_ACTIVE", "SIGNATORIES_INSUFFICIENT"),
                standing.required("restrictions").toList().map { it.asString() },
            )
            val summary = standing.required("mandate")
            assertEquals("2", summary.text("required_signatories"))
            assertEquals("1", summary.text("counted_signatories"))
            assertEquals("false", summary.text("mandate_satisfied"))
            val held = transactions.execute { standings.lockForAct(tenant.id, joint) }
            assertEquals(setOf(second), assertNotNull(held?.mandate).signatoryMemberIds)

            assertEquals(null, mandates.of(tenant.id, second))
            assertEquals(null, mandates.of(uuidV7(), joint))
        }

        @Test
        fun `a person's record lists whom they sign for, with the role, a page at a time`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "GROUP")
            val person = captureId(tenant.maker, Form(branch).capture())
            val other = captureId(tenant.maker, Form(branch).capture())
            val alpha = captureId(tenant.maker, entity(branch, "GROUP", "Alpha Group"))
            val beta = captureId(tenant.maker, entity(branch, "GROUP", "beta Group"))
            replace(tenant.maker, beta, body(0, person to "Treasurer")).expect(200)
            replace(
                tenant.maker,
                alpha,
                body(0, person to "Chair", other to "Secretary", rule = "ANY_TWO"),
            ).expect(200)

            val page = mandates(tenant.maker, person)
            assertEquals("2", page.required("page").text("total_items"))
            val first = page.required("items").get(0)
            assertEquals("$alpha", first.text("member_id"))
            assertEquals("Alpha Group", first.text("display_name"))
            assertEquals("GROUP", first.text("member_type"))
            assertEquals("DRAFT", first.text("status"))
            assertEquals("ANY_TWO", first.text("mandate_rule"))
            assertEquals("Chair", first.text("role"))
            assertEquals("$beta", page.required("items").get(1).text("member_id"))
            val second = mandates(tenant.maker, person, "?page=1&size=1")
            assertEquals("Treasurer", second.required("items").get(0).text("role"))
            read(tenant.maker, "${ApiPaths.MEMBERS}/$person/mandates?size=101").expect(400)

            // A removed signatory no longer signs; a suspended one is still recorded.
            replace(tenant.maker, beta, body(1)).expect(200)
            activate(person, "1")
            status(person, "SUSPENDED")
            val after = mandates(tenant.maker, person).required("items")
            assertEquals(1, after.size())
            assertEquals("$alpha", after.get(0).text("member_id"))
            assertEquals(0, mandates(tenant.maker, alpha).required("items").size())
        }

        @Test
        fun `a branch-scoped reader is listed only the members of branches they view`() {
            val tenant = tenant()
            val own = branch(tenant.id)
            val elsewhere = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "GROUP")
            val person = captureId(tenant.maker, Form(own).capture())
            val stranger = captureId(tenant.maker, Form(elsewhere).capture())
            val near = captureId(tenant.maker, entity(own, "GROUP", "Near"))
            val far = captureId(tenant.maker, entity(elsewhere, "GROUP", "Far"))
            listOf(near, far).forEach {
                replace(tenant.maker, it, body(0, person to "Chair")).expect(200)
            }
            val scoped = seedUser("mandate-branch")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                own,
                scoped,
                MemberPermissions.VIEW,
            )
            val reader = token(tenant.id, scoped)

            val seen = mandates(reader, person)
            assertEquals("1", seen.required("page").text("total_items"))
            assertEquals("$near", seen.required("items").get(0).text("member_id"))
            assertEquals(2, mandates(tenant.maker, person).required("items").size())

            fun refused(member: UUID) =
                read(reader, "${ApiPaths.MEMBERS}/$member/mandates")
                    .expect(403)
                    .let { it.text("code") to it.text("detail") }
            assertEquals(refused(uuidV7()), refused(stranger))
            read(tenant.maker, "${ApiPaths.MEMBERS}/${uuidV7()}/mandates").expect(404)
            val outsider = token(tenant.id, seedUser("mandate-outsider"))
            read(outsider, "${ApiPaths.MEMBERS}/$person/mandates").expect(403)
        }

        @Test
        fun `a standing taken for an act holds off a change to a signatory`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            admit(tenant, "INDIVIDUAL", "JOINT")
            val first = captureId(tenant.maker, Form(branch).capture())
            val second = captureId(tenant.maker, Form(branch).capture())
            val joint = captureId(tenant.maker, entity(branch, "JOINT"))
            replace(tenant.maker, joint, body(0, first to "Holder", second to "Holder"))
                .expect(200)
            activate(first, "1")
            activate(second, "2")

            val held =
                assertHeldUntilCommit(
                    transactions,
                    dsl,
                    "member",
                    act = { standings.lockForAct(tenant.id, joint) },
                    write = { status(second, "SUSPENDED") },
                )

            assertEquals(true, assertNotNull(held?.mandate).satisfied)
            assertEquals(false, standings.of(tenant.id, joint)?.mandate?.satisfied)
        }

        /** The refusal is audited `DENIED`, and no role reaches the audit or change log. */
        private fun assertTrailWithoutRoles(organisation: UUID) {
            assertEquals(
                listOf("member.signatories_replace"),
                dsl
                    .select(AUDIT_EVENT.ACTION)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .fetch(AUDIT_EVENT.ACTION),
            )

            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
                    .fetch()
                    .formatJSON()
            val changes =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisation))
                    .fetch()
                    .formatJSON()
            assertTrue("member.signatories_replace" in audit && "signatoryCount" in audit)
            assertTrue("member_signatory" in changes)
            assertFalse("Secretchair" in audit || "Secretchair" in changes)
        }

        private fun status(
            member: UUID,
            status: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, status)
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun amend(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            path: String,
            content: String,
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.MEMBERS}/$member$path") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        /** The refusal code of a completeness check on today's business date, or null. */
        private fun refusal(
            tenant: Tenant,
            member: UUID,
            admission: Boolean = false,
        ): String? =
            try {
                transactions.execute {
                    TenantDataScope.within(tenant.id) {
                        val locked = checkNotNull(members.lock(tenant.id, member, null))
                        val today = checkNotNull(businessDates.currentBusinessDate(tenant.id))
                        if (admission) {
                            completeness.requireForAdmission(locked, today)
                            null
                        } else {
                            submissionProblems(locked, today).firstOrNull()?.requirement?.code
                        }
                    }
                }
            } catch (refused: ApplicationException) {
                refused.code
            }

        /** What submission asks of the signatories, in its order. */
        private fun submissionProblems(
            member: MemberRecord,
            today: LocalDate,
        ) = typeProblems(member, today) +
            completeness.signatoryProblems(member, lock = true) +
            completeness.entityIdentifierProblems(member) {
                policy.forTenant(member.organisationId, today).identity.entityRequiredIdentifiers()
            }

        private fun typeProblems(
            member: MemberRecord,
            today: LocalDate,
        ) = completeness.typeProblems(
            member,
            societyPolicy.forTenant(member.organisationId, today),
        )

        /** Approved by-laws admitting [types] from today. */
        private fun admit(
            tenant: Tenant,
            vararg types: String,
        ) {
            val proposer = seedUser("bylaw-proposer")
            val checker = seedUser("bylaw-checker")
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                proposer,
                MemberPermissions.BYLAW_PROPOSE,
            )
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                checker,
                MemberPermissions.BYLAW_APPROVE,
            )
            withRequestContext {
                TenantDataScope.within(tenant.id) {
                    val version =
                        bylaws.propose(
                            ProposeBylawCommand(
                                actor = MemberActor(proposer, tenant.id),
                                effectiveFrom =
                                    checkNotNull(businessDates.currentBusinessDate(tenant.id)),
                                parameters =
                                    listOf(
                                        BylawParameterInput(
                                            "entrance_fee",
                                            mapOf("amount" to "0", "currency" to "TZS"),
                                        ),
                                        BylawParameterInput("exit_notice_days", 60),
                                        BylawParameterInput("dormancy_months", 12),
                                        BylawParameterInput(
                                            "allowed_member_types",
                                            types.toList(),
                                        ),
                                        BylawParameterInput(
                                            "minimum_share_capital",
                                            mapOf("amount" to "0", "currency" to "TZS"),
                                        ),
                                    ),
                            ),
                        )
                    bylaws.approve(MemberActor(checker, tenant.id), version.id)
                }
            }
        }

        /** An active member, as admission will make one. */
        private fun activate(
            member: UUID,
            number: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "ACTIVE")
                .set(MEMBER.MEMBER_NUMBER, number)
                .set(MEMBER.ADMITTED_ON, LocalDate.parse("2027-01-04"))
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun entity(
            branch: UUID,
            type: String,
            name: String = "Umoja Traders",
        ) = """{"member_type":"$type","home_branch_id":"$branch","name":"$name"}"""

        private fun body(
            rowVersion: Long,
            vararg signatories: Pair<UUID, String>,
            rule: String = "ANY_ONE",
        ): String {
            val stated =
                signatories.joinToString(",") { (member, role) ->
                    """{"member_id":"$member","role":"$role"}"""
                }
            return """{"row_version":$rowVersion,"mandate_rule":"$rule","signatories":[$stated]}"""
        }

        private fun replace(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            content: String,
        ): ResultActionsDsl =
            mockMvc.put("${ApiPaths.MEMBERS}/$member/signatories") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                this.content = content
                with(authentication(token))
            }

        private fun read(
            token: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(token)) }

        private fun signatories(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
        ): JsonNode = read(token, "${ApiPaths.MEMBERS}/$member/signatories").expect(200)

        private fun mandates(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            query: String = "",
        ): JsonNode = read(token, "${ApiPaths.MEMBERS}/$member/mandates$query").expect(200)

        private fun rows(member: UUID) =
            dsl.selectFrom(MEMBER_SIGNATORY).where(MEMBER_SIGNATORY.MEMBER_ID.eq(member)).fetch()
    }

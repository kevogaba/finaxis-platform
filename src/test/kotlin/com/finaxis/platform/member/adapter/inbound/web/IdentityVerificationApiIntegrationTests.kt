package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.IDENTITY_VERIFICATION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.adapter.outbound.verification.ManualIdentityVerification
import com.finaxis.platform.member.application.IdentitySources
import com.finaxis.platform.member.application.IdentityVerificationLock
import com.finaxis.platform.member.application.IdentityVerificationRecorder
import com.finaxis.platform.member.application.IdentityVerificationService
import com.finaxis.platform.member.application.MemberIdentifierRules
import com.finaxis.platform.member.application.MemberIdentifierStore
import com.finaxis.platform.member.application.VerifyIdentifierCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Full-stack proof of the identity checks (#538, ADR 0062 D8): a second person types the number
 * from the document, a mismatch never verifies, and no answer or permanent record holds it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class IdentityVerificationApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired
        private lateinit var context: ApplicationContext

        @Test
        fun `a second person verifies an identifier by typing its number`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)

            val written =
                verify(verifier, application, Check("VERIFIED", 1, "1990-0131 ab")).expect(201)
            assertEquals(setOf("id", "status", "row_version"), written.fields())
            assertEquals("2", written.text("row_version"))
            assertEquals("VERIFIED", statusOf(application.identifier))

            val page = history(verifier, application).expect(200)
            val item = page.required("items").single()
            assertEquals("MANUAL", item.text("source"))
            assertEquals("VERIFIED", item.text("outcome"))
            assertEquals("NATIONAL_ID_CARD", item.text("document_seen"))
            assertEquals(listOf(verifier.principal.userId), item.people())
            assertFalse(page.toString().contains("19900131AB"))
            val records =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(application.tenant.id))
                    .fetch()
                    .toString() +
                    dsl
                        .selectFrom(CONFIGURATION_CHANGE)
                        .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(application.tenant.id))
                        .fetch()
                        .toString()
            assertFalse(records.contains("19900131"))
        }

        @Test
        fun `a mismatch refuses VERIFIED and NOT_VERIFIED stays possible`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)

            val refused =
                verify(verifier, application, Check("VERIFIED", 1, "19900131ZZ")).expect(422)
            assertEquals("member.identifier_mismatch", refused.text("code"))
            assertFalse(refused.toString().contains("19900131"))
            assertEquals(
                "member.document_number_required",
                verify(verifier, application, Check("VERIFIED", 1, null)).expect(422).text("code"),
            )
            assertEquals("UNVERIFIED", statusOf(application.identifier))
            assertEquals(listOf("member.identifier_mismatch"), denials(application))

            verify(verifier, application, Check("NOT_VERIFIED", 1, null)).expect(201)
            assertEquals("FAILED", statusOf(application.identifier))
        }

        @Test
        fun `a mismatch's denial names the identifier, never the number`() {
            val application = submitted()

            verify(verifier(application.tenant.id), application, Check("VERIFIED", 1, "19900131ZZ"))
                .expect(422)

            val facts = facts(application, "DENIED").single()
            assertEquals(application.identifier.toString(), facts.text("identifierId"))
            assertEquals("NATIONAL_ID", facts.text("identifierType"))
            assertFalse(facts.toString().contains("19900131"))
        }

        @Test
        fun `the captor and the submitter cannot verify, and only a submitted member is checked`() {
            // Granted before the captor's first request: effective permissions are cached.
            val application =
                submitted { tenant ->
                    fixture.grantTenantPermissionsWithViews(
                        tenant.id,
                        tenant.maker.principal.userId,
                        MemberPermissions.IDENTITY_VERIFY,
                    )
                }
            val tenant = application.tenant
            val captor = tenant.maker.principal.userId
            fixture.grantTenantPermissionsWithViews(
                tenant.id,
                application.submitter,
                MemberPermissions.IDENTITY_VERIFY,
            )

            listOf(captor, application.submitter).forEach {
                val refused =
                    verify(checker(tenant.id, it), application, Check("NOT_VERIFIED", 1, null))
                        .expect(403)
                assertEquals("member.verifier_is_maker", refused.text("code"))
            }
            assertEquals(List(2) { "member.verifier_is_maker" }, denials(application))

            setStatus(application.member, "DRAFT", null)
            val verifier = verifier(tenant.id)
            assertEquals(
                "member.not_submitted",
                verify(
                    verifier,
                    application,
                    Check("NOT_VERIFIED", 1, null),
                ).expect(409).text("code"),
            )
        }

        @Test
        fun `only the matching document records a check`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)

            listOf("VERIFIED", "NOT_VERIFIED").forEach { outcome ->
                // A wrong number too: the document is refused before the number is compared.
                val refused =
                    verify(
                        verifier,
                        application,
                        Check(outcome, 1, "19900131ZZ", "TAX_CERTIFICATE"),
                    ).expect(422)
                assertEquals("member.document_not_matching", refused.text("code"))
            }
            assertEquals("UNVERIFIED", statusOf(application.identifier))
            assertEquals(emptyList(), denials(application))
        }

        @Test
        fun `a registration number takes a registration certificate only`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)
            // Only an individual can be captured yet (#541), so the owner re-types the identifier.
            context
                .getBean<IsolatedPostgresDatabase>()
                .ownerDsl
                .update(MEMBER_IDENTIFIER)
                .set(MEMBER_IDENTIFIER.IDENTIFIER_TYPE, "REGISTRATION_NUMBER")
                .where(MEMBER_IDENTIFIER.ID.eq(application.identifier))
                .execute()

            val refused =
                verify(verifier, application, Check("NOT_VERIFIED", 1, null)).expect(422)
            assertEquals("member.document_not_matching", refused.text("code"))
            val certificate = Check("NOT_VERIFIED", 1, null, "REGISTRATION_CERTIFICATE")
            verify(verifier, application, certificate).expect(201)
        }

        @Test
        fun `a submitter known only to the transition log cannot verify`() {
            val application = submitted()
            fixture.grantTenantPermissionsWithViews(
                application.tenant.id,
                application.submitter,
                MemberPermissions.IDENTITY_VERIFY,
            )
            setStatus(application.member, "SUBMITTED", seedUser("member-resubmitter"))

            val refused =
                verify(
                    checker(application.tenant.id, application.submitter),
                    application,
                    Check("NOT_VERIFIED", 1, null),
                ).expect(403)
            assertEquals("member.verifier_is_maker", refused.text("code"))
        }

        @Test
        fun `a branch verifier checks at the home branch only`() {
            val application = submitted()
            val tenant = application.tenant
            val home =
                dsl.fetchValue(MEMBER.HOME_BRANCH_ID, MEMBER.ID.eq(application.member))!!
            val local = seedUser("member-branch-verifier")
            val remote = seedUser("member-other-verifier")
            listOf(local to home, remote to branch(tenant.id)).forEach { (user, at) ->
                fixture.grantBranchPermissionsWithViews(
                    tenant.id,
                    at,
                    user,
                    MemberPermissions.IDENTITY_VERIFY,
                )
            }

            val elsewhere =
                verify(checker(tenant.id, remote), application, Check("NOT_VERIFIED", 1, null))
                    .expect(403)
            val unknown =
                verify(
                    checker(tenant.id, local),
                    application.copy(member = uuidV7()),
                    Check("NOT_VERIFIED", 1, null),
                ).expect(403)
            listOf(elsewhere, unknown).forEach {
                assertFalse(it.toString().contains("Missing permission"))
            }
            assertEquals(elsewhere.text("detail"), unknown.text("detail"))

            verify(
                checker(tenant.id, local),
                application,
                Check("NOT_VERIFIED", 1, null),
            ).expect(201)
        }

        @Test
        fun `a replayed check appends one evidence row`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)
            val key = uuidV7()

            val first =
                verify(
                    verifier,
                    application,
                    Check("VERIFIED", 1, "19900131AB", key = key),
                ).expect(201)
            val replay =
                verify(
                    verifier,
                    application,
                    Check("VERIFIED", 1, "19900131AB", key = key),
                ).expect(201)

            assertEquals(first, replay)
            assertEquals(
                1,
                dsl.fetchCount(
                    IDENTITY_VERIFICATION,
                    IDENTITY_VERIFICATION.MEMBER_IDENTIFIER_ID.eq(application.identifier),
                ),
            )
        }

        @Test
        fun `a check is audited and its state change is logged`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)

            verify(verifier, application, Check("VERIFIED", 1, "19900131AB")).expect(201)

            val facts = facts(application, "SUCCESS").single()
            assertEquals(application.identifier.toString(), facts.text("identifierId"))
            assertEquals("NATIONAL_ID", facts.text("identifierType"))
            assertEquals("MANUAL", facts.text("verificationSource"))
            assertEquals("VERIFIED", facts.text("verificationOutcome"))
            assertEquals("SUBMITTED", facts.text("status"))
            assertEquals(2, facts.required("rowVersion").asInt())
            val change =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(application.identifier))
                    .and(CONFIGURATION_CHANGE.COLUMN_AFFECTED.eq("verification_status"))
                    .fetchSingle()
            assertEquals("\"UNVERIFIED\"", change.oldValue!!.data())
            assertEquals("\"VERIFIED\"", change.newValue!!.data())
        }

        @Test
        fun `a superseded identifier keeps its history and is not verified again`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)
            verify(verifier, application, Check("VERIFIED", 1, "19900131AB")).expect(201)

            // Back to a draft, as a returned application is, and the author replaces the number.
            setStatus(application.member, "DRAFT", null)
            replaceIdentifiers(application.tenant, application.member, 2, "19900131CD")
            setStatus(application.member, "SUBMITTED", application.submitter)

            val items = history(verifier, application).expect(200).required("items")
            assertEquals("VERIFIED", items.single().text("outcome"))
            verify(verifier, application, Check("NOT_VERIFIED", 3, null)).expect(404)
        }

        @Test
        fun `a pack's source with no adapter is stored as MANUAL with the reason`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)
            verifyUnderPackNaming(IdentityVerificationSource.NIDA, application)

            val item = history(verifier, application).expect(200).required("items").single()
            assertEquals("MANUAL", item.text("source"))
            assertEquals("SOURCE_NOT_CONFIGURED", item.text("fallback_reason"))
        }

        @Test
        fun `phone numbers, stale versions, unknown identifiers and missing grants are refused`() {
            val application = submitted()
            val verifier = verifier(application.tenant.id)
            val phone = application.copy(identifier = identifierId(application.member, "PHONE"))

            assertEquals(
                "member.identifier_not_verifiable",
                verify(verifier, phone, Check("NOT_VERIFIED", 1, null)).expect(422).text("code"),
            )
            assertEquals(
                "member.stale",
                verify(
                    verifier,
                    application,
                    Check("NOT_VERIFIED", 0, null),
                ).expect(409).text("code"),
            )
            val unknown = application.copy(identifier = uuidV7())
            verify(verifier, unknown, Check("NOT_VERIFIED", 1, null)).expect(404)
            history(verifier, unknown).expect(404)
            val viewer = token(application.tenant.id, seedUser("member-viewer"))
            verify(viewer, application, Check("NOT_VERIFIED", 1, null)).expect(403)
        }

        /**
         * One check through the real service and stores, except that the tenant's pack names
         * [source]: no published pack names a live one.
         */
        private fun verifyUnderPackNaming(
            source: IdentityVerificationSource,
            application: Application,
        ) {
            val snapshot =
                PolicySnapshot(
                    uuidV7(),
                    uuidV7(),
                    1,
                    LocalDate.of(2027, 1, 4),
                    mapOf(RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE to source),
                )
            val policy =
                object : RegulatoryPolicy {
                    override fun forTenant(
                        organisationId: UUID,
                        businessDate: LocalDate,
                    ) = snapshot

                    override fun forPack(
                        packCode: String,
                        date: LocalDate,
                    ) = snapshot
                }
            val service =
                IdentityVerificationService(
                    context.getBean<MemberPermissionGuard>(),
                    context.getBean<IdentityVerificationLock>(),
                    context.getBean<MemberIdentifierStore>(),
                    context.getBean<MemberIdentifierRules>(),
                    IdentitySources(
                        listOf(context.getBean<ManualIdentityVerification>()),
                        context.getBean<MemberBusinessDateLookup>(),
                        policy,
                    ),
                    context.getBean<IdentityVerificationRecorder>(),
                )
            val checker = seedUser("member-verifier")
            fixture.grantTenantPermissionsWithViews(
                application.tenant.id,
                checker,
                MemberPermissions.IDENTITY_VERIFY,
            )
            val command =
                VerifyIdentifierCommand(
                    MemberActor(checker, application.tenant.id),
                    application.member,
                    application.identifier,
                    1,
                    VerificationOutcome.NOT_VERIFIED,
                    DocumentSeen.NATIONAL_ID_CARD,
                    null,
                )
            val transaction = TransactionTemplate(context.getBean<PlatformTransactionManager>())
            // No request here, so the tenant's data scope is opened for the encrypted columns.
            TenantDataScope.within(application.tenant.id) {
                transaction.executeWithoutResult { service.verify(command) }
            }
        }

        private data class Application(
            val tenant: Tenant,
            val member: UUID,
            val identifier: UUID,
            val submitter: UUID,
        )

        /**
         * A captured member with a national ID and a phone, marked submitted by another person:
         * nothing submits an application yet (#543).
         */
        private fun submitted(beforeCapture: (Tenant) -> Unit = {}): Application {
            val tenant = tenant()
            beforeCapture(tenant)
            val member = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            replaceIdentifiers(tenant, member, 0, "19900131AB")
            val submitter = seedUser("member-submitter")
            setStatus(member, "SUBMITTED", submitter)
            val now = OffsetDateTime.now()
            dsl
                .insertInto(MEMBER_TRANSITION_LOG)
                .set(MEMBER_TRANSITION_LOG.ORGANISATION_ID, tenant.id)
                .set(MEMBER_TRANSITION_LOG.ENTITY_ID, member)
                .set(MEMBER_TRANSITION_LOG.TRANSITION_NAME, "SUBMIT")
                .set(MEMBER_TRANSITION_LOG.STATUS_FROM, "DRAFT")
                .set(MEMBER_TRANSITION_LOG.STATUS_TO, "SUBMITTED")
                .set(MEMBER_TRANSITION_LOG.CREATED_AT, now)
                .set(MEMBER_TRANSITION_LOG.CREATED_BY, submitter)
                .set(MEMBER_TRANSITION_LOG.UPDATED_AT, now)
                .set(MEMBER_TRANSITION_LOG.UPDATED_BY, submitter)
                .execute()
            return Application(
                tenant,
                member,
                identifierId(member, "NATIONAL_ID"),
                submitter,
            )
        }

        private fun replaceIdentifiers(
            tenant: Tenant,
            member: UUID,
            rowVersion: Long,
            nationalId: String,
        ) {
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/identifiers") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":$rowVersion,"identifiers":[
                        {"identifier_type":"NATIONAL_ID","value":"$nationalId"},
                        {"identifier_type":"PHONE","value":"+255712000111"}]}"""
                    with(authentication(tenant.maker))
                }.andExpect { status { isOk() } }
        }

        private fun setStatus(
            member: UUID,
            status: String,
            submitter: UUID?,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, status)
                .set(MEMBER.SUBMITTED_BY, submitter)
                .set(MEMBER.SUBMITTED_AT, submitter?.let { OffsetDateTime.now() })
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun identifierId(
            member: UUID,
            type: String,
        ): UUID =
            dsl.fetchValue(
                MEMBER_IDENTIFIER.ID,
                MEMBER_IDENTIFIER.MEMBER_ID
                    .eq(member)
                    .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq(type)),
            )!!

        private fun statusOf(identifier: UUID): String =
            dsl.fetchValue(
                MEMBER_IDENTIFIER.VERIFICATION_STATUS,
                MEMBER_IDENTIFIER.ID.eq(identifier),
            )!!

        private fun denials(application: Application): List<String> =
            facts(application, "DENIED").map { it.text("refusalCode") }

        private fun facts(
            application: Application,
            outcome: String,
        ): List<JsonNode> =
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(application.tenant.id))
                .and(AUDIT_EVENT.ACTION.eq("member.identifier_verify"))
                .and(AUDIT_EVENT.OUTCOME.eq(outcome))
                .fetch { apiJsonCodec.mapper.readTree(it.value1()!!.data()) }

        private fun verifier(organisation: UUID): AppPrincipalAuthenticationToken {
            val user = seedUser("member-verifier")
            fixture.grantTenantPermissionsWithViews(
                organisation,
                user,
                MemberPermissions.IDENTITY_VERIFY,
            )
            return checker(organisation, user)
        }

        private fun checker(
            organisation: UUID,
            user: UUID,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = organisation,
                membershipId = uuidV7(),
                email = "$user@members.test",
                fullName = "Member verifier",
                permissions = setOf(MemberPermissions.IDENTITY_VERIFY, MemberPermissions.VIEW),
            ),
        )

        private fun path(application: Application) =
            "${ApiPaths.MEMBERS}/${application.member}/identifiers/" +
                "${application.identifier}/verifications"

        /** What one check states; each request has its own key unless one is given. */
        private data class Check(
            val outcome: String,
            val rowVersion: Long,
            val number: String?,
            val document: String = "NATIONAL_ID_CARD",
            val key: UUID = uuidV7(),
        )

        private fun verify(
            token: AppPrincipalAuthenticationToken,
            application: Application,
            check: Check,
        ): ResultActionsDsl =
            mockMvc.post(path(application)) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, check.key.toString())
                contentType = MediaType.APPLICATION_JSON
                val typed = check.number?.let { ""","document_number":"$it"""" }.orEmpty()
                content =
                    """{"row_version":${check.rowVersion},"outcome":"${check.outcome}",
                    "document_seen":"${check.document}"$typed}"""
                with(authentication(token))
            }

        private fun history(
            token: AppPrincipalAuthenticationToken,
            application: Application,
        ): ResultActionsDsl = mockMvc.get(path(application)) { with(authentication(token)) }
    }

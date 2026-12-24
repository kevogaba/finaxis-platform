package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.member.StandingReason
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
import org.springframework.test.web.servlet.put
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Full-stack proof of a member's standing (#546, ADR 0062 D10): the route is target-aware, an
 * identifier that expired before the business date shows at once, and the standing taken for an
 * act holds off a status change until the act commits.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberStandingApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var standings: MemberStandings

        @Autowired private lateinit var businessDates: MemberBusinessDateLookup

        @Autowired private lateinit var transactions: TransactionTemplate

        @Test
        fun `the standing shows the status and an identifier expiring under the business date`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val member = captureId(tenant.maker, Form(branch).capture())
            val today = checkNotNull(businessDates.currentBusinessDate(tenant.id))

            val applicant = standing(tenant.maker, member).expect(200)
            assertEquals("NOT_ADMITTED", applicant.text("status"))
            assertEquals("true", applicant.text("kyc_current"))
            assertEquals(
                listOf("NOT_ACTIVE"),
                applicant.required("restrictions").toList().map { it.asString() },
            )
            assertEquals(true, applicant.required("kyc_due_on").isNull)
            assertEquals(true, applicant.required("mandate").isNull)

            identifier(tenant.maker, member, 0, today)
            activate(member)
            val current = standing(tenant.maker, member).expect(200)
            assertEquals("ACTIVE", current.text("status"))
            assertEquals("true", current.text("kyc_current"))
            assertEquals(0, current.required("restrictions").size())

            identifier(tenant.maker, member, 1, today.minusDays(1), expect = 409)
            redraft(member)
            identifier(tenant.maker, member, 1, today.minusDays(1))
            activate(member)
            val expired = standing(tenant.maker, member).expect(200)
            assertEquals("false", expired.text("kyc_current"))
            assertEquals(
                listOf("KYC_EXPIRED"),
                expired.required("restrictions").toList().map { it.asString() },
            )
        }

        @Test
        fun `only a viewer of the home branch sees a standing, and unknown ids answer alike`() {
            val tenant = tenant()
            val own = branch(tenant.id)
            val elsewhere = branch(tenant.id)
            val member = captureId(tenant.maker, Form(own).capture())
            val scoped = seedUser("standing-branch")
            fixture.grantBranchPermissionsWithViews(
                tenant.id,
                elsewhere,
                scoped,
                MemberPermissions.CAPTURE,
            )
            val scopedToken = token(tenant.id, scoped)

            standing(scopedToken, member).expect(403)
            standing(scopedToken, uuidV7()).expect(403)
            standing(tenant.maker, uuidV7()).expect(404)
            val stranger = seedUser("standing-none")
            standing(token(tenant.id, stranger, emptySet()), member).expect(403)
            val other = tenant()
            standing(other.maker, member).expect(404)
            assertNull(standings.of(other.id, member))
            assertNull(standings.of(tenant.id, uuidV7()))
        }

        @Test
        fun `a standing taken for an act holds the business date until it commits`() {
            val tenant = tenant()
            val member = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val today = checkNotNull(businessDates.currentBusinessDate(tenant.id))

            assertHeldUntilCommit(
                transactions,
                dsl,
                "business_date",
                act = { standings.lockForAct(tenant.id, member) },
                write = { moveDate(tenant.id, today.plusDays(1)) },
            )

            assertEquals(today.plusDays(1), businessDates.currentBusinessDate(tenant.id))
        }

        @Test
        fun `a standing taken for an act holds off a status change until it commits`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val member = captureId(tenant.maker, Form(branch).capture())
            activate(member)

            assertFailsWith<IllegalTransactionStateException> {
                standings.lockForAct(tenant.id, member)
            }

            val seen =
                assertHeldUntilCommit(
                    transactions,
                    dsl,
                    "member",
                    act = { standings.lockForAct(tenant.id, member) },
                    write = { status(member, "SUSPENDED") },
                )

            assertEquals(MemberStandingStatus.ACTIVE, assertNotNull(seen).status)
            assertEquals(
                setOf(StandingReason.NOT_ACTIVE, StandingReason.SUSPENDED),
                standings.of(tenant.id, member)?.restrictions,
            )
        }

        private fun standing(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}/$member/standing") { with(authentication(token)) }

        private fun identifier(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            rowVersion: Long,
            expiresOn: LocalDate,
            expect: Int = 200,
        ) {
            val date = expiresOn.format(DateTimeFormatter.ofPattern("dd-MM-yyyy"))
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/identifiers") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":$rowVersion,"identifiers":[{"identifier_type":
                            "PASSPORT","value":"AB1234567","expires_on":"$date"}]}"""
                    with(authentication(token))
                }.expect(expect)
        }

        private fun activate(member: UUID) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "ACTIVE")
                .set(MEMBER.MEMBER_NUMBER, "S-$member")
                .set(MEMBER.ADMITTED_ON, LocalDate.parse("2027-01-04"))
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun moveDate(
            organisationId: UUID,
            date: LocalDate,
        ) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .execute()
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

        /** Takes an activated member back to the draft its author may edit. */
        private fun redraft(member: UUID) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "DRAFT")
                .set(MEMBER.MEMBER_NUMBER, null as String?)
                .set(MEMBER.ADMITTED_ON, null as LocalDate?)
                .where(MEMBER.ID.eq(member))
                .execute()
        }
    }

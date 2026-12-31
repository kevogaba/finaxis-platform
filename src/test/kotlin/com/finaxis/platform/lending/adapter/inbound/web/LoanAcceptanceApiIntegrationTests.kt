package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.LOAN_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.util.UUID
import kotlin.test.assertEquals

/** Full-stack proof of how a loan offer is accepted (#610, ADR 0069 N4): by a signed agreement. */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanAcceptanceApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.APPLICATION_CAPTURE))
        private val fixture = LoanPayoutFixture(context, dsl, database, api)

        @Test
        fun `a member accepts with the agreement they signed`() {
            val at = fixture.office()
            val id = fixture.offered(at).id
            val offer = application(id).offerDigest

            val answer = fixture.accept(at, id).expect(200)

            assertEquals("ACCEPTED", answer.text("status"))
            val row = application(id)
            assertEquals("SIGNED_AGREEMENT", row.acceptanceMethod)
            assertEquals(at.captor, row.acceptanceRecordedBy)
            // The offer stays the one that was made.
            assertEquals(offer, row.offerDigest)
            val agreement = dsl.fetchSingle(LOAN_DOCUMENT, LOAN_DOCUMENT.LOAN_APPLICATION_ID.eq(id))
            assertEquals("AGREEMENT", agreement.documentType)
            assertEquals(1, dsl.fetchCount(AUDIT_EVENT, audited(at)))

            fixture.accept(at, id).refused(409, "lending.application_wrong_state")
        }

        @Test
        fun `an offer is not accepted late, blindly or without an agreement`() {
            val at = fixture.office()
            val id = fixture.offered(at).id
            val version = fixture.reviews.version(id)

            fixture
                .accept(at, id, version = version - 1)
                .refused(409, "lending.application_stale")
            fixture.accept(at, id, content = "a letter".toByteArray()).expect(422)
            fixture.accept(at, id, content = ByteArray(0)).expect(422)
            // An individual signs alone, so nobody is named for them.
            val other =
                fixture.reviews.offices.lending
                    .member(at.tenant)
            fixture
                .accept(at, id, listOf(other))
                .refused(422, "lending.signatories_invalid")
            dsl
                .update(LOAN_APPLICATION)
                .set(LOAN_APPLICATION.OFFER_EXPIRES_ON, at.tenant.today.minusDays(1))
                .where(LOAN_APPLICATION.ID.eq(id))
                .execute()
            fixture.accept(at, id).refused(409, "lending.offer_expired")
            assertEquals("OFFERED", application(id).status)
        }

        @Test
        fun `a member who may take no loan any more accepts none`() {
            val at = fixture.office()
            val offered = fixture.offered(at)
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUSPENDED")
                .where(MEMBER.ID.eq(offered.member))
                .execute()

            fixture.accept(at, offered.id).refused(409, "lending.member_not_eligible")
        }

        @Test
        fun `a group accepts with as many of its signatories as its rule asks for`() {
            val at = fixture.office()
            val lending = fixture.reviews.offices.lending
            val signatories = List(3) { lending.member(at.tenant) }
            val id = fixture.offered(at, fixture.group(at, signatories)).id
            val stranger = lending.member(at.tenant)
            val foreign = lending.member(fixture.office().tenant)

            listOf(
                emptyList(),
                signatories.take(1),
                listOf(signatories[0], stranger),
                listOf(signatories[0], foreign),
            ).forEach {
                fixture.accept(at, id, it).refused(422, "lending.signatories_invalid")
            }
            fixture.accept(at, id, signatories.take(2)).expect(200)
            assertEquals(
                signatories.take(2).toSet<UUID?>(),
                application(id).signedByMemberIds.orEmpty().toSet(),
            )
        }

        @Test
        fun `whoever may not write applications down records no acceptance`() {
            val at = fixture.office()
            val id = fixture.offered(at).id
            val reader = fixture.reviews.officer(at, LendingPermissions.LOAN_APPRAISE)

            fixture.accept(at.copy(captor = reader), id).refused(403, "forbidden")
        }

        private fun application(id: UUID) =
            dsl.fetchSingle(LOAN_APPLICATION, LOAN_APPLICATION.ID.eq(id))

        private fun audited(at: Office) =
            AUDIT_EVENT.ORGANISATION_ID
                .eq(at.tenant.id)
                .and(AUDIT_EVENT.ACTION.eq(LendingAuditActions.OFFER_ACCEPT))
    }

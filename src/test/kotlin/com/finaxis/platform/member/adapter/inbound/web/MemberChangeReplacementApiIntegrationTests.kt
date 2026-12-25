package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.kyc.KycReviewSchedule
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/** A change supersedes only the documents its proposer named (#545c). */
class MemberChangeReplacementApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var schedule: KycReviewSchedule

        @Test
        fun `a KYC review clears once an approved change replaces the expired scan`() {
            val society = society(refreshMonths = 12)
            val case = admittedMember(society)
            val dated = documentChange(case)
            val expiring =
                attach(
                    case,
                    dated,
                    "ID_SCAN",
                    0,
                    Naming(listOf(currentDocument(case, "ID_SCAN")), "31-12-2045"),
                ).expect(201).documentId()
            approveChange(case.checker, case, dated, 1).expect(200)
            withRequestContext {
                schedule.openMissing(case.tenant, society.approver.principal.userId)
            }
            val review =
                checkNotNull(
                    dsl
                        .select(KYC_REVIEW.ID)
                        .from(KYC_REVIEW)
                        .where(KYC_REVIEW.MEMBER_ID.eq(case.member))
                        .fetchOne(KYC_REVIEW.ID),
                )
            val route = "${path(case)}/kyc-reviews/$review"
            businessDate(case, LocalDate.of(2046, 1, 1))
            send(case.maker, "$route/submit", json("row_version" to 0)).expect(422)

            val renewal = documentChange(case)
            attach(
                case,
                renewal,
                "ID_SCAN",
                0,
                Naming(listOf(expiring), "31-12-2060"),
            ).expect(201)
            approveChange(case.checker, case, renewal, 1).expect(200)

            send(case.maker, "$route/submit", json("row_version" to 0)).expect(200)
            send(case.checker, "$route/approve", json("row_version" to 1)).expect(200)
            assertEquals("true", standing(case))
        }

        @Test
        fun `a new passport scan leaves the national ID scan current`() {
            val case = admittedMember()
            val nationalIdScan = currentDocument(case, "ID_SCAN")
            val change = documentChange(case)

            val passport =
                attach(
                    case,
                    change,
                    "ID_SCAN",
                    0,
                    naming = Naming(expiresOn = "31-12-2050"),
                ).expect(201)

            val detail = get(case.checker, "${path(case)}/changes/$change").expect(200)
            assertEquals(
                0,
                detail
                    .required("documents")
                    .single()
                    .required("replaces")
                    .size(),
            )
            approveChange(case.checker, case, change, 1).expect(200)
            assertEquals("CURRENT", documentStatus(nationalIdScan))
            assertEquals("CURRENT", documentStatus(passport.documentId()))

            // An expired scan nobody named stays current, so KYC stays expired.
            businessDate(case, LocalDate.of(2051, 1, 1))
            val renewal = documentChange(case)
            val renewed =
                attach(
                    case,
                    renewal,
                    "ID_SCAN",
                    0,
                    naming = Naming(expiresOn = "31-12-2060"),
                ).expect(201)
            approveChange(case.checker, case, renewal, 1).expect(200)
            assertEquals("CURRENT", documentStatus(passport.documentId()))
            assertEquals("false", standing(case))

            val cleanUp = documentChange(case)
            attach(case, cleanUp, "ID_SCAN", 0, naming(passport.documentId())).expect(201)
            approveChange(case.checker, case, cleanUp, 1).expect(200)
            assertEquals("SUPERSEDED", documentStatus(passport.documentId()))
            assertEquals("CURRENT", documentStatus(renewed.documentId()))
            assertEquals("true", standing(case))
        }

        @Test
        fun `only the named document is superseded, and the approver is shown it`() {
            val case = admittedMember()
            val first = currentDocument(case, "ID_SCAN")
            val growth = documentChange(case)
            val kept = attach(case, growth, "ID_SCAN", 0).expect(201).documentId()
            approveChange(case.checker, case, growth, 1).expect(200)
            val change = documentChange(case)

            val added =
                attach(case, change, "ID_SCAN", 0, naming(first)).expect(201).documentId()

            val shown =
                get(case.checker, "${path(case)}/changes/$change")
                    .expect(200)
                    .required("documents")
                    .single()
                    .required("replaces")
                    .single()
            assertEquals(setOf("id", "document_type", "expires_on", "uploaded_at"), shown.fields())
            assertEquals(first.toString(), shown.text("id"))
            approveChange(case.checker, case, change, 1).expect(200)
            assertEquals("SUPERSEDED", documentStatus(first))
            assertEquals("CURRENT", documentStatus(kept))
            assertEquals("CURRENT", documentStatus(added))
        }

        @Test
        fun `a new photo replaces the current one without naming it`() {
            val case = admittedMember()
            val first = documentChange(case)
            val old = attach(case, first, "PHOTO", 0).expect(201).documentId()
            approveChange(case.checker, case, first, 1).expect(200)
            val second = documentChange(case)

            val new = attach(case, second, "PHOTO", 0).expect(201).documentId()

            val shown =
                get(case.checker, "${path(case)}/changes/$second")
                    .expect(200)
                    .required("documents")
                    .single()
                    .required("replaces")
                    .single()
            assertEquals(old.toString(), shown.text("id"))
            approveChange(case.checker, case, second, 1).expect(200)

            assertEquals("SUPERSEDED", documentStatus(old))
            assertEquals("CURRENT", documentStatus(new))
        }

        @Test
        fun `a file replaces only a current document of its member and type`() {
            val society = society()
            val case = admittedMember(society)
            val other = admittedMember(society, NEW_ID, NEW_PHONE)
            val elsewhere = currentDocument(admittedMember(), "ID_SCAN")
            val superseded = currentDocument(case, "ID_SCAN")
            val renewal = documentChange(case)
            attach(case, renewal, "ID_SCAN", 0, naming(superseded)).expect(201)
            approveChange(case.checker, case, renewal, 1).expect(200)
            val change = documentChange(case)
            val current = currentDocument(case, "ID_SCAN")
            val held = documentRows(case)

            listOf(
                "ID_SCAN" to uuidV7(),
                "ID_SCAN" to elsewhere,
                "ID_SCAN" to currentDocument(other, "ID_SCAN"),
                "SIGNED_FORM" to current,
                "ID_SCAN" to superseded,
            ).forEach { (type, named) ->
                assertEquals(
                    "member.document_replacement_invalid",
                    attach(case, change, type, 0, naming(named)).expect(422).text("code"),
                )
            }
            assertEquals(held, documentRows(case))
        }

        @Test
        fun `a named document that is no longer current refuses the approval as stale`() {
            val case = admittedMember()
            val named = currentDocument(case, "ID_SCAN")
            val change = documentChange(case)
            val added = attach(case, change, "ID_SCAN", 0, naming(named)).expect(201).documentId()
            dsl
                .update(MEMBER_DOCUMENT)
                .set(MEMBER_DOCUMENT.STATUS, "REMOVED")
                .where(MEMBER_DOCUMENT.ID.eq(named))
                .execute()

            assertEquals(
                "member.change_stale",
                approveChange(case.checker, case, change, 1).expect(409).text("code"),
            )
            assertEquals("PROPOSED", documentStatus(added))
            assertEquals("PENDING", revisionStatus(change))
        }

        @Test
        fun `the member never holds more current files of a type than the limit`() {
            val case = admittedMember()
            val first = currentDocument(case, "ID_SCAN")
            val growth = documentChange(case)
            var version = 0L
            val grown =
                List(4) {
                    val added = attach(case, growth, "ID_SCAN", version).expect(201)
                    version = added.required("row_version").asLong()
                    added.documentId()
                }
            approveChange(case.checker, case, growth, version).expect(200)
            val change = documentChange(case)

            assertEquals(
                "member.document_limit_reached",
                attach(case, change, "ID_SCAN", 0).expect(409).text("code"),
            )
            val two = attach(case, change, "ID_SCAN", 0, naming(first, grown[0])).expect(201)
            attach(case, change, "ID_SCAN", 1).expect(201)
            // Removing the file that made room leaves one too many for the approval.
            send(
                case.maker,
                "${path(case)}/changes/$change/documents/${two.documentId()}/remove",
                json("row_version" to 2),
            ).expect(200)

            assertEquals(
                "member.document_limit_reached",
                approveChange(case.checker, case, change, 3).expect(409).text("code"),
            )
            assertEquals("CURRENT", documentStatus(first))
        }

        private fun documentChange(case: Case): String = propose(case, "documents" to true)

        /** What an upload states beside the file. */
        private data class Naming(
            val replaces: List<UUID> = emptyList(),
            val expiresOn: String? = null,
        )

        private fun naming(vararg replaces: UUID) = Naming(replaces.toList())

        private fun attach(
            case: Case,
            change: String,
            type: String,
            rowVersion: Long,
            naming: Naming = Naming(),
        ): ResultActionsDsl {
            val query =
                "row_version=$rowVersion" +
                    naming.replaces.joinToString("") { "&replaces=$it" } +
                    naming.expiresOn?.let { "&expires_on=$it" }.orEmpty()
            return mockMvc.post("${path(case)}/changes/$change/documents/$type?$query") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                content = "%PDF-1.7 replacement".toByteArray()
                with(authentication(case.maker))
            }
        }

        private fun JsonNode.documentId(): UUID = UUID.fromString(text("document_id"))

        private fun documentRows(case: Case): Int =
            dsl.fetchCount(MEMBER_DOCUMENT, MEMBER_DOCUMENT.MEMBER_ID.eq(case.member))

        private fun standing(case: Case): String =
            get(case.checker, "${path(case)}/standing").expect(200).text("kyc_current")
    }

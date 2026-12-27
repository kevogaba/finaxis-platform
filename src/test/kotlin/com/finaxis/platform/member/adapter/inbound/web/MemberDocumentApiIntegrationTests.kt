package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.API_IDEMPOTENCY_RECORD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of a member's documents (#543, ADR 0062 D7): a draft's author adds, changes and
 * removes encrypted files; a scan is opened only with `member_document.view`, and each opening is
 * recorded.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberDocumentApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberPrivacyApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Test
        fun `each file type is stored encrypted, listed and read back with safe headers`() {
            val draft = draft()
            val files =
                listOf(
                    Triple("PHOTO", "image/jpeg", JPEG),
                    Triple("SIGNATURE", "image/png", PNG),
                    Triple("ID_SCAN", "application/pdf", PDF),
                )

            val ids =
                files.mapIndexed { version, (type, mediaType, bytes) ->
                    val added =
                        upload(draft, type, version.toLong(), File(bytes, mediaType)).expect(201)
                    assertEquals(
                        setOf("id", "status", "row_version", "document_id"),
                        added.fields(),
                    )
                    assertEquals(version + 1L, added.required("row_version").asLong())
                    UUID.fromString(added.text("document_id"))
                }

            val listed = list(draft).expect(200)
            assertEquals(3L, listed.required("row_version").asLong())
            val scan = listed.required("documents").toList().first()
            assertEquals("application/pdf", scan.text("content_type"))
            assertEquals(PDF.size.toLong(), scan.required("size_bytes").asLong())
            assertEquals(listOf(draft.tenant.maker.principal.userId), scan.people())
            assertEquals(
                listOf("ID_SCAN", "PHOTO", "SIGNATURE"),
                listed.required("documents").toList().map { it.text("document_type") },
            )
            val reader = viewer(draft, MemberPermissions.DOCUMENT_VIEW)
            files.zip(ids).forEach { (file, id) ->
                val response = content(draft, id, reader).andReturn().response
                assertEquals(200, response.status)
                assertContentEquals(file.third, response.contentAsByteArray)
                assertEquals(file.second, response.contentType)
                assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL))
                assertEquals("nosniff", response.getHeader("X-Content-Type-Options"))
                assertEquals("attachment", response.getHeader(HttpHeaders.CONTENT_DISPOSITION))
            }
            assertEquals(listOf("STORED", "STORED", "STORED"), objectStatuses(draft))
        }

        @Test
        fun `a file that breaks a rule is refused and nothing is recorded`() {
            val draft = draft()

            fun code(
                status: Int,
                result: ResultActionsDsl,
            ) = result.expect(status).text("code")

            assertEquals(
                "document_store.type_not_allowed",
                code(422, upload(draft, "ID_SCAN", 0, File(PDF, "image/gif"))),
            )
            assertEquals(
                "document_store.content_mismatch",
                code(422, upload(draft, "ID_SCAN", 0, File(PDF, "image/png"))),
            )
            assertEquals(
                "request_body_too_large",
                code(413, upload(draft, "ID_SCAN", 0, File(PDF.copyOf(MAXIMUM + 1)))),
            )
            assertEquals(
                "member.document_type_not_allowed",
                code(422, upload(draft, "DEATH_RECORD", 0, File(PDF))),
            )
            assertEquals("invalid_parameter", code(400, upload(draft, "SELFIE", 0, File(PDF))))
            assertEquals(
                "invalid_parameter",
                code(400, upload(draft, "ID_SCAN", 0, File(PDF, expiresOn = "2030-01-01"))),
            )
            assertEquals(
                "member.stale",
                code(409, upload(draft, "ID_SCAN", 7, File(PDF))),
            )
            assertEquals(emptyList(), objectStatuses(draft))
            assertEquals(0, documentRows(draft).size)
        }

        @Test
        fun `only the draft's author writes, only while it is a draft`() {
            val draft = draft()
            val other = seedUser("member-other")
            fixture.grantTenantPermissionsWithViews(
                draft.tenant.id,
                other,
                MemberPermissions.CAPTURE,
            )
            val otherToken = token(draft.tenant.id, other)

            assertEquals(
                "member.not_author",
                upload(draft, "ID_SCAN", 0, File(PDF), Sent(otherToken)).expect(403).text("code"),
            )
            assertEquals(1, denials(draft, "member.document_upload"))
            assertEquals(emptyList(), objectStatuses(draft))

            val document = added(upload(draft, "ID_SCAN", 0, File(PDF)))
            submit(draft)
            listOf(
                upload(draft, "ID_SCAN", 1, File(PDF)),
                update(draft, document, 1, "01-01-2030"),
                remove(draft, document, 1),
            ).forEach { assertEquals("member.not_draft", it.expect(409).text("code")) }
            content(draft, document, viewer(draft, MemberPermissions.DOCUMENT_VIEW))
                .andExpect { status { isOk() } }
        }

        @Test
        fun `a new photo destroys the old one, and a type holds at most five files`() {
            val draft = draft()

            val first = added(upload(draft, "PHOTO", 0, File(JPEG, "image/jpeg")))
            val second = added(upload(draft, "PHOTO", 1, File(JPEG, "image/jpeg")))

            assertEquals(
                mapOf(first to "SUPERSEDED", second to "CURRENT"),
                documentRows(draft),
            )
            assertEquals(listOf("PURGING", "STORED"), objectStatuses(draft))
            content(draft, first).andExpect { status { isNotFound() } }

            (2L..6L).forEach { upload(draft, "ID_SCAN", it, File(PDF)).expect(201) }
            assertEquals(
                "member.document_limit_reached",
                upload(draft, "ID_SCAN", 7, File(PDF)).expect(409).text("code"),
            )
            // Refused before the store, so no object is left behind.
            assertEquals(7, objectStatuses(draft).size)
            assertEquals(7, documentRows(draft).size)
        }

        @Test
        fun `a document is amended and removed, and its values stay out of the logs`() {
            val draft = draft()
            val proof = added(upload(draft, "PROOF_OF_PAYMENT", 0, File(PDF)))
            val scan = added(upload(draft, "ID_SCAN", 1, File(PDF, expiresOn = "31-12-2031")))
            val reference = "QWE7-REFERENCE"

            assertEquals(
                "member.payment_reference_not_allowed",
                update(draft, scan, 2, reference = reference).expect(422).text("code"),
            )
            assertEquals(
                "member.payment_reference_invalid",
                update(draft, proof, 2, reference = "  ").expect(422).text("code"),
            )
            update(draft, proof, 2, "30-06-2032", "  $reference ").expect(200)

            val listed = list(draft).expect(200).required("documents")
            val stated = listed.single { it.text("id") == proof.toString() }
            assertEquals(reference, stated.text("payment_reference"))
            assertEquals("30-06-2032", stated.text("expires_on"))

            remove(draft, scan, 3).expect(200)
            assertEquals(mapOf(proof to "CURRENT", scan to "REMOVED"), documentRows(draft))
            assertEquals(listOf("STORED", "PURGING"), objectStatuses(draft))
            remove(draft, scan, 4).andExpect { status { isNotFound() } }

            val logged = logged(draft)
            listOf(reference, "31-12-2031", "2031-12-31", "2032-06-30", "PDF-").forEach {
                assertFalse(it in logged, "$it was logged")
            }
        }

        @Test
        fun `a replayed upload adds one document`() {
            val draft = draft()
            val key = uuidV7()

            val first = upload(draft, "ID_SCAN", 0, File(PDF), Sent(key = key)).expect(201)
            val replay = upload(draft, "ID_SCAN", 0, File(PDF), Sent(key = key)).expect(201)

            assertEquals(first, replay)
            assertEquals(1, documentRows(draft).size)
            assertEquals(1, objectStatuses(draft).size)
        }

        @Test
        fun `a scan needs the document permission and each opening is recorded`() {
            val draft = draft()
            val photo = added(upload(draft, "PHOTO", 0, File(JPEG, "image/jpeg")))
            val scan = added(upload(draft, "ID_SCAN", 1, File(PDF)))
            val viewer = viewer(draft, MemberPermissions.VIEW)

            content(draft, photo, viewer).andExpect { status { isOk() } }
            assertEquals(
                "Missing permission: member_document.view.",
                content(draft, scan, viewer).expect(403).text("detail"),
            )
            assertEquals(0, openings(draft))

            content(draft, scan, viewer(draft, MemberPermissions.DOCUMENT_VIEW))
                .andExpect { status { isOk() } }
            assertEquals(1, openings(draft))

            // The author checks what they attached while it is a draft, and that is recorded too.
            content(draft, scan, draft.tenant.maker).andExpect { status { isOk() } }
            assertEquals(2, openings(draft))
            assertEquals(listOf(true, true), mayOpen(draft, draft.tenant.maker))
            assertEquals(listOf(false, true), mayOpen(draft, viewer))
            submit(draft)
            content(draft, scan, draft.tenant.maker).expect(403)
            assertEquals(listOf(false, true), mayOpen(draft, draft.tenant.maker))
        }

        /** Whether [token] may open each document of [draft], by type. */
        private fun mayOpen(
            draft: DraftMember,
            token: AppPrincipalAuthenticationToken,
        ): List<Boolean> =
            list(draft, token)
                .expect(200)
                .required("documents")
                .toList()
                .map { it.required("may_open").asBoolean() }

        @Test
        fun `a viewer of another branch sees nothing, and unknown ids answer alike`() {
            val draft = draft()
            val scan = added(upload(draft, "ID_SCAN", 0, File(PDF)))
            val user = seedUser("member-branch-viewer")
            fixture.grantBranchPermissionsWithViews(
                draft.tenant.id,
                branch(draft.tenant.id),
                user,
                MemberPermissions.VIEW,
            )
            val elsewhere = token(draft.tenant.id, user)

            list(draft, elsewhere).andExpect { status { isForbidden() } }
            content(draft, scan, elsewhere).andExpect { status { isForbidden() } }
            content(draft, uuidV7()).andExpect { status { isNotFound() } }
            val foreign = draft()
            content(draft, scan, foreign.tenant.maker).andExpect { status { isNotFound() } }
        }

        @Test
        fun `an export lists every document, and an approved erasure destroys them`() {
            val draft = draft()
            val proof =
                added(upload(draft, "PROOF_OF_PAYMENT", 0, File(PDF, expiresOn = "01-01-2030")))
            update(draft, proof, 1, "01-01-2030", "REF-1").expect(200)
            added(upload(draft, "PHOTO", 2, File(JPEG, "image/jpeg")))
            added(upload(draft, "PHOTO", 3, File(JPEG, "image/jpeg")))
            val today = today(draft.tenant.id)
            reject(draft.tenant.id, draft.member, today)
            val officer = officer(draft.tenant.id)

            fun request(kind: String) =
                open(officer, draft.member, kind, today, today.plusDays(10))
                    .expect(201)
                    .text("id")

            val access = request("ACCESS")
            val exported =
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$access/export")
                    .expect(200)
                    .required("documents")
                    .toList()
            assertEquals(
                listOf("PROOF_OF_PAYMENT", "PHOTO", "PHOTO"),
                exported.map { it.text("document_type") },
            )
            assertEquals(
                listOf("CURRENT", "SUPERSEDED", "CURRENT"),
                exported.map { it.text("status") },
            )
            assertEquals("REF-1", exported.first().text("payment_reference"))
            assertEquals("01-01-2030", exported.first().text("expires_on"))
            assertFalse(exported[1].required("ended_at").isNull)

            approve(officer(draft.tenant.id), request("ERASURE")).expect(200)

            assertEquals(setOf("REMOVED"), documentRows(draft).values.toSet())
            assertEquals(setOf("PURGING"), objectStatuses(draft).toSet())
            dsl
                .selectFrom(MEMBER_DOCUMENT)
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(draft.member))
                .fetch()
                .forEach {
                    assertNull(it.paymentReference)
                    assertNull(it.expiresOn)
                }
        }

        @Test
        fun `a payment reference is shown only to the author and to document viewers`() {
            val draft = draft()
            val proof = added(upload(draft, "PROOF_OF_PAYMENT", 0, File(PDF)))
            update(draft, proof, 1, "01-01-2030", "REF-9").expect(200)

            fun document(token: AppPrincipalAuthenticationToken): JsonNode {
                val document = list(draft, token).expect(200).required("documents").single()
                assertEquals("01-01-2030", document.text("expires_on"))
                return document
            }

            fun reference(token: AppPrincipalAuthenticationToken): String? {
                val document = document(token)
                val shown = document.nullable("payment_reference")
                // A reference that is not shown is said to exist.
                val withheld = document.required("payment_reference_withheld").asBoolean()
                assertEquals(shown == null, withheld)
                return shown
            }

            assertEquals("REF-9", reference(draft.tenant.maker))
            assertEquals("REF-9", reference(viewer(draft, MemberPermissions.DOCUMENT_VIEW)))
            assertNull(reference(viewer(draft, MemberPermissions.VIEW)))
        }

        @Test
        fun `the document permission counts only at the member's branch`() {
            val draft = draft()
            val scan = added(upload(draft, "ID_SCAN", 0, File(PDF)))
            val home =
                checkNotNull(member(draft.member).homeBranchId)

            fun holder(at: UUID): AppPrincipalAuthenticationToken {
                val user = seedUser("member-document-holder")
                fixture.grantTenantPermissionsWithViews(
                    draft.tenant.id,
                    user,
                    MemberPermissions.VIEW,
                )
                fixture.grantBranchPermissionsWithViews(
                    draft.tenant.id,
                    at,
                    user,
                    MemberPermissions.DOCUMENT_VIEW,
                )
                return token(draft.tenant.id, user)
            }

            content(draft, scan, holder(home)).andExpect { status { isOk() } }
            content(draft, scan, holder(branch(draft.tenant.id)))
                .andExpect { status { isForbidden() } }
        }

        @Test
        fun `an unknown member or document is not found`() {
            val draft = draft()
            val unknown = DraftMember(draft.tenant, uuidV7())

            list(unknown).andExpect { status { isNotFound() } }
            content(unknown, uuidV7()).andExpect { status { isNotFound() } }
            upload(unknown, "ID_SCAN", 0, File(PDF)).andExpect { status { isNotFound() } }
            update(draft, uuidV7(), 0).andExpect { status { isNotFound() } }
            remove(draft, uuidV7(), 0).andExpect { status { isNotFound() } }
            assertEquals(emptyList(), objectStatuses(draft))
        }

        @Test
        fun `a file of exactly five mebibytes is accepted`() {
            val draft = draft()
            val largest = PDF.copyOf(MAXIMUM)

            val scan = added(upload(draft, "ID_SCAN", 0, File(largest)))

            val reader = viewer(draft, MemberPermissions.DOCUMENT_VIEW)
            val response = content(draft, scan, reader).andReturn().response
            assertEquals(200, response.status)
            assertContentEquals(largest, response.contentAsByteArray)
        }

        /**
         * The member row is held by another writer, so the upload passes its unlocked check,
         * stores the file and waits; the version it named is gone when it gets the lock.
         */
        @Test
        fun `a draft changed during an upload refuses it and leaves only a pending object`() {
            val draft = draft()
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val writer =
                    pool.submit {
                        transactions.executeWithoutResult {
                            dsl
                                .update(MEMBER)
                                .set(MEMBER.ROW_VERSION, MEMBER.ROW_VERSION.plus(1))
                                .where(MEMBER.ID.eq(draft.member))
                                .execute()
                            held.countDown()
                            assertTrue(release.await(WAIT, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(WAIT, TimeUnit.SECONDS))
                val upload =
                    pool.submit<String> {
                        upload(draft, "ID_SCAN", 0, File(PDF)).expect(409).text("code")
                    }
                await().atMost(Duration.ofSeconds(WAIT)).until {
                    upload.isDone ||
                        dsl
                            .fetchSingle(
                                "SELECT count(*) FROM pg_catalog.pg_locks WHERE NOT granted",
                            ).get(0, Int::class.java) > 0
                }
                release.countDown()
                writer.get(WAIT, TimeUnit.SECONDS)

                assertEquals("member.stale", upload.get(WAIT, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
            assertEquals(listOf("PENDING"), objectStatuses(draft))
            assertEquals(0, documentRows(draft).size)
        }

        private class File(
            val bytes: ByteArray,
            val mediaType: String = "application/pdf",
            val expiresOn: String? = null,
        )

        private class Sent(
            val token: AppPrincipalAuthenticationToken? = null,
            val key: UUID = uuidV7(),
        )

        private class DraftMember(
            val tenant: Tenant,
            val member: UUID,
        )

        private fun draft(): DraftMember {
            val tenant = tenant()
            val member = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            return DraftMember(tenant, member)
        }

        private fun upload(
            draft: DraftMember,
            type: String,
            rowVersion: Long,
            file: File,
            sent: Sent = Sent(),
        ): ResultActionsDsl {
            val expiry = file.expiresOn?.let { "&expires_on=$it" }.orEmpty()
            val path = "${ApiPaths.MEMBERS}/${draft.member}/documents/$type"
            return mockMvc.post("$path?row_version=$rowVersion$expiry") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, sent.key.toString())
                header(HttpHeaders.CONTENT_TYPE, file.mediaType)
                content = file.bytes
                with(authentication(sent.token ?: draft.tenant.maker))
            }
        }

        private fun added(result: ResultActionsDsl): UUID =
            UUID.fromString(result.expect(201).text("document_id"))

        private fun update(
            draft: DraftMember,
            document: UUID,
            rowVersion: Long,
            expiresOn: String? = null,
            reference: String? = null,
        ): ResultActionsDsl {
            val body =
                listOfNotNull(
                    """"row_version":$rowVersion""",
                    expiresOn?.let { """"expires_on":"$it"""" },
                    reference?.let { """"payment_reference":"$it"""" },
                ).joinToString(",", "{", "}")
            return mockMvc.patch("${ApiPaths.MEMBERS}/${draft.member}/documents/$document") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                header(HttpHeaders.CONTENT_TYPE, "application/json")
                content = body
                with(authentication(draft.tenant.maker))
            }
        }

        private fun remove(
            draft: DraftMember,
            document: UUID,
            rowVersion: Long,
        ): ResultActionsDsl =
            mockMvc.post("${ApiPaths.MEMBERS}/${draft.member}/documents/$document/remove") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                header(HttpHeaders.CONTENT_TYPE, "application/json")
                content = """{"row_version":$rowVersion}"""
                with(authentication(draft.tenant.maker))
            }

        private fun list(
            draft: DraftMember,
            token: AppPrincipalAuthenticationToken = draft.tenant.maker,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}/${draft.member}/documents") {
                with(authentication(token))
            }

        private fun content(
            draft: DraftMember,
            document: UUID,
            token: AppPrincipalAuthenticationToken = draft.tenant.maker,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.MEMBERS}/${draft.member}/documents/$document/content") {
                with(authentication(token))
            }

        private fun viewer(
            draft: DraftMember,
            permission: String,
        ): AppPrincipalAuthenticationToken {
            val user = seedUser("member-viewer")
            fixture.grantTenantPermissionsWithViews(draft.tenant.id, user, MemberPermissions.VIEW)
            fixture.grantTenantPermissionsWithViews(draft.tenant.id, user, permission)
            return token(draft.tenant.id, user)
        }

        private fun submit(draft: DraftMember) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUBMITTED")
                .set(MEMBER.SUBMITTED_BY, uuidV7())
                .set(MEMBER.SUBMITTED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(draft.member))
                .execute()
        }

        private fun documentRows(draft: DraftMember): Map<UUID, String> =
            dsl
                .selectFrom(MEMBER_DOCUMENT)
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(draft.member))
                .fetch()
                .associate { checkNotNull(it.id) to checkNotNull(it.status) }

        /** The statuses of the tenant's stored objects, oldest first. */
        private fun objectStatuses(draft: DraftMember): List<String> =
            dsl
                .select(STORED_OBJECT.STATUS)
                .from(STORED_OBJECT)
                .where(STORED_OBJECT.ORGANISATION_ID.eq(draft.tenant.id))
                .orderBy(STORED_OBJECT.ID)
                .fetch(STORED_OBJECT.STATUS)
                .filterNotNull()

        private fun denials(
            draft: DraftMember,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(draft.tenant.id)
                    .and(AUDIT_EVENT.ACTION.eq(action))
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
            )

        private fun openings(draft: DraftMember): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(draft.tenant.id)
                    .and(AUDIT_EVENT.ACTION.eq("member.document_view")),
            )

        /** Every audit row, change row and kept response of the tenant, as text. */
        private fun logged(draft: DraftMember): String =
            listOf(
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(draft.tenant.id))
                    .fetch(),
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(draft.tenant.id))
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq("member_document"))
                    .fetch(),
                dsl
                    .selectFrom(API_IDEMPOTENCY_RECORD)
                    .where(API_IDEMPOTENCY_RECORD.SCOPE_ORGANISATION_ID.eq(draft.tenant.id))
                    .fetch(),
            ).joinToString("\n") { it.formatJSON() }

        private companion object {
            const val MAXIMUM = 5 * 1024 * 1024
            val JPEG = byteArrayOf(-1, -40, -1, -32, 1, 2, 3)
            val PNG = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 4)
            val PDF = "%PDF-1.7 member document".toByteArray()
        }
    }

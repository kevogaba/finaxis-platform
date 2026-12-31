package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture
import com.finaxis.platform.lending.LoanApplicationFixture.Companion.ANSWERS
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.adapter.outbound.persistence.JooqLoanApplicationPersonalData
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of an application's files and of what is known of the applicant (#608). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanDocumentApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        private val dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        @Autowired private lateinit var personalData: JooqLoanApplicationPersonalData

        @Autowired private lateinit var transactions: TransactionTemplate

        private val fixture = LoanApplicationFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, setOf(LendingPermissions.APPLICATION_CAPTURE))

        @Test
        fun `a draft's files are its author's to add, and each opening is recorded`() {
            val at = fixture.office()
            val id = draft(at, fixture.lending.member(at.tenant))
            val other = fixture.captor(at.tenant.id)
            add(at, id, "APPLICATION_FORM" to 0L, other)
                .refused(403, "lending.application_not_captor")
            add(at, id, "MINUTE" to 0L).refused(409, "lending.application_wrong_state")
            add(at, id, "AGREEMENT" to 0L).refused(422, "lending.document_type_not_allowed")
            add(at, id, "APPLICATION_FORM" to 0L, content = "text".toByteArray()).expect(422)
            val form = add(at, id, "APPLICATION_FORM" to 0L).expect(201)
            assertEquals("1", form.text("row_version"))
            add(at, id, "OTHER" to 0L).refused(409, "lending.application_stale")

            val listed = get(at, "/$id/documents").expect(200)
            assertTrue(listed.required("may_open").asBoolean())
            val row = listed.files().single()
            assertEquals(
                listOf("APPLICATION_FORM", "application/pdf", "${PDF.size}"),
                listOf("document_type", "content_type", "size_bytes").map(row::text),
            )
            val content = "/$id/documents/${form.id()}/content"
            val opened = get(at, content)
            assertEquals(200, opened.status)
            assertContentEquals(PDF, opened.bytes)
            assertEquals("attachment", opened.header("Content-Disposition"))
            get(at, content, other).refused(403, "forbidden")
            assertEquals(1, audited(at, "loan_document.view"))
            get(
                at,
                "/${draft(at, fixture.lending.member(at.tenant))}/documents/${form.id()}/content",
            ).expect(404)
        }

        @Test
        fun `a file is removed from a draft only, and what is added in review stays`() {
            val at = fixture.office()
            val id = draft(at, fixture.lending.member(at.tenant))
            val file = add(at, id, "OTHER" to 0L).expect(201).id()
            remove(at, id, file, 1).expect(200)
            assertTrue(get(at, "/$id/documents").expect(200).files().isEmpty())
            remove(at, id, file, 2).expect(404)
            assertEquals(1, purging(at))

            val kept = add(at, id, "PROOF_OF_INCOME" to 2L).expect(201).id()
            api
                .post(at.tenant.id, at.captor, "$PATH/$id/submit", mapOf("row_version" to 3))
                .expect(200)
            val version = version(id)
            add(at, id, "OTHER" to version).refused(409, "lending.application_wrong_state")
            remove(at, id, kept, version).refused(409, "lending.application_wrong_state")
            val other = fixture.captor(at.tenant.id)
            add(at, id, "EMPLOYER_CONFIRMATION" to version, other).expect(201)
            assertEquals(2, get(at, "/$id/documents").expect(200).files().size)
        }

        @Test
        fun `a member's applications are exported, and erasure forgets what they say`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val id = draft(at, member)
            add(at, id, "APPLICATION_FORM" to 0L).expect(201)
            val held =
                TenantDataScope.within(at.tenant.id) {
                    personalData.of(at.tenant.id, member).single()
                }
            assertEquals("LOAN_APPLICATION", held.kind)
            listOf("Monthly income: 80000", "File: APPLICATION_FORM", "A dairy cow").forEach {
                assertTrue(held.notes.any { note -> note.contains(it) }, "${held.notes} say $it")
            }

            TenantDataScope.within(at.tenant.id) {
                transactions.executeWithoutResult {
                    personalData.erase(at.tenant.id, member, at.tenant.checker)
                }
            }
            val row =
                dsl.selectFrom(LOAN_APPLICATION).where(LOAN_APPLICATION.ID.eq(id)).fetchSingle()
            assertNull(row.purpose)
            assertNull(row.financesEnc)
            assertEquals(1, purging(at))
            assertTrue(get(at, "/$id/documents").expect(200).files().isEmpty())
        }

        @Test
        fun `nothing is written down again for a member whose data was erased`() {
            val at = fixture.office()
            val member = fixture.lending.member(at.tenant)
            val id = draft(at, member)
            dsl
                .update(MEMBER)
                .set(MEMBER.ERASED_AT, OffsetDateTime.now())
                .where(MEMBER.ID.eq(member))
                .execute()

            start(at, member).refused(409, ERASED)
            add(at, id, "APPLICATION_FORM" to 0L).refused(409, ERASED)
            val change = mapOf("row_version" to 0, "answers" to ANSWERS)
            api.put(at.tenant.id, at.captor, "$PATH/$id", change).refused(409, ERASED)
        }

        private fun draft(
            at: Office,
            member: UUID,
        ): UUID = start(at, member).expect(201).id()

        private fun start(
            at: Office,
            member: UUID,
        ) = api
            .post(
                at.tenant.id,
                at.captor,
                PATH,
                mapOf(
                    "member_id" to member,
                    "loan_product_id" to at.product,
                    "answers" to ANSWERS,
                ),
            )

        private fun add(
            at: Office,
            id: UUID,
            typeAndVersion: Pair<String, Long>,
            person: UUID = at.captor,
            content: ByteArray = PDF,
        ) = api.upload(
            at.tenant.id,
            person,
            "$PATH/$id/documents/${typeAndVersion.first}?row_version=${typeAndVersion.second}",
            content,
        )

        private fun remove(
            at: Office,
            id: UUID,
            file: UUID,
            version: Long,
        ) = api.post(
            at.tenant.id,
            at.captor,
            "$PATH/$id/documents/$file/remove",
            mapOf("row_version" to version),
        )

        private fun get(
            at: Office,
            path: String,
            person: UUID = at.captor,
        ) = api.get(at.tenant.id, person, "$PATH$path")

        private fun version(id: UUID): Long =
            dsl
                .select(LOAN_APPLICATION.ROW_VERSION)
                .from(LOAN_APPLICATION)
                .where(LOAN_APPLICATION.ID.eq(id))
                .fetchSingle()
                .value1()!!

        private fun audited(
            at: Office,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID.eq(at.tenant.id),
                AUDIT_EVENT.ACTION.eq(action),
            )

        /** How many of the tenant's files are destroyed or about to be. */
        private fun purging(at: Office): Int =
            dsl.fetchCount(
                STORED_OBJECT,
                STORED_OBJECT.ORGANISATION_ID.eq(at.tenant.id),
                STORED_OBJECT.STATUS.`in`("PURGING", "PURGED"),
            )

        private fun JsonNode.files(): List<JsonNode> = required("documents").values().toList()

        private companion object {
            const val PATH = ApiPaths.LOAN_APPLICATIONS
            const val ERASED = "lending.member_not_eligible"
            val PDF = "%PDF-1.7 a loan file".toByteArray()
        }
    }

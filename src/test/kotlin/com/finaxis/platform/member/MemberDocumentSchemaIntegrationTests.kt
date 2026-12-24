package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID

/** `V87`'s constraints on `member_document` (#543). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberDocumentSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val memberId = fixture.member(organisationId, fixture.branch(organisationId))

    @Test
    fun `a document's shape checks refuse their rows`() {
        refused("chk_member_document_type", type = "SELFIE")
        refused("chk_member_document_status", status = "GONE")
        refused("chk_member_document_payment_reference", reference = "PAY-1")
        refused(
            "chk_member_document_payment_reference",
            type = "PROOF_OF_PAYMENT",
            reference = "",
        )
        refused(
            "chk_member_document_payment_reference",
            type = "PROOF_OF_PAYMENT",
            reference = "x".repeat(101),
        )
        insert(type = "PROOF_OF_PAYMENT", reference = "x".repeat(100))
    }

    @Test
    fun `a stored object holds one document and belongs to the member's tenant`() {
        val stored = storedObject(organisationId)
        insert(storedObjectId = stored)

        assertViolates("uq_member_document_stored_object") { insert(storedObjectId = stored) }
        val foreign = storedObject(fixture.organisation())
        assertViolates("fk_member_document_stored_object") { insert(storedObjectId = foreign) }
    }

    private fun refused(
        constraint: String,
        type: String = "ID_SCAN",
        status: String = "CURRENT",
        reference: String? = null,
    ) = assertViolates(constraint) {
        insert(type = type, status = status, reference = reference)
    }

    private fun insert(
        type: String = "ID_SCAN",
        status: String = "CURRENT",
        reference: String? = null,
        storedObjectId: UUID = storedObject(organisationId),
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_DOCUMENT)
            .set(MEMBER_DOCUMENT.ORGANISATION_ID, organisationId)
            .set(MEMBER_DOCUMENT.MEMBER_ID, memberId)
            .set(MEMBER_DOCUMENT.DOCUMENT_TYPE, type)
            .set(MEMBER_DOCUMENT.STORED_OBJECT_ID, storedObjectId)
            .set(MEMBER_DOCUMENT.STATUS, status)
            .set(MEMBER_DOCUMENT.PAYMENT_REFERENCE, reference)
            .set(MEMBER_DOCUMENT.CREATED_AT, now)
            .set(MEMBER_DOCUMENT.UPDATED_AT, now)
            .execute()
    }

    private fun storedObject(organisation: UUID): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ID, id)
            .set(STORED_OBJECT.ORGANISATION_ID, organisation)
            .set(STORED_OBJECT.STORAGE_KEY, id.toString())
            .set(STORED_OBJECT.CONTENT_TYPE, "application/pdf")
            .set(STORED_OBJECT.SIZE_BYTES, 1L)
            .set(STORED_OBJECT.SHA256, ByteArray(32))
            .set(STORED_OBJECT.OBJECT_KEY_ENC, "not-read")
            .set(STORED_OBJECT.ENCRYPTION_FORMAT, "AES-256-GCM.v1")
            .set(STORED_OBJECT.STATUS, "STORED")
            .set(STORED_OBJECT.CREATED_AT, now)
            .set(STORED_OBJECT.UPDATED_AT, now)
            .execute()
        return id
    }
}

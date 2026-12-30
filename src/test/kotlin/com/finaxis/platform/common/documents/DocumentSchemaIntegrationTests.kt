package com.finaxis.platform.common.documents

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID

/** `V78`: the constraints of `stored_object` and what the application role may not do to it. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DocumentSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val organisation by lazy { JournalSchemaFixture(dsl).createOrganisation("stored") }

    @Test
    fun `size, hash and status are bounded`() {
        refused("chk_stored_object_size") { insert(size = 0) }
        refused("chk_stored_object_size") { insert(size = 5_242_881) }
        refused("chk_stored_object_sha256") { insert(hash = ByteArray(31)) }
        refused("chk_stored_object_status") { insert(status = "DELETED") }
        insert(size = 5_242_880)
        refused(
            "chk_stored_object_size",
        ) { insert(size = 10_485_761, type = "application/octet-stream") }
        insert(size = 10_485_760, type = "application/octet-stream")
    }

    @Test
    fun `the application role neither deletes a row nor rewrites what it describes`() {
        val id = insert()

        refused("permission denied") {
            dsl.deleteFrom(STORED_OBJECT).where(STORED_OBJECT.ID.eq(id)).execute()
        }
        refused("permission denied") {
            dsl
                .update(STORED_OBJECT)
                .set(STORED_OBJECT.STORAGE_KEY, "moved")
                .where(STORED_OBJECT.ID.eq(id))
                .execute()
        }
    }

    private fun refused(
        reason: String,
        write: () -> Unit,
    ) {
        assertThatThrownBy(write)
            .isInstanceOf(DataAccessException::class.java)
            .rootCause()
            .hasMessageContaining(reason)
    }

    private fun insert(
        size: Long = 10,
        hash: ByteArray = ByteArray(32),
        status: String = "PENDING",
        type: String = "application/pdf",
    ): UUID =
        dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ORGANISATION_ID, organisation)
            .set(STORED_OBJECT.STORAGE_KEY, UUID.randomUUID().toString())
            .set(STORED_OBJECT.CONTENT_TYPE, type)
            .set(STORED_OBJECT.SIZE_BYTES, size)
            .set(STORED_OBJECT.SHA256, hash)
            .set(STORED_OBJECT.OBJECT_KEY_ENC, "fdk1.1.x")
            .set(STORED_OBJECT.ENCRYPTION_FORMAT, DocumentCipher.FORMAT)
            .set(STORED_OBJECT.STATUS, status)
            .set(STORED_OBJECT.CREATED_AT, OffsetDateTime.now())
            .set(STORED_OBJECT.UPDATED_AT, OffsetDateTime.now())
            .returning(STORED_OBJECT.ID)
            .fetchOne()!!
            .id!!
}

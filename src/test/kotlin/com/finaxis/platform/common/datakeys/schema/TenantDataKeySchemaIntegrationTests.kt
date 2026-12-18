package com.finaxis.platform.common.datakeys.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `tenant_data_key` table `V61` creates (#505, ADR 0060 D11, W6, Q9; ERD "Column definitions
 * for the #505 table"): its material and lifecycle CHECKs, the one-active-version index and the
 * application role's privileges (a column-level `UPDATE` on the lifecycle and wrapping columns,
 * `SELECT, INSERT`, and no deletion path).
 *
 * Every row is written through the application's connection, so the privilege assertions exercise
 * the role production runs as. Rows accumulate in the shared database, so each organisation is a
 * fresh tenant and each assertion reads only the rows it wrote.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantDataKeySchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    @Test
    fun `a destroyed version holds no material and only a destroyed one may lack it`() {
        val org = organisation()
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_material") {
            insert(KeyRow(org, wrapped = null))
        }
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_material") {
            insert(KeyRow(org, status = "DESTROYED", retiredAt = now(), destroyedAt = now()))
        }
        insert(
            KeyRow(
                org,
                version = 2,
                status = "DESTROYED",
                wrapped = null,
                retiredAt = now(),
                destroyedAt = now(),
            ),
        )
    }

    @Test
    fun `lifecycle dates are recorded and the material is bounded`() {
        val org = organisation()
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_dates") {
            insert(KeyRow(org, status = "DECRYPT_ONLY")) // no retired_at
        }
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_dates") {
            // no destroyed_at
            insert(KeyRow(org, status = "DESTROYED", wrapped = null, retiredAt = now()))
        }
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_wrapped_length") {
            insert(KeyRow(org, wrapped = ByteArray(15)))
        }
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_status") {
            // dates hold, so only the status fails
            insert(KeyRow(org, status = "LIVE", retiredAt = now()))
        }
        JournalSchemaFixture.assertViolates("chk_tenant_data_key_number") {
            insert(KeyRow(org, version = 0))
        }
    }

    @Test
    fun `a tenant has one active version and unique version numbers`() {
        val org = organisation()
        insert(KeyRow(org, version = 1))
        JournalSchemaFixture.assertViolates("uq_tenant_data_key_active") {
            insert(KeyRow(org, version = 2))
        }
        JournalSchemaFixture.assertViolates("uq_tenant_data_key_version") {
            insert(KeyRow(org, version = 1, status = "DECRYPT_ONLY", retiredAt = now()))
        }
        insert(KeyRow(organisation(), version = 1)) // another tenant's version 1 is its own
    }

    @Test
    fun `the application role updates the lifecycle columns only and never deletes`() {
        val id = insert(KeyRow(organisation()))
        dsl
            .update(TENANT_DATA_KEY)
            .set(TENANT_DATA_KEY.STATUS, "DECRYPT_ONLY")
            .set(TENANT_DATA_KEY.RETIRED_AT, OffsetDateTime.now())
            .set(TENANT_DATA_KEY.KEK_REFERENCE, "config:other")
            .set(TENANT_DATA_KEY.WRAPPED_KEY, ByteArray(60) { 2 })
            .where(TENANT_DATA_KEY.ID.eq(id))
            .execute()

        JournalSchemaFixture.assertPrivilegeRefused("UPDATE tenant_data_key.key_version") {
            dsl
                .update(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.KEY_VERSION, 9)
                .where(TENANT_DATA_KEY.ID.eq(id))
                .execute()
        }
        JournalSchemaFixture.assertPrivilegeRefused("UPDATE tenant_data_key.organisation_id") {
            dsl
                .update(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.ORGANISATION_ID, organisation())
                .where(TENANT_DATA_KEY.ID.eq(id))
                .execute()
        }
        JournalSchemaFixture.assertPrivilegeRefused("DELETE tenant_data_key") {
            dsl.deleteFrom(TENANT_DATA_KEY).where(TENANT_DATA_KEY.ID.eq(id)).execute()
        }
    }

    /** A fresh tenant with no key, created the way the fixture creates every bare tenant. */
    private fun organisation(): UUID = JournalSchemaFixture(dsl).createOrganisation("dk-schema")

    private fun now(): OffsetDateTime = OffsetDateTime.now()

    /**
     * One key version as the application role writes it. The defaults are a valid ACTIVE version 1
     * with 60 bytes of material, so a test changes one field to fire one constraint. Not a data
     * class: it holds wrapped key bytes, which `ArrayInDataClass` forbids there.
     */
    private class KeyRow(
        val organisationId: UUID,
        val version: Int = 1,
        val status: String = "ACTIVE",
        val wrapped: ByteArray? = ByteArray(60) { 1 },
        val retiredAt: OffsetDateTime? = null,
        val destroyedAt: OffsetDateTime? = null,
    )

    /** Inserts one key version through the application role and returns its id. */
    private fun insert(row: KeyRow): UUID {
        val now = now()
        val record =
            dsl
                .insertInto(TENANT_DATA_KEY)
                .set(TENANT_DATA_KEY.ID, uuidV7())
                .set(TENANT_DATA_KEY.ORGANISATION_ID, row.organisationId)
                .set(TENANT_DATA_KEY.KEY_VERSION, row.version)
                .set(TENANT_DATA_KEY.WRAPPED_KEY, row.wrapped)
                .set(TENANT_DATA_KEY.KEK_REFERENCE, "config:test")
                .set(TENANT_DATA_KEY.ALGORITHM, "AES-256-GCM")
                .set(TENANT_DATA_KEY.STATUS, row.status)
                .set(TENANT_DATA_KEY.ACTIVATED_AT, now)
                .set(TENANT_DATA_KEY.RETIRED_AT, row.retiredAt)
                .set(TENANT_DATA_KEY.DESTROYED_AT, row.destroyedAt)
                .set(TENANT_DATA_KEY.CREATED_AT, now)
                .set(TENANT_DATA_KEY.UPDATED_AT, now)
                .returning(TENANT_DATA_KEY.ID)
                .fetchSingle()
        return requireNotNull(record.id)
    }
}

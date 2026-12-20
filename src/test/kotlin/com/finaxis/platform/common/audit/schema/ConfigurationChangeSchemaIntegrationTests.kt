package com.finaxis.platform.common.audit.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The `configuration_change` table `V60` creates (#504, ADR 0060 D9, W4; ERD "Column definitions
 * for the #504 table"): its change-kind and side rules, the identifier and actor checks, the
 * branch key, and the application role's privileges (`SELECT, INSERT` only, no deletion path).
 *
 * Every row is written through the application's connection, so the privilege assertions exercise
 * the role production runs as. Rows accumulate in the shared database, so each assertion reads
 * only the row it wrote.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ConfigurationChangeSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    /** One row to insert; every field defaults to a valid USER-written, platform-level ADD. */
    private data class Draft(
        val kind: String,
        val old: String?,
        val new: String?,
        val actorType: String = "USER",
        val actorUserId: UUID? = uuidV7(),
        val names: String = "lifecycle",
        val requestId: String? = null,
        val organisationId: UUID = PLATFORM,
        val branchId: UUID? = null,
    )

    @Test
    fun `each change kind carries exactly its sides`() {
        insert(Draft(kind = "ADD", old = null, new = "\"x\""))
        insert(Draft(kind = "MODIFY", old = "null", new = "1"))
        insert(Draft(kind = "DELETE", old = "true", new = null))

        JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
            insert(Draft(kind = "ADD", old = "\"x\"", new = "\"y\""))
        }
        JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
            insert(Draft(kind = "MODIFY", old = null, new = "1"))
        }
        JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
            insert(Draft(kind = "DELETE", old = "1", new = "2"))
        }
        JournalSchemaFixture.assertViolates("chk_configuration_change_kind") {
            insert(Draft(kind = "RENAME", old = "1", new = "2"))
        }
    }

    @Test
    fun `names are identifiers and a user actor names the user`() {
        JournalSchemaFixture.assertViolates("chk_configuration_change_names") {
            insert(Draft(kind = "ADD", old = null, new = "1", names = "free text"))
        }
        JournalSchemaFixture.assertViolates("chk_configuration_change_names") {
            insert(Draft(kind = "ADD", old = null, new = "1", names = "a".repeat(129)))
        }
        insert(Draft(kind = "ADD", old = null, new = "1", names = "a".repeat(128)))

        JournalSchemaFixture.assertViolates("chk_configuration_change_actor") {
            insert(Draft(kind = "ADD", old = null, new = "1", actorUserId = null))
        }
        insert(
            Draft(kind = "ADD", old = null, new = "1", actorType = "SYSTEM", actorUserId = null),
        )
        JournalSchemaFixture.assertViolates("chk_configuration_change_actor_type") {
            insert(Draft(kind = "ADD", old = null, new = "1", actorType = "ROBOT"))
        }
        JournalSchemaFixture.assertViolates("chk_configuration_change_request_id") {
            insert(Draft(kind = "ADD", old = null, new = "1", requestId = ""))
        }
    }

    @Test
    fun `a row belongs to an organisation that exists`() {
        JournalSchemaFixture.assertViolates("fk_configuration_change_organisation") {
            insert(Draft(kind = "ADD", old = null, new = "1", organisationId = uuidV7()))
        }
    }

    @Test
    fun `a branch must belong to the row's organisation`() {
        val localBranch =
            dsl
                .select(BRANCH.ID)
                .from(BRANCH)
                .where(BRANCH.ORGANISATION_ID.eq(LOCAL_TENANT))
                .limit(1)
                .fetchSingle(BRANCH.ID)

        insert(
            Draft(
                kind = "ADD",
                old = null,
                new = "1",
                organisationId = LOCAL_TENANT,
                branchId = localBranch,
            ),
        )
        JournalSchemaFixture.assertViolates("fk_configuration_change_branch") {
            insert(Draft(kind = "ADD", old = null, new = "1", branchId = localBranch))
        }
    }

    @Test
    fun `the application role may insert and read but never update or delete`() {
        val id = insert(Draft(kind = "ADD", old = null, new = "1"))

        JournalSchemaFixture.assertPrivilegeRefused("UPDATE configuration_change") {
            dsl
                .update(CONFIGURATION_CHANGE)
                .set(CONFIGURATION_CHANGE.VALUE_MASKED, true)
                .where(CONFIGURATION_CHANGE.ID.eq(id))
                .execute()
        }
        JournalSchemaFixture.assertPrivilegeRefused("DELETE configuration_change") {
            dsl.deleteFrom(CONFIGURATION_CHANGE).where(CONFIGURATION_CHANGE.ID.eq(id)).execute()
        }
    }

    private fun insert(draft: Draft): UUID {
        val record =
            dsl
                .insertInto(CONFIGURATION_CHANGE)
                .set(CONFIGURATION_CHANGE.ORGANISATION_ID, draft.organisationId)
                .set(CONFIGURATION_CHANGE.ACTOR_TYPE, draft.actorType)
                .set(CONFIGURATION_CHANGE.ACTOR_USER_ID, draft.actorUserId)
                .set(CONFIGURATION_CHANGE.BRANCH_ID, draft.branchId)
                .set(CONFIGURATION_CHANGE.MODULE, draft.names)
                .set(CONFIGURATION_CHANGE.ENTITY_TYPE, draft.names)
                .set(CONFIGURATION_CHANGE.ENTITY_ID, uuidV7())
                .set(CONFIGURATION_CHANGE.TABLE_AFFECTED, draft.names)
                .set(CONFIGURATION_CHANGE.COLUMN_AFFECTED, draft.names)
                .set(CONFIGURATION_CHANGE.CHANGE_KIND, draft.kind)
                .set(CONFIGURATION_CHANGE.OLD_VALUE, draft.old?.let { JSONB.valueOf(it) })
                .set(CONFIGURATION_CHANGE.NEW_VALUE, draft.new?.let { JSONB.valueOf(it) })
                .set(CONFIGURATION_CHANGE.VALUE_MASKED, false)
                .set(CONFIGURATION_CHANGE.OCCURRED_AT, OffsetDateTime.now())
                .set(CONFIGURATION_CHANGE.REQUEST_ID, draft.requestId)
                .set(CONFIGURATION_CHANGE.CREATED_AT, OffsetDateTime.now())
                .returning(CONFIGURATION_CHANGE.ID)
                .fetchSingle()
        return requireNotNull(record.id)
    }

    private companion object {
        /** The `PLATFORM` organisation (`V2`); a global write records under it (ADR 0060 Q4). */
        val PLATFORM: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")

        /** The bootstrap tenant `V3` seeds, which owns a head-office branch. */
        val LOCAL_TENANT: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
    }
}

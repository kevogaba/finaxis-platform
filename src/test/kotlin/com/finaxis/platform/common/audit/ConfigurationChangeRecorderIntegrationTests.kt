package com.finaxis.platform.common.audit

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.CorrelationContext
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The recorder writes one row per changed column in the caller's transaction (#504, ADR 0060
 * D9, W4): it refuses to run outside one, shares a transaction's time and request id, masks a
 * sensitive value on every side, and never leaves a row behind a refused or rolled-back write.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ConfigurationChangeRecorderIntegrationTests(
    private val recorder: ConfigurationChangeRecorder,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val rows = ConfigurationChangeRows(dsl)
    private val actor: UUID = uuidV7()

    @Test
    fun `outside a transaction the recorder refuses and writes nothing`() {
        val entityId = uuidV7()
        assertFailsWith<IllegalTransactionStateException> {
            recorder.record(change(entityId, listOf(ColumnChange.added("a", 1))))
        }
        assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
    }

    @Test
    fun `one row per column, sharing the transaction's time and the request id`() {
        val entityId = uuidV7()
        val context = RequestContext(correlation = CorrelationContext("req-504-abcdef", null))
        tx.execute {
            RequestContexts.with(context) {
                recorder.record(
                    change(
                        entityId,
                        listOf(
                            ColumnChange.added("a", null),
                            ColumnChange.modified("b", "old", "new"),
                            ColumnChange.deleted("c", false),
                        ),
                    ),
                )
            }
        }
        val recorded = rows.forEntity(PlatformOrganisation.ID, entityId)
        assertEquals(listOf("ADD", "MODIFY", "DELETE"), recorded.map { it.changeKind })
        assertEquals(listOf(null, "\"old\"", "false"), recorded.map { it.oldJson })
        assertEquals(listOf("null", "\"new\"", null), recorded.map { it.newJson })
        assertEquals(1, recorded.map { it.occurredAt }.toSet().size)
        assertTrue(recorded.all { it.requestId == "req-504-abcdef" && it.actorUserId == actor })
        assertTrue(recorded.all { it.actorType == "USER" && !it.valueMasked })
    }

    @Test
    fun `a null actor is recorded as SYSTEM with no user and no request id outside a request`() {
        val entityId = uuidV7()
        tx.execute {
            recorder.record(
                change(entityId, listOf(ColumnChange.added("a", 1))).copy(actorId = null),
            )
        }
        val row = rows.forEntity(PlatformOrganisation.ID, entityId).single()
        assertEquals("SYSTEM", row.actorType)
        assertNull(row.actorUserId)
        assertNull(row.requestId)
    }

    @Test
    fun `a rolled-back caller leaves no row`() {
        val entityId = uuidV7()
        tx.execute {
            recorder.record(change(entityId, listOf(ColumnChange.added("a", 1))))
            it.setRollbackOnly()
        }
        assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
    }

    @Test
    fun `a sensitive change is masked on every side and flagged`() {
        val entityId = uuidV7()
        tx.execute {
            recorder.record(
                change(
                    entityId,
                    listOf(
                        ColumnChange.modified("api_key", "secret-a", "secret-b", sensitive = true),
                        ColumnChange.added("token", "secret-c", sensitive = true),
                    ),
                ),
            )
        }
        val recorded = rows.forEntity(PlatformOrganisation.ID, entityId)
        assertEquals(listOf("***REDACTED***", null), recorded.map { it.oldText })
        assertEquals(listOf("***REDACTED***", "***REDACTED***"), recorded.map { it.newText })
        assertTrue(recorded.all { it.valueMasked })
        assertEquals(
            0,
            dsl.fetchCount(
                CONFIGURATION_CHANGE,
                CONFIGURATION_CHANGE.ENTITY_ID.eq(entityId).and(
                    DSL.condition(
                        "coalesce({0}::text, '') || coalesce({1}::text, '') like '%secret%'",
                        CONFIGURATION_CHANGE.OLD_VALUE,
                        CONFIGURATION_CHANGE.NEW_VALUE,
                    ),
                ),
            ),
        )
    }

    @Test
    fun `a system actor is recorded as SYSTEM with no user, and an approver is kept`() {
        val entityId = uuidV7()
        val approver = uuidV7()
        tx.execute {
            recorder.record(
                change(entityId, listOf(ColumnChange.added("a", 1)))
                    .copy(actorId = SystemActor.ID, approvedBy = approver),
            )
        }
        val row = rows.forEntity(PlatformOrganisation.ID, entityId).single()
        assertEquals("SYSTEM", row.actorType)
        assertNull(row.actorUserId)
        assertEquals(approver, row.approvedBy)
    }

    @Test
    fun `an empty change writes nothing`() {
        val entityId = uuidV7()
        tx.execute { recorder.record(change(entityId, emptyList())) }
        assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
    }

    @Test
    fun `a free-text name is refused and writes no row`() {
        val entityId = uuidV7()
        assertFailsWith<IllegalArgumentException> {
            tx.execute { recorder.record(change(entityId, listOf(ColumnChange.added("a b", 1)))) }
        }
        assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
    }

    private fun change(
        entityId: UUID,
        columns: List<ColumnChange>,
    ): ConfigurationChange =
        ConfigurationChange(
            organisationId = PlatformOrganisation.ID,
            actorId = actor,
            module = "lifecycle",
            entityType = "TEST_ENTITY",
            entityId = entityId,
            tableAffected = "test_table",
            columns = columns,
        )
}

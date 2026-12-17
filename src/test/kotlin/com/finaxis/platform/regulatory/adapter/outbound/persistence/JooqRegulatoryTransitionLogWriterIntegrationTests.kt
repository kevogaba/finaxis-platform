package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.common.transitions.TransitionLogWriter
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.DIGEST
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.MAKER
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [JooqRegulatoryTransitionLogWriter] against PostgreSQL as the application role (#503, `V59`):
 * it is the one writer that owns the pack-version aggregate, a transition the shared repository
 * dispatches to it reads back in order with its metadata, and an actor that is not a UUID is
 * refused rather than stored as nobody.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryTransitionLogWriterIntegrationTests(
    private val repository: TransitionLogRepository,
    private val reader: RegulatoryPackVersionTransitionLog,
    private val writers: List<TransitionLogWriter>,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val objectMapper = ObjectMapper()
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `exactly one writer owns the pack-version aggregate`() {
        assertEquals(1, writers.count { it.supports(RegulatoryPackVersion.AGGREGATE_TYPE) })
        assertTrue(
            writers.single { it.supports(RegulatoryPackVersion.AGGREGATE_TYPE) } is
                JooqRegulatoryTransitionLogWriter,
        )
    }

    @Test
    fun `transitions dispatched by the shared repository are read back in order with metadata`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val first = Instant.parse("2026-12-17T10:00:00Z")
        transaction {
            repository.save(
                log(versionId, "PROPOSE", MAKER.toString(), first, mapOf("parameterRevision" to 1)),
            )
        }
        transaction {
            repository.save(
                log(
                    versionId,
                    "SUBMIT",
                    MAKER.toString(),
                    first.plusSeconds(1),
                    mapOf("parameterRevision" to 1, "contentDigest" to DIGEST),
                ),
            )
        }

        val entries = reader.listForVersion(versionId)
        assertEquals(listOf("PROPOSE", "SUBMIT"), entries.map { it.transitionName })
        assertEquals(listOf("DRAFT", "PENDING_APPROVAL"), entries.map { it.statusTo })
        assertEquals(listOf("DRAFT", "DRAFT"), entries.map { it.statusFrom })
        assertEquals(MAKER, entries.first().createdBy)
        assertEquals(versionId, entries.first().packVersionId)
        assertEquals(
            objectMapper.readTree("""{"parameterRevision":1,"contentDigest":"$DIGEST"}"""),
            objectMapper.readTree(entries.last().metadataJson),
        )
        assertEquals(emptyList(), reader.listForVersion(uuidV7()))
    }

    @Test
    fun `a non-UUID actor is refused rather than stored as nobody`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)

        val failure =
            assertFailsWith<IllegalStateException> {
                transaction {
                    repository.save(
                        log(versionId, "PROPOSE", "system", Instant.parse("2026-12-17T10:00:00Z")),
                    )
                }
            }

        assertTrue("UUID actor id" in failure.message.orEmpty())
        assertEquals(emptyList(), reader.listForVersion(versionId))
    }

    private fun log(
        versionId: UUID,
        transition: String,
        actorId: String,
        createdAt: Instant,
        metadata: Map<String, Any?> = emptyMap(),
    ) = TransitionLog(
        aggregateType = RegulatoryPackVersion.AGGREGATE_TYPE,
        aggregateId = versionId.toString(),
        transition = transition,
        fromState = "DRAFT",
        toState = if (transition == "SUBMIT") "PENDING_APPROVAL" else "DRAFT",
        actorType = "USER",
        actorId = actorId,
        reason = null,
        comment = null,
        metadata = metadata,
        occurredAt = createdAt,
        createdAt = createdAt,
        correlationId = null,
        requestId = null,
    )

    private fun transaction(block: () -> Unit) {
        transactions.execute { block() }
    }
}

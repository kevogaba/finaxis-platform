package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryPackVersion
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionLifecycleChange
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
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
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [JooqRegulatoryPackVersionStore] against PostgreSQL as the application role (#503, `V59`): a
 * proposal inserts a revision-one draft that reads back whole, a lifecycle change writes only the
 * columns the grant names and a stale one writes nothing, and writing or locking needs a
 * transaction. The constraints are [RegulatoryPackSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryPackVersionStoreIntegrationTests(
    private val store: RegulatoryPackVersionStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a proposed version is a revision one draft and round-trips`() {
        val packId = fixture.insertPack().id

        val inserted =
            inTransaction {
                store.insert(newVersion(packId))
            }

        assertEquals(RegulatoryPackVersionStatus.DRAFT, inserted.status)
        assertEquals(1, inserted.parameterRevision)
        assertEquals(MAKER, inserted.proposedBy)
        assertNull(inserted.contentDigest)
        assertNull(inserted.submittedBy)
        assertNull(inserted.approvedBy)
        assertEquals(0L, inserted.rowVersion)
        assertEquals(inserted, store.findById(inserted.id))
    }

    @Test
    fun `a lifecycle change writes only granted columns and a stale one writes nothing`() {
        val packId = fixture.insertPack().id
        val draft =
            inTransaction {
                store.insert(newVersion(packId))
            }
        val submittedAt = OffsetDateTime.parse("2026-12-17T10:00:00Z")

        val submitted =
            inTransaction {
                val locked = assertNotNull(store.lockForUpdate(draft.id))
                store.updateLifecycle(
                    locked,
                    RegulatoryPackVersionLifecycleChange.from(locked, MAKER).copy(
                        status = RegulatoryPackVersionStatus.PENDING_APPROVAL,
                        parameterRevision = 2,
                        contentDigest = DIGEST,
                        submittedBy = MAKER,
                        submittedAt = submittedAt,
                    ),
                )
            }

        assertNotNull(submitted)
        assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, submitted.status)
        assertEquals(2, submitted.parameterRevision)
        assertEquals(DIGEST, submitted.contentDigest)
        assertEquals(submittedAt.toInstant(), submitted.submittedAt?.toInstant())
        assertEquals(1L, submitted.rowVersion)
        assertEquals(draft.effectiveFrom, submitted.effectiveFrom)
        assertEquals(draft.changeSummary, submitted.changeSummary)

        val stale =
            transactions.execute {
                store.updateLifecycle(
                    draft,
                    RegulatoryPackVersionLifecycleChange.from(draft, MAKER).copy(
                        status = RegulatoryPackVersionStatus.CANCELLED,
                        statusReason = "Withdrawn",
                    ),
                )
            }

        assertNull(stale)
        assertEquals(submitted, store.findById(draft.id))
    }

    @Test
    fun `writing and locking need a transaction`() {
        val packId = fixture.insertPack().id

        assertFailsWith<IllegalStateException> {
            store.insert(newVersion(packId, summary = "x"))
        }
        assertFailsWith<IllegalStateException> {
            store.lockForUpdate(uuidV7())
        }
        val draft = inTransaction { store.insert(newVersion(packId, summary = "Second")) }
        assertFailsWith<IllegalStateException> {
            store.updateLifecycle(
                draft,
                RegulatoryPackVersionLifecycleChange.from(draft, MAKER).copy(
                    status = RegulatoryPackVersionStatus.CANCELLED,
                    statusReason = "Withdrawn",
                ),
            )
        }
    }

    private fun newVersion(
        packId: UUID,
        summary: String = "First",
    ) = NewRegulatoryPackVersion(packId, 1, LocalDate.of(2027, 1, 1), summary, MAKER)

    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })
}

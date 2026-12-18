package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryPackVersion
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraint
import com.finaxis.platform.regulatory.application.packs.PackVersionConstraintViolation
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionLifecycleChange
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.CHECKER
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.DIGEST
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.MAKER
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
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

    @Test
    fun `the next version number is one for a new pack and follows the highest of any status`() {
        val packId = fixture.insertPack(marketCode = XA).id
        assertEquals(1, store.nextVersionNumber(packId))

        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                RegulatoryPackVersionStatus.CANCELLED,
            ),
        )
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 2, effectiveFrom = XA_FROM).asStatus(
                RegulatoryPackVersionStatus.REJECTED,
            ),
        )

        assertEquals(3, store.nextVersionNumber(packId))
    }

    @Test
    fun `the open version is the pending one and none once it is approved`() {
        val packId = fixture.insertPack(marketCode = XA).id
        assertNull(store.findOpenVersion(packId))

        val draft = inTransaction { store.insert(newVersionFor(packId)) }
        assertEquals(draft, store.findOpenVersion(packId))

        inTransaction {
            val locked = assertNotNull(store.lockForUpdate(draft.id))
            store.updateLifecycle(locked, approval(locked))
        }

        assertNull(store.findOpenVersion(packId))
    }

    @Test
    fun `the latest approved version is locked and superseded versions are ignored`() {
        val packId = fixture.insertPack(marketCode = XA).id
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                RegulatoryPackVersionStatus.SUPERSEDED,
            ),
        )
        val latest =
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 2, effectiveFrom = XA_FROM.plusYears(1)).asStatus(
                    RegulatoryPackVersionStatus.APPROVED,
                ),
            )

        val locked = inTransaction { store.lockLatestApproved(packId) }

        assertEquals(latest, locked?.id)
        val otherPack = fixture.insertPack(marketCode = XA).id
        assertNull(transactions.execute { store.lockLatestApproved(otherPack) })
    }

    @Test
    fun `a second open version of one pack throws OPEN_VERSION_EXISTS`() {
        val packId = fixture.insertPack(marketCode = XA).id
        inTransaction { store.insert(newVersionFor(packId)) }

        val violation =
            assertFailsWith<PackVersionConstraintViolation> {
                inTransaction { store.insert(newVersionFor(packId, versionNumber = 2)) }
            }

        assertEquals(PackVersionConstraint.OPEN_VERSION_EXISTS, violation.constraint)
    }

    @Test
    fun `a taken version number throws NUMBER_TAKEN`() {
        val packId = fixture.insertPack(marketCode = XA).id
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                RegulatoryPackVersionStatus.CANCELLED,
            ),
        )

        val violation =
            assertFailsWith<PackVersionConstraintViolation> {
                inTransaction { store.insert(newVersionFor(packId)) }
            }

        assertEquals(PackVersionConstraint.NUMBER_TAKEN, violation.constraint)
    }

    @Test
    fun `an approval over an approved window throws DATES_OVERLAP`() {
        val packId = fixture.insertPack(marketCode = XA).id
        fixture.insertVersion(
            packId,
            VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                RegulatoryPackVersionStatus.APPROVED,
            ),
        )
        val draft =
            inTransaction {
                store.insert(newVersionFor(packId, versionNumber = 2, from = XA_FROM.plusMonths(6)))
            }

        val violation =
            assertFailsWith<PackVersionConstraintViolation> {
                inTransaction {
                    val locked = assertNotNull(store.lockForUpdate(draft.id))
                    store.updateLifecycle(locked, approval(locked))
                }
            }

        assertEquals(PackVersionConstraint.DATES_OVERLAP, violation.constraint)
    }

    @Test
    fun `an approved version may only be superseded and keeps its content`() {
        val packId = fixture.insertPack(marketCode = XA).id
        val approved =
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                    RegulatoryPackVersionStatus.APPROVED,
                ),
            )
        val current = assertNotNull(inTransaction { store.lockForUpdate(approved) })

        assertFailsWith<IllegalStateException> {
            inTransaction {
                store.updateLifecycle(
                    current,
                    RegulatoryPackVersionLifecycleChange.from(current, CHECKER).copy(
                        parameterRevision = 2,
                    ),
                )
            }
        }
        assertEquals(current, store.findById(approved))

        val superseded =
            inTransaction {
                store.updateLifecycle(
                    current,
                    RegulatoryPackVersionLifecycleChange.from(current, CHECKER).copy(
                        status = RegulatoryPackVersionStatus.SUPERSEDED,
                        effectiveTo = XA_FROM.plusMonths(6),
                    ),
                )
            }

        assertEquals(RegulatoryPackVersionStatus.SUPERSEDED, superseded?.status)
        assertEquals(XA_FROM.plusMonths(6), superseded?.effectiveTo)
    }

    @Test
    fun `a supersession that also alters another column of an approved version is refused`() {
        val packId = fixture.insertPack(marketCode = XA).id
        val approved =
            fixture.insertVersion(
                packId,
                VersionRow(versionNumber = 1, effectiveFrom = XA_FROM).asStatus(
                    RegulatoryPackVersionStatus.APPROVED,
                ),
            )
        val current = assertNotNull(inTransaction { store.lockForUpdate(approved) })

        assertFailsWith<IllegalStateException> {
            inTransaction {
                store.updateLifecycle(
                    current,
                    RegulatoryPackVersionLifecycleChange.from(current, CHECKER).copy(
                        status = RegulatoryPackVersionStatus.SUPERSEDED,
                        effectiveTo = XA_FROM.plusMonths(6),
                        statusReason = "Superseded and reworded",
                    ),
                )
            }
        }
        assertEquals(current, store.findById(approved))
    }

    @Test
    fun `a superseded, rejected or cancelled version is immutable`() {
        val packId = fixture.insertPack(marketCode = XA).id
        val statuses =
            listOf(
                RegulatoryPackVersionStatus.SUPERSEDED,
                RegulatoryPackVersionStatus.REJECTED,
                RegulatoryPackVersionStatus.CANCELLED,
            )
        statuses.forEachIndexed { index, status ->
            val id =
                fixture.insertVersion(
                    packId,
                    VersionRow(
                        versionNumber = index + 1,
                        effectiveFrom = XA_FROM.plusYears(index.toLong()),
                    ).asStatus(status),
                )
            val current = assertNotNull(store.findById(id))

            assertFailsWith<IllegalStateException> {
                inTransaction {
                    store.updateLifecycle(
                        current,
                        RegulatoryPackVersionLifecycleChange.from(current, CHECKER).copy(
                            statusReason = "Changed",
                        ),
                    )
                }
            }
            assertEquals(current, store.findById(id))
        }
    }

    /** The approval of [draft]: the checker approves a version submitted by the maker. */
    private fun approval(draft: RegulatoryPackVersion): RegulatoryPackVersionLifecycleChange {
        val now = OffsetDateTime.parse("2026-12-17T10:00:00Z")
        return RegulatoryPackVersionLifecycleChange.from(draft, CHECKER).copy(
            status = RegulatoryPackVersionStatus.APPROVED,
            contentDigest = DIGEST,
            submittedBy = MAKER,
            submittedAt = now,
            approvedBy = CHECKER,
            approvedAt = now,
        )
    }

    private fun newVersionFor(
        packId: UUID,
        versionNumber: Int = 1,
        from: LocalDate = XA_FROM,
    ) = NewRegulatoryPackVersion(packId, versionNumber, from, "Market version", MAKER)

    private fun newVersion(
        packId: UUID,
        summary: String = "First",
    ) = NewRegulatoryPackVersion(packId, 1, LocalDate.of(2027, 1, 1), summary, MAKER)

    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })

    private companion object {
        /** The market reserved for this class (its effective dates fall in 2041). */
        const val XA = "XA"

        /** The first day of the 2041 window the tests of market [XA] govern. */
        val XA_FROM: LocalDate = LocalDate.of(2041, 1, 1)
    }
}

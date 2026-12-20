package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The store-level guards of a pack version (#509, decision L), which refuse a write the lifecycle
 * never makes even when a caller reaches the port directly: an approved version may only move to
 * `SUPERSEDED` with its end date, a terminal version is not written at all, and no parameter may
 * join a version that is not in preparation. Each refusal is asserted by its message. The refusals
 * run in a rolled-back transaction, so the planted rows never persist; one positive case shows the
 * supersession the guard does admit.
 *
 * The application-role immutability is in [PackVersionImmutabilityIntegrationTests]. Market `XH`,
 * effective from 2047 (decision P). The packs use fixed licence classes (`P5H` and a label) and the
 * regulator `R5H`, not the counter-built classes decision P describes: the labels are unique within
 * this file, and the planted rows never persist.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionStoreGuardIntegrationTests(
    private val versions: RegulatoryPackVersionStore,
    private val parameters: RegulatoryParameterStore,
    private val transactions: TransactionTemplate,
    database: IsolatedPostgresDatabase,
) {
    private val schema = RegulatorySchemaFixture(database.ownerDsl, database.ownerDsl)

    @Test
    fun `an approved version cannot be re-pointed at a new parameter revision`() {
        val id = planted("XH-A", RegulatoryPackVersionStatus.APPROVED)
        val actor = uuidV7()

        transactions.execute { status ->
            val approved = checkNotNull(versions.findById(id))
            val change =
                RegulatoryPackVersionLifecycleChange
                    .from(approved, actor)
                    .copy(parameterRevision = 2)
            assertEquals(
                notPreparation("APPROVED"),
                guardMessage { versions.updateLifecycle(approved, change) },
            )
            status.setRollbackOnly()
        }
    }

    @Test
    fun `an approved version cannot move to any status but SUPERSEDED`() {
        val id = planted("XH-B", RegulatoryPackVersionStatus.APPROVED)
        val actor = uuidV7()

        transactions.execute { status ->
            val approved = checkNotNull(versions.findById(id))
            val change =
                RegulatoryPackVersionLifecycleChange.from(approved, actor).copy(
                    status = RegulatoryPackVersionStatus.CANCELLED,
                    statusReason = "Withdrawn",
                )
            assertEquals(
                notPreparation("APPROVED"),
                guardMessage { versions.updateLifecycle(approved, change) },
            )
            status.setRollbackOnly()
        }
    }

    @Test
    fun `an approved version is superseded only by the approval of its successor`() {
        val packId =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = "P5HSUC"),
            )
        val id =
            schema.insertVersion(
                packId,
                VersionRow(effectiveFrom = FROM).asStatus(RegulatoryPackVersionStatus.APPROVED),
            )
        val successor =
            schema.insertVersion(
                packId,
                VersionRow(
                    versionNumber = 2,
                    effectiveFrom = FROM.plusMonths(6),
                    proposedBy = RegulatorySchemaFixture.MAKER,
                ).asStatus(RegulatoryPackVersionStatus.PENDING_APPROVAL),
            )
        val actor = uuidV7()

        transactions.execute { status ->
            val approved = checkNotNull(versions.findById(id))
            val change =
                RegulatoryPackVersionLifecycleChange.from(approved, actor).copy(
                    status = RegulatoryPackVersionStatus.SUPERSEDED,
                    effectiveTo = FROM.plusMonths(5),
                )
            assertEquals(
                notPreparation("APPROVED"),
                guardMessage { versions.updateLifecycle(approved, change) },
            )
            // The approval closes the predecessor the day before the successor starts.
            val pending = checkNotNull(versions.findById(successor))
            val approvedSuccessor =
                checkNotNull(versions.approve(pending, approved, actor, OffsetDateTime.now()))
            assertEquals(RegulatoryPackVersionStatus.APPROVED, approvedSuccessor.status)
            val closed = checkNotNull(versions.findById(id))
            assertEquals(RegulatoryPackVersionStatus.SUPERSEDED, closed.status)
            assertEquals(FROM.plusMonths(6).minusDays(1), closed.effectiveTo)
            status.setRollbackOnly()
        }
    }

    @Test
    fun `a superseded, rejected or cancelled version refuses every change`() {
        val actor = uuidV7()
        val terminal =
            listOf(
                RegulatoryPackVersionStatus.SUPERSEDED,
                RegulatoryPackVersionStatus.REJECTED,
                RegulatoryPackVersionStatus.CANCELLED,
            )

        terminal.forEachIndexed { index, status ->
            val id = planted("XH-T$index", status)

            transactions.execute { tx ->
                val current = checkNotNull(versions.findById(id))
                val changes =
                    listOf(
                        RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                            status = RegulatoryPackVersionStatus.CANCELLED,
                            statusReason = "Changed",
                        ),
                        RegulatoryPackVersionLifecycleChange
                            .from(current, actor)
                            .copy(parameterRevision = 2),
                        RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                            status = RegulatoryPackVersionStatus.SUPERSEDED,
                            effectiveTo = FROM.minusDays(1),
                        ),
                    )
                val expected = notPreparation(status.name)
                for (change in changes) {
                    assertEquals(
                        expected,
                        guardMessage { versions.updateLifecycle(current, change) },
                    )
                }
                tx.setRollbackOnly()
            }
        }
    }

    @Test
    fun `no parameter joins a version that is in any status but preparation`() {
        val cases =
            listOf(
                "XH-C" to RegulatoryPackVersionStatus.APPROVED,
                "XH-F" to RegulatoryPackVersionStatus.PENDING_APPROVAL,
            )

        for ((label, status) in cases) {
            val id = planted(label, status)

            transactions.execute { tx ->
                val refused = guardMessage { parameters.insertAll(listOf(parameter(id, 2))) }
                assertEquals(PREPARATION_GUARD, refused, "a parameter of a $status version")
                tx.setRollbackOnly()
            }
        }
    }

    @Test
    fun `a lifecycle write outside a transaction is refused before it reaches the database`() {
        val id = planted("XH-D", RegulatoryPackVersionStatus.APPROVED)
        val approved = checkNotNull(versions.findById(id))
        val change = RegulatoryPackVersionLifecycleChange.from(approved, uuidV7())

        val message = guardMessage { versions.updateLifecycle(approved, change) }
        assertTrue(
            message.contains("requires an active transaction"),
            "the refusal names the missing transaction: $message",
        )
    }

    /** The refusal of a preparation act on a version in [status]. */
    private fun notPreparation(status: String): String =
        "A regulatory pack version in $status is not written by a preparation act."

    /** Runs [write], which must throw the guard's [IllegalStateException]; returns its message. */
    private fun guardMessage(write: () -> Any?): String =
        assertFailsWith<IllegalStateException> { write() }.message.orEmpty()

    /** Plants a version of [status] of a fresh pack, as the owner; returns its id. */
    private fun planted(
        label: String,
        status: RegulatoryPackVersionStatus,
    ): UUID {
        val licenceClass = "P5H$label".replace("-", "")
        val packId =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        val id = schema.insertVersion(packId, VersionRow(effectiveFrom = FROM).asStatus(status))
        schema.insertParameter(id)
        return id
    }

    private fun parameter(
        versionId: UUID,
        revision: Int,
    ): NewRegulatoryParameter =
        NewRegulatoryParameter(
            packVersionId = versionId,
            parameterRevision = revision,
            parameterKey = "default_language",
            valueType = RegulatoryParameterValueType.LANGUAGE,
            valueJson = "\"en\"",
            sourceCitation = "ADR 0060 D12",
            createdBy = uuidV7(),
        )

    private companion object {
        const val MARKET = "XH"
        const val REGULATOR = "R5H"
        const val PREPARATION_GUARD = "A regulatory parameter is recorded only for a DRAFT version."
        val FROM: LocalDate = LocalDate.of(2047, 1, 1)
    }
}

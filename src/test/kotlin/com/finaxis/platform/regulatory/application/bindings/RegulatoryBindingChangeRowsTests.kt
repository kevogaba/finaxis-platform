package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeKind
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingAuditActions
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The configuration change rows of a tenant's regulatory binding (#512, decision N): an insertion
 * adds its pack and status, a transition modifies its status and adds or modifies its window dates,
 * an approval or a rejection names its checker, and no row carries a decision reason.
 */
class RegulatoryBindingChangeRowsTests {
    private val recorder = CapturingConfigurationChangeRecorder()
    private val rows = RegulatoryBindingChangeRows(recorder)
    private val organisation = uuidV7()
    private val actor = uuidV7()
    private val packId = uuidV7()

    @Test
    fun `an insertion adds its pack and status, and the window date it was requested with`() {
        val binding = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = FROM)

        rows.added(actor, binding)

        val change = recorder.changes.single()
        assertEquals(organisation, change.organisationId)
        assertEquals(actor, change.actorId)
        assertEquals("regulatory", change.module)
        assertEquals(RegulatoryBindingAuditActions.ENTITY_TYPE, change.entityType)
        assertEquals(binding.id, change.entityId)
        assertEquals("organisation_regulatory_binding", change.tableAffected)
        assertNull(change.approvedBy)
        assertEquals(
            listOf("pack_id", "status", "effective_from"),
            change.columns.map { it.column },
        )
        assertTrue(change.columns.all { it.kind == ConfigurationChangeKind.ADD })
        assertEquals(packId.toString(), change.columns[0].newValue)
        assertEquals("PENDING_APPROVAL", change.columns[1].newValue)
    }

    @Test
    fun `an insertion with no window date writes no date row`() {
        rows.added(actor, binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = null))

        assertEquals(
            listOf("pack_id", "status"),
            recorder.changes
                .single()
                .columns
                .map { it.column },
        )
    }

    @Test
    fun `an approval of an initial binding modifies its status and adds its start date`() {
        val before = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = null)
        val after = before.copy(status = RegulatoryBindingStatus.ACTIVE, effectiveFrom = FROM)

        rows.transitioned(actor, before, after, approvedBy = actor)

        val change = recorder.changes.single()
        assertEquals(actor, change.approvedBy)
        assertEquals(before.id, change.entityId)
        val status = change.column("status")
        assertEquals(ConfigurationChangeKind.MODIFY, status.kind)
        assertEquals("PENDING_APPROVAL", status.oldValue)
        assertEquals("ACTIVE", status.newValue)
        val from = change.column("effective_from")
        assertEquals(ConfigurationChangeKind.ADD, from.kind)
        assertEquals("01-01-2053", from.newValue)
        assertEquals(2, change.columns.size)
    }

    @Test
    fun `the predecessor's end modifies its status and its effective to`() {
        val before = binding(status = RegulatoryBindingStatus.ACTIVE, from = FROM)
        val after =
            before.copy(
                status = RegulatoryBindingStatus.ENDED,
                effectiveTo = LocalDate.of(2053, 6, 30),
            )

        rows.transitioned(actor, before, after, approvedBy = actor)

        val change = recorder.changes.single()
        assertEquals(before.id, change.entityId)
        assertEquals("ENDED", change.column("status").newValue)
        val to = change.column("effective_to")
        assertEquals(ConfigurationChangeKind.MODIFY, to.kind)
        assertNull(to.oldValue)
        assertEquals("30-06-2053", to.newValue)
        assertEquals(2, change.columns.size)
    }

    @Test
    fun `a rejection modifies only its status and names its checker`() {
        val before = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = null)
        val after = before.copy(status = RegulatoryBindingStatus.REJECTED)

        rows.transitioned(actor, before, after, approvedBy = actor)

        val change = recorder.changes.single()
        assertEquals(actor, change.approvedBy)
        assertEquals(listOf("status"), change.columns.map { it.column })
        assertEquals("REJECTED", change.column("status").newValue)
    }

    @Test
    fun `a withdrawal names no checker`() {
        val before = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = null)
        val after = before.copy(status = RegulatoryBindingStatus.WITHDRAWN)

        rows.transitioned(actor, before, after, approvedBy = null)

        assertNull(recorder.changes.single().approvedBy)
    }

    @Test
    fun `a transition that changes nothing writes no row`() {
        val binding = binding(status = RegulatoryBindingStatus.ACTIVE, from = FROM)

        rows.transitioned(actor, binding, binding, approvedBy = actor)

        assertTrue(recorder.changes.isEmpty())
    }

    @Test
    fun `comparing two different bindings is refused before any row is written`() {
        val one = binding(status = RegulatoryBindingStatus.ACTIVE, from = FROM)
        val other = binding(status = RegulatoryBindingStatus.ENDED, from = FROM)

        assertThrows<IllegalArgumentException> {
            rows.transitioned(actor, one, other, approvedBy = actor)
        }

        assertTrue(recorder.changes.isEmpty())
    }

    @Test
    fun `no row names a decision reason`() {
        val before = binding(status = RegulatoryBindingStatus.PENDING_APPROVAL, from = null)
        rows.added(actor, before)
        rows.transitioned(
            actor,
            before,
            before.copy(status = RegulatoryBindingStatus.REJECTED),
            approvedBy = actor,
        )

        val columns = recorder.changes.flatMap { it.columns }.map(ColumnChange::column)
        assertTrue("decision_reason" !in columns)
        assertTrue(columns.all { it in KNOWN_COLUMNS })
    }

    private fun ConfigurationChange.column(name: String): ColumnChange =
        columns.single { it.column == name }

    private fun binding(
        status: RegulatoryBindingStatus,
        from: LocalDate?,
    ): OrganisationRegulatoryBinding =
        OrganisationRegulatoryBinding(
            id = uuidV7(),
            organisationId = organisation,
            packId = packId,
            effectiveFrom = from,
            effectiveTo = null,
            status = status,
            requestedBy = actor,
            approvedBy = null,
            decidedAt = null,
            rowVersion = 0,
        )

    private companion object {
        val FROM: LocalDate = LocalDate.of(2053, 1, 1)
        val KNOWN_COLUMNS = setOf("pack_id", "status", "effective_from", "effective_to")
    }
}

/** Keeps every change row in memory, in the order the writer emitted it. */
private class CapturingConfigurationChangeRecorder : ConfigurationChangeRecorder {
    val changes = mutableListOf<ConfigurationChange>()

    override fun record(change: ConfigurationChange) {
        changes.add(change)
    }
}

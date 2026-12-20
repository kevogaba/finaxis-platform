package com.finaxis.platform.regulatory.domain

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionNotAllowedException
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_AMEND
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_APPROVE
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_PROPOSE
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_REJECT
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_RETURN
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_SUBMIT
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_SUPERSEDE
import com.finaxis.platform.regulatory.domain.RegulatoryAuditActions.PACK_VERSION_WITHDRAW
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RegulatoryPackVersionLifecycleTests {
    private val graph = RegulatoryPackVersionLifecycle.GRAPH

    @Test
    fun `the graph declares exactly the eight W1 edges`() {
        val edges =
            graph.definitions().map { Triple(it.transition, it.from, it.to) }.toSet()

        assertEquals(
            setOf(
                Triple(RegulatoryPackVersionTransition.PROPOSE, DRAFT, DRAFT),
                Triple(RegulatoryPackVersionTransition.AMEND, DRAFT, DRAFT),
                Triple(RegulatoryPackVersionTransition.SUBMIT, DRAFT, PENDING),
                Triple(RegulatoryPackVersionTransition.WITHDRAW, DRAFT, CANCELLED),
                Triple(RegulatoryPackVersionTransition.RETURN, PENDING, DRAFT),
                Triple(RegulatoryPackVersionTransition.REJECT, PENDING, REJECTED),
                Triple(RegulatoryPackVersionTransition.APPROVE, PENDING, APPROVED),
                Triple(RegulatoryPackVersionTransition.SUPERSEDE, APPROVED, SUPERSEDED),
            ),
            edges,
        )
        assertEquals(RegulatoryPackVersionTransition.entries.size, graph.definitions().size)
    }

    @Test
    fun `submit is refused from pending approval and approve from draft`() {
        assertFailsWith<TransitionNotAllowedException> {
            graph.requireDefinition(PENDING, RegulatoryPackVersionTransition.SUBMIT)
        }
        assertFailsWith<TransitionNotAllowedException> {
            graph.requireDefinition(DRAFT, RegulatoryPackVersionTransition.APPROVE)
        }
        assertTrue(!graph.isAllowed(DRAFT, RegulatoryPackVersionTransition.SUPERSEDE))
    }

    @Test
    fun `isAllowed agrees with the edge set for every state and every transition`() {
        val edges = graph.definitions().map { Triple(it.transition, it.from, it.to) }

        for (state in RegulatoryPackVersionStatus.entries) {
            for (transition in RegulatoryPackVersionTransition.entries) {
                val declared = edges.any { (name, from, _) -> name == transition && from == state }

                assertEquals(
                    declared,
                    graph.isAllowed(state, transition),
                    "$transition from $state",
                )
            }
        }
    }

    @Test
    fun `no transition leaves a terminal state`() {
        for (state in listOf(REJECTED, CANCELLED, SUPERSEDED)) {
            for (transition in RegulatoryPackVersionTransition.entries) {
                assertFailsWith<TransitionNotAllowedException>(
                    "$transition from $state",
                ) { graph.requireDefinition(state, transition) }
            }
        }
    }

    @Test
    fun `the audit action constants name the derived actions of each transition`() {
        val constants =
            listOf(
                RegulatoryPackVersionTransition.PROPOSE to PACK_VERSION_PROPOSE,
                RegulatoryPackVersionTransition.AMEND to PACK_VERSION_AMEND,
                RegulatoryPackVersionTransition.SUBMIT to PACK_VERSION_SUBMIT,
                RegulatoryPackVersionTransition.WITHDRAW to PACK_VERSION_WITHDRAW,
                RegulatoryPackVersionTransition.RETURN to PACK_VERSION_RETURN,
                RegulatoryPackVersionTransition.REJECT to PACK_VERSION_REJECT,
                RegulatoryPackVersionTransition.APPROVE to PACK_VERSION_APPROVE,
                RegulatoryPackVersionTransition.SUPERSEDE to PACK_VERSION_SUPERSEDE,
            )

        for ((transition, action) in constants) {
            assertEquals("regulatory_pack_version.${transition.name.lowercase()}", action)
        }
    }

    @Test
    fun `the aggregate is identified by its version`() {
        val versionId = uuidV7()
        val aggregate = RegulatoryPackVersionAggregate(versionId, DRAFT)

        assertEquals(versionId.toString(), aggregate.aggregateId)
        assertEquals("REGULATORY_PACK_VERSION", aggregate.aggregateType)
        assertEquals(DRAFT, aggregate.state)
    }

    private companion object {
        val DRAFT = RegulatoryPackVersionStatus.DRAFT
        val PENDING = RegulatoryPackVersionStatus.PENDING_APPROVAL
        val APPROVED = RegulatoryPackVersionStatus.APPROVED
        val REJECTED = RegulatoryPackVersionStatus.REJECTED
        val CANCELLED = RegulatoryPackVersionStatus.CANCELLED
        val SUPERSEDED = RegulatoryPackVersionStatus.SUPERSEDED
    }
}

package com.finaxis.platform.member.domain

import com.finaxis.platform.common.transitions.TransitionException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The whole W1 matrix of ADR 0062: every state with every transition, legal or not. */
class MemberLifecycleTests {
    private val legal =
        listOf(
            Triple(
                MemberTransition.SUBMIT,
                MemberStatus.DRAFT,
                MemberStatus.SUBMITTED,
            ),
            Triple(
                MemberTransition.WITHDRAW,
                MemberStatus.DRAFT,
                MemberStatus.WITHDRAWN,
            ),
            Triple(
                MemberTransition.VERIFY,
                MemberStatus.SUBMITTED,
                MemberStatus.UNDER_REVIEW,
            ),
            Triple(
                MemberTransition.RETURN_UNVERIFIED,
                MemberStatus.SUBMITTED,
                MemberStatus.DRAFT,
            ),
            Triple(
                MemberTransition.RETURN,
                MemberStatus.UNDER_REVIEW,
                MemberStatus.DRAFT,
            ),
            Triple(
                MemberTransition.REJECT,
                MemberStatus.UNDER_REVIEW,
                MemberStatus.REJECTED,
            ),
            Triple(
                MemberTransition.APPROVE,
                MemberStatus.UNDER_REVIEW,
                MemberStatus.APPROVED,
            ),
            Triple(
                MemberTransition.ADMIT,
                MemberStatus.APPROVED,
                MemberStatus.ACTIVE,
            ),
            Triple(
                MemberTransition.WITHDRAW_APPROVED,
                MemberStatus.APPROVED,
                MemberStatus.WITHDRAWN,
            ),
            Triple(
                MemberTransition.MARK_DORMANT,
                MemberStatus.ACTIVE,
                MemberStatus.DORMANT,
            ),
            Triple(
                MemberTransition.REACTIVATE,
                MemberStatus.DORMANT,
                MemberStatus.ACTIVE,
            ),
            Triple(
                MemberTransition.SUSPEND,
                MemberStatus.ACTIVE,
                MemberStatus.SUSPENDED,
            ),
            Triple(
                MemberTransition.LIFT_SUSPENSION,
                MemberStatus.SUSPENDED,
                MemberStatus.ACTIVE,
            ),
            Triple(
                MemberTransition.REQUEST_EXIT,
                MemberStatus.ACTIVE,
                MemberStatus.EXITING,
            ),
            Triple(
                MemberTransition.REQUEST_EXIT_DORMANT,
                MemberStatus.DORMANT,
                MemberStatus.EXITING,
            ),
            Triple(
                MemberTransition.REQUEST_EXIT_SUSPENDED,
                MemberStatus.SUSPENDED,
                MemberStatus.EXITING,
            ),
            Triple(
                MemberTransition.WITHDRAW_EXIT_TO_ACTIVE,
                MemberStatus.EXITING,
                MemberStatus.ACTIVE,
            ),
            Triple(
                MemberTransition.WITHDRAW_EXIT_TO_DORMANT,
                MemberStatus.EXITING,
                MemberStatus.DORMANT,
            ),
            Triple(
                MemberTransition.WITHDRAW_EXIT_TO_SUSPENDED,
                MemberStatus.EXITING,
                MemberStatus.SUSPENDED,
            ),
            Triple(
                MemberTransition.COMPLETE_EXIT,
                MemberStatus.EXITING,
                MemberStatus.EXITED,
            ),
            Triple(
                MemberTransition.IMPORT_ACTIVE,
                MemberStatus.DRAFT,
                MemberStatus.ACTIVE,
            ),
            Triple(
                MemberTransition.IMPORT_DORMANT,
                MemberStatus.DRAFT,
                MemberStatus.DORMANT,
            ),
            Triple(
                MemberTransition.IMPORT_EXITED,
                MemberStatus.DRAFT,
                MemberStatus.EXITED,
            ),
        )

    @Test
    fun `the matrix holds exactly the legal pairs`() {
        assertEquals(MemberTransition.entries.toSet(), legal.map { it.first }.toSet())
        for (state in MemberStatus.entries) {
            for (transition in MemberTransition.entries) {
                val target = legal.firstOrNull { it.first == transition && it.second == state }
                if (target == null) {
                    assertFalse(
                        MemberLifecycle.GRAPH.isAllowed(state, transition),
                        "$transition from $state",
                    )
                    assertFailsWith<TransitionException>("$transition from $state") {
                        MemberLifecycle.GRAPH.requireDefinition(state, transition)
                    }
                } else {
                    assertTrue(MemberLifecycle.GRAPH.isAllowed(state, transition))
                    assertEquals(
                        target.third,
                        MemberLifecycle.GRAPH.requireDefinition(state, transition).to,
                        "$transition from $state",
                    )
                }
            }
        }
    }

    @Test
    fun `rejected, withdrawn and exited are terminal and nothing else is`() {
        val terminal =
            MemberStatus.entries.filter {
                MemberLifecycle.GRAPH.allowedTransitionsFrom(it).isEmpty()
            }

        assertEquals(
            listOf(MemberStatus.EXITED, MemberStatus.REJECTED, MemberStatus.WITHDRAWN),
            terminal,
        )
    }

    @Test
    fun `the aggregate is the member`() {
        val id = UUID.randomUUID()
        val aggregate = MemberAggregate(id, MemberStatus.DRAFT)

        assertEquals(id.toString(), aggregate.aggregateId)
        assertEquals("MEMBER", aggregate.aggregateType)
    }
}

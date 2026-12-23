package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionNotAllowedException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The account-mapping-set graph, asserted exhaustively (#518): five states and five transitions
 * is twenty-five pairs, of which exactly the five the ERD names are legal.
 */
class AccountMappingSetLifecycleTests {
    @Test
    fun `exactly five state and transition pairs are legal`() {
        val legal =
            AccountMappingSetStatus.entries
                .flatMap { state ->
                    AccountMappingSetTransition.entries
                        .filter { AccountMappingSetLifecycle.GRAPH.isAllowed(state, it) }
                        .map { state to it }
                }.toSet()

        assertEquals(
            setOf(
                AccountMappingSetStatus.DRAFT to AccountMappingSetTransition.SUBMIT,
                AccountMappingSetStatus.PENDING_APPROVAL to AccountMappingSetTransition.APPROVE,
                AccountMappingSetStatus.PENDING_APPROVAL to AccountMappingSetTransition.RETURN,
                AccountMappingSetStatus.DRAFT to AccountMappingSetTransition.CANCEL,
                AccountMappingSetStatus.APPROVED to AccountMappingSetTransition.RETIRE,
            ),
            legal,
            "the other twenty pairs must be rejected",
        )
    }

    @Test
    fun `an approved set is never edited or returned, only retired`() {
        assertEquals(
            setOf(AccountMappingSetTransition.RETIRE),
            AccountMappingSetLifecycle.GRAPH
                .allowedTransitionsFrom(AccountMappingSetStatus.APPROVED)
                .map { it.transition }
                .toSet(),
        )
    }

    @Test
    fun `retired and cancelled are terminal`() {
        assertEquals(
            emptyList(),
            AccountMappingSetLifecycle.GRAPH.allowedTransitionsFrom(
                AccountMappingSetStatus.RETIRED,
            ),
        )
        assertEquals(
            emptyList(),
            AccountMappingSetLifecycle.GRAPH.allowedTransitionsFrom(
                AccountMappingSetStatus.CANCELLED,
            ),
        )
    }

    @Test
    fun `a draft cannot be approved without being submitted`() {
        assertFailsWith<TransitionNotAllowedException> {
            AccountMappingSetLifecycle.GRAPH.requireDefinition(
                AccountMappingSetStatus.DRAFT,
                AccountMappingSetTransition.APPROVE,
            )
        }
    }
}

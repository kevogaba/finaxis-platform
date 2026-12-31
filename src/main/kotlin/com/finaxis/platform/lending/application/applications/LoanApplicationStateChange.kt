package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.lending.application.message.LoanMessages
import com.finaxis.platform.lending.domain.LoanApplicationAggregate
import com.finaxis.platform.lending.domain.LoanApplicationLifecycle
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The one place that changes the status of a loan application, with the row of its history (ADR
 * 0069 N4) and the message that tells the member of it (#617). It checks no permission and writes
 * no audit row: the service that calls it has checked the caller, locked the application and
 * records the act.
 */
@Component
class LoanApplicationStateChange(
    private val executor: TransitionExecutor,
    private val applications: LoanApplicationStore,
    private val messages: LoanMessages,
) {
    /**
     * Moves a locked application. [desired] carries what the move fixes beside the status, which
     * comes from the state machine.
     */
    fun apply(
        actorId: UUID,
        before: LoanApplication,
        transition: LoanApplicationTransition,
        desired: LoanApplication = before,
    ): LoanApplication {
        var saved = before
        executor.execute(
            TransitionExecution(
                aggregate = LoanApplicationAggregate(before.id, before.status),
                transition = transition,
                graph = LoanApplicationLifecycle.GRAPH,
                command =
                    TransitionCommand(
                        metadata =
                            mapOf(
                                "organisationId" to before.organisationId.toString(),
                                "branchId" to before.branchId.toString(),
                            ),
                    ),
                actor =
                    TransitionActor(
                        type = if (SystemActor.isSystemActor(actorId)) "SYSTEM" else "USER",
                        id = actorId.toString(),
                    ),
                persist = { aggregate ->
                    saved =
                        applications.changeStatus(
                            before,
                            desired.copy(status = aggregate.state),
                            actorId,
                        )
                    aggregate
                },
            ),
        )
        messages.moved(saved, transition)
        return saved
    }
}

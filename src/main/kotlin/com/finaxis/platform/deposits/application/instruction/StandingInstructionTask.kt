package com.finaxis.platform.deposits.application.instruction

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.deposits.DepositTenantLookup
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Carries out the standing instructions that are due once the business date has moved (#597, ADR
 * 0068 N8), each due date in a transaction of its own. A date that jumped over due dates leaves
 * none out, and one that is done is not found again.
 */
@Component
class StandingInstructionTask(
    private val instructions: StandingInstructionStore,
    private val execution: StandingInstructionExecution,
    private val transactions: PostingTransactions,
    private val tenants: DepositTenantLookup,
) : DayLeftTask {
    override val name = "deposit-standing-instructions"

    /** One instruction that fails for a reason of the system's stops no other. */
    override fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        val today = tenants.currentBusinessDate(organisationId) ?: return
        val failures = mutableListOf<Throwable>()
        var after: UUID? = null
        do {
            val due = instructions.due(organisationId, today, after, PAGE_SIZE)
            due.forEach { instruction ->
                runCatching { carryOut(organisationId, instruction) }.onFailure {
                    logger.warn(
                        "deposits.instruction_failed organisation={} instruction={} failure={}",
                        organisationId,
                        instruction.id,
                        it.javaClass.name,
                    )
                    failures += it
                }
            }
            after = due.lastOrNull()?.id
        } while (due.size == PAGE_SIZE)
        failures.firstOrNull()?.let { throw it }
    }

    private fun carryOut(
        organisationId: UUID,
        due: DueInstructionId,
    ) {
        var more = true
        while (more) {
            more =
                try {
                    inTransaction("Carrying out a standing instruction") {
                        execution.carryOut(organisationId, due.memberId, due.id)
                    }
                } catch (refusal: ApplicationException) {
                    // Not a refusal: the due date may pass on the job's next try.
                    if (refusal.code == PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw refusal
                    logger.info(
                        "deposits.instruction_refused organisation={} instruction={} code={}",
                        organisationId,
                        due.id,
                        refusal.code,
                    )
                    inTransaction("Recording a refused standing instruction") {
                        execution.refused(organisationId, due.memberId, due.id, refusal.code)
                    }
                }
        }
    }

    private fun inTransaction(
        operation: String,
        act: () -> Boolean,
    ): Boolean {
        var more = false
        transactions.run(operation) { more = act() }
        return more
    }

    private companion object {
        const val PAGE_SIZE = 200
        val logger: Logger = LoggerFactory.getLogger(StandingInstructionTask::class.java)
    }
}

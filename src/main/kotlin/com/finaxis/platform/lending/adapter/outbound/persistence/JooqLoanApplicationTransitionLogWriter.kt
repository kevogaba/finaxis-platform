package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogWriter
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION_TRANSITION_LOG
import com.finaxis.platform.lending.domain.LoanApplicationAggregate
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/**
 * The lending slice of transition-log persistence (`V140`). The tenant and the branch come from
 * the transition's metadata, which holds nothing else. A reason is never given: it is kept on the
 * application, where erasure can overwrite it. The application role may only insert and read.
 */
@Component
class JooqLoanApplicationTransitionLogWriter(
    private val dsl: DSLContext,
) : TransitionLogWriter {
    override fun supports(aggregateType: String): Boolean =
        aggregateType == LoanApplicationAggregate.AGGREGATE_TYPE

    override fun save(log: TransitionLog) {
        check(supports(log.aggregateType)) {
            "The lending module owns no transition log for ${log.aggregateType}"
        }
        check(log.metadata.keys == setOf(ORGANISATION_ID, BRANCH_ID) && log.reason == null) {
            "A loan application's transition log takes its organisation and branch only."
        }
        val actorId = UUID.fromString(log.actorId)
        val at = log.createdAt.atOffset(ZoneOffset.UTC)
        dsl
            .insertInto(LOAN_APPLICATION_TRANSITION_LOG)
            .set(LOAN_APPLICATION_TRANSITION_LOG.ORGANISATION_ID, log.id(ORGANISATION_ID))
            .set(LOAN_APPLICATION_TRANSITION_LOG.BRANCH_ID, log.id(BRANCH_ID))
            .set(LOAN_APPLICATION_TRANSITION_LOG.ENTITY_ID, UUID.fromString(log.aggregateId))
            .set(LOAN_APPLICATION_TRANSITION_LOG.TRANSITION_NAME, log.transition)
            .set(LOAN_APPLICATION_TRANSITION_LOG.STATUS_FROM, log.fromState)
            .set(LOAN_APPLICATION_TRANSITION_LOG.STATUS_TO, log.toState)
            .set(LOAN_APPLICATION_TRANSITION_LOG.CREATED_AT, at)
            .set(LOAN_APPLICATION_TRANSITION_LOG.CREATED_BY, actorId)
            .set(LOAN_APPLICATION_TRANSITION_LOG.UPDATED_AT, at)
            .set(LOAN_APPLICATION_TRANSITION_LOG.UPDATED_BY, actorId)
            .execute()
    }

    private fun TransitionLog.id(key: String): UUID =
        UUID.fromString(metadata.getValue(key) as String)

    private companion object {
        const val ORGANISATION_ID = "organisationId"
        const val BRANCH_ID = "branchId"
    }
}

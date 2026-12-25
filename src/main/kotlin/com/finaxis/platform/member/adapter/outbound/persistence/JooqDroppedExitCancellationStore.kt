package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT_DROPPED_CANCELLATION
import com.finaxis.platform.member.application.exit.DroppedCancellationOutcome
import com.finaxis.platform.member.application.exit.DroppedExitCancellation
import com.finaxis.platform.member.application.exit.DroppedExitCancellationStore
import com.finaxis.platform.member.application.exit.MemberExit
import com.finaxis.platform.member.application.exit.PendingExitWithdrawal
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/** Cancellations of exits that did not go ahead, in PostgreSQL. */
@Component
class JooqDroppedExitCancellationStore(
    private val dsl: DSLContext,
) : DroppedExitCancellationStore {
    override fun keep(
        exit: MemberExit,
        dropped: DroppedExitCancellation,
    ) {
        val at = dropped.decidedAt.atOffset(ZoneOffset.UTC)
        val table = MEMBER_EXIT_DROPPED_CANCELLATION
        dsl
            .insertInto(table)
            .set(table.ORGANISATION_ID, exit.organisationId)
            .set(table.MEMBER_ID, exit.memberId)
            .set(table.MEMBER_EXIT_ID, exit.id)
            .set(table.OUTCOME, dropped.outcome.name)
            .set(table.REQUESTED_BY, dropped.asked.requestedBy)
            .set(table.REQUESTED_AT, dropped.asked.requestedAt.atOffset(ZoneOffset.UTC))
            .set(table.REQUEST_REASON, dropped.asked.reason)
            .set(table.DECIDED_BY, dropped.decidedBy)
            .set(table.DECIDED_AT, at)
            .set(table.REJECTION_REASON, dropped.rejectionReason)
            .set(table.CREATED_AT, at)
            .set(table.CREATED_BY, dropped.decidedBy)
            .set(table.UPDATED_AT, at)
            .set(table.UPDATED_BY, dropped.decidedBy)
            .execute()
    }

    override fun droppedCancellations(
        organisationId: UUID,
        exitIds: Collection<UUID>,
        limit: Int,
    ): Map<UUID, List<DroppedExitCancellation>> {
        val table = MEMBER_EXIT_DROPPED_CANCELLATION
        return exitIds.associateWith { exitId ->
            dsl
                .selectFrom(table)
                .where(table.ORGANISATION_ID.eq(organisationId))
                .and(table.MEMBER_EXIT_ID.eq(exitId))
                .orderBy(table.ID.desc())
                .limit(limit)
                .fetch { row ->
                    DroppedExitCancellation(
                        DroppedCancellationOutcome.valueOf(checkNotNull(row.outcome)),
                        PendingExitWithdrawal(
                            checkNotNull(row.requestedBy),
                            checkNotNull(row.requestedAt).toInstant(),
                            row.requestReason,
                        ),
                        checkNotNull(row.decidedBy),
                        checkNotNull(row.decidedAt).toInstant(),
                        row.rejectionReason,
                    )
                }
        }
    }
}

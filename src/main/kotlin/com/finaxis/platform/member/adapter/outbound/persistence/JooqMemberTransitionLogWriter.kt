package com.finaxis.platform.member.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogWriter
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_REASON
import com.finaxis.platform.member.domain.MemberAggregate
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The member module's slice of transition-log persistence (`V76`). The tenant (`organisationId`)
 * and, when the caller knows it, the home branch at the time (`branchId`) come from the
 * transition's metadata; a `SUBMIT` also records the by-law version it was submitted under
 * (`bylawVersionId`, whose fee admission charges), and an `ADMIT` that version and, when a fee was
 * posted, its journal (`journalEntryId`, `journalReference`) and the mapping set it named, if any
 * (`mappingSetId`). A move into `ACTIVE` records its business date (`businessDate`), for
 * dormancy. Only those keys are accepted: any
 * other is refused, so no free text or personal data reaches the append-only log. The table has no
 * reason column: the transition's `reason` goes to `member_transition_reason`, beside the row it
 * explains and in the same transaction, where erasure can null it.
 *
 * The application role holds `SELECT, INSERT`, so a row is append-only. An actor that is not a
 * UUID is refused: a null actor would disable a later different-actor check.
 */
@Component
class JooqMemberTransitionLogWriter(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : TransitionLogWriter {
    override fun supports(aggregateType: String): Boolean =
        aggregateType == MemberAggregate.AGGREGATE_TYPE

    override fun save(log: TransitionLog) {
        check(supports(log.aggregateType)) {
            "The member module owns no transition log for ${log.aggregateType}"
        }
        val refused = log.metadata.keys - ALLOWED_METADATA
        check(refused.isEmpty()) {
            "A member transition log takes no metadata key $refused."
        }
        val organisationId =
            UUID.fromString(
                requireNotNull(log.metadata[ORGANISATION_ID] as String?) {
                    "A member transition log needs its organisation in metadata."
                },
            )
        val actorId =
            runCatching { UUID.fromString(log.actorId) }.getOrElse {
                error("A member transition needs a UUID actor id.")
            }
        val logId =
            dsl
                .insertInto(MEMBER_TRANSITION_LOG)
                .set(MEMBER_TRANSITION_LOG.ORGANISATION_ID, organisationId)
                .set(
                    MEMBER_TRANSITION_LOG.BRANCH_ID,
                    (log.metadata[BRANCH_ID] as String?)?.let(UUID::fromString),
                ).set(MEMBER_TRANSITION_LOG.ENTITY_ID, UUID.fromString(log.aggregateId))
                .set(MEMBER_TRANSITION_LOG.TRANSITION_NAME, log.transition)
                .set(MEMBER_TRANSITION_LOG.STATUS_FROM, log.fromState)
                .set(MEMBER_TRANSITION_LOG.STATUS_TO, log.toState)
                .set(
                    MEMBER_TRANSITION_LOG.METADATA_JSONB,
                    JSONB.jsonb(objectMapper.writeValueAsString(log.metadata)),
                ).set(MEMBER_TRANSITION_LOG.CREATED_AT, log.createdAt.atOffset(ZoneOffset.UTC))
                .set(MEMBER_TRANSITION_LOG.CREATED_BY, actorId)
                .set(MEMBER_TRANSITION_LOG.UPDATED_AT, OffsetDateTime.now(clock))
                .set(MEMBER_TRANSITION_LOG.UPDATED_BY, actorId)
                .returningResult(MEMBER_TRANSITION_LOG.ID)
                .fetchSingle()
                .value1()
        log.reason?.let { saveReason(organisationId, checkNotNull(logId), log, actorId, it) }
    }

    private fun saveReason(
        organisationId: UUID,
        logId: UUID,
        log: TransitionLog,
        actorId: UUID,
        reason: String,
    ) {
        dsl
            .insertInto(MEMBER_TRANSITION_REASON)
            .set(MEMBER_TRANSITION_REASON.ORGANISATION_ID, organisationId)
            .set(MEMBER_TRANSITION_REASON.MEMBER_ID, UUID.fromString(log.aggregateId))
            .set(MEMBER_TRANSITION_REASON.MEMBER_TRANSITION_LOG_ID, logId)
            .set(MEMBER_TRANSITION_REASON.REASON, reason)
            .set(MEMBER_TRANSITION_REASON.CREATED_AT, log.createdAt.atOffset(ZoneOffset.UTC))
            .set(MEMBER_TRANSITION_REASON.CREATED_BY, actorId)
            .set(MEMBER_TRANSITION_REASON.UPDATED_AT, OffsetDateTime.now(clock))
            .set(MEMBER_TRANSITION_REASON.UPDATED_BY, actorId)
            .execute()
    }

    private companion object {
        const val ORGANISATION_ID = "organisationId"
        const val BRANCH_ID = "branchId"
        const val BYLAW_VERSION_ID = "bylawVersionId"
        const val JOURNAL_ENTRY_ID = "journalEntryId"
        const val JOURNAL_REFERENCE = "journalReference"
        const val MAPPING_SET_ID = "mappingSetId"
        const val BUSINESS_DATE = "businessDate"
        val ALLOWED_METADATA =
            setOf(
                ORGANISATION_ID,
                BRANCH_ID,
                BYLAW_VERSION_ID,
                JOURNAL_ENTRY_ID,
                JOURNAL_REFERENCE,
                MAPPING_SET_ID,
                BUSINESS_DATE,
            )
    }
}

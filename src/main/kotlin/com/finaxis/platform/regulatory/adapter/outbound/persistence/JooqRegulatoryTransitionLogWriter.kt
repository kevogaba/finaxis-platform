package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogWriter
import com.finaxis.platform.jooq.tables.records.RegulatoryPackVersionTransitionLogRecord
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION_TRANSITION_LOG
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLogEntry
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The regulatory module's slice of transition-log persistence (#503, `V59`): it writes
 * `regulatory_pack_version_transition_log` for [RegulatoryPackVersion] and reads it back.
 *
 * It is the only writer that claims the pack-version aggregate, and the shared
 * `DispatchingTransitionLogRepository` refuses a second claimant. The table has no tenant column
 * (packs are global), so the row is keyed by the version alone. The application role holds
 * `SELECT, INSERT` on it, so the row is append-only.
 *
 * An actor that is not a UUID is refused, not stored as null: a null maker would let a later
 * different-actor check read "no transition happened" and pass.
 */
@Component
class JooqRegulatoryTransitionLogWriter(
    private val dsl: DSLContext,
    private val clock: Clock,
    private val objectMapper: ObjectMapper,
) : TransitionLogWriter,
    RegulatoryPackVersionTransitionLog {
    override fun supports(aggregateType: String): Boolean =
        aggregateType == RegulatoryPackVersion.AGGREGATE_TYPE

    override fun save(log: TransitionLog) {
        check(supports(log.aggregateType)) {
            "The regulatory module owns no transition log for ${log.aggregateType}"
        }
        val actorId = log.actorId.toActorId()
        val now = OffsetDateTime.now(clock)
        dsl
            .insertInto(REGULATORY_PACK_VERSION_TRANSITION_LOG)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.ENTITY_ID, UUID.fromString(log.aggregateId))
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.TRANSITION_NAME, log.transition)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.STATUS_FROM, log.fromState)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.STATUS_TO, log.toState)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.REASON, log.reason)
            .set(
                REGULATORY_PACK_VERSION_TRANSITION_LOG.CREATED_AT,
                log.createdAt.atOffset(ZoneOffset.UTC),
            ).set(REGULATORY_PACK_VERSION_TRANSITION_LOG.CREATED_BY, actorId)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.UPDATED_AT, now)
            .set(REGULATORY_PACK_VERSION_TRANSITION_LOG.UPDATED_BY, actorId)
            .set(
                REGULATORY_PACK_VERSION_TRANSITION_LOG.METADATA_JSONB,
                JSONB.jsonb(objectMapper.writeValueAsString(log.metadata)),
            ).execute()
    }

    override fun listForVersion(
        packVersionId: UUID,
    ): List<RegulatoryPackVersionTransitionLogEntry> =
        dsl
            .selectFrom(REGULATORY_PACK_VERSION_TRANSITION_LOG)
            .where(REGULATORY_PACK_VERSION_TRANSITION_LOG.ENTITY_ID.eq(packVersionId))
            .orderBy(
                REGULATORY_PACK_VERSION_TRANSITION_LOG.CREATED_AT,
                REGULATORY_PACK_VERSION_TRANSITION_LOG.ID,
            ).fetch()
            .map(::toEntry)

    private fun toEntry(row: RegulatoryPackVersionTransitionLogRecord) =
        RegulatoryPackVersionTransitionLogEntry(
            id = checkNotNull(row.id),
            packVersionId = checkNotNull(row.entityId),
            transitionName = checkNotNull(row.transitionName),
            statusFrom = checkNotNull(row.statusFrom),
            statusTo = checkNotNull(row.statusTo),
            reason = row.reason,
            metadataJson = checkNotNull(row.metadataJsonb).data(),
            createdAt = checkNotNull(row.createdAt),
            createdBy = row.createdBy,
        )

    /** Parses the actor strictly; see the class KDoc for why a null is refused. */
    private fun String.toActorId(): UUID =
        runCatching { UUID.fromString(this) }.getOrElse {
            error(
                "A regulatory pack-version transition needs a UUID actor id; '$this' is not one, " +
                    "and storing null here would disable the different-actor control that " +
                    "reads it.",
            )
        }
}

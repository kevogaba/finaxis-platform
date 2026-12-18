package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionException
import java.util.UUID

/**
 * Writes the audit rows of the pack-version acts (#509, decision M; ADR 0060 W4).
 *
 * Every row is `HIGH` (decision 9 of the plan): these acts change the rules every bound tenant runs
 * under. A transition is audited as `regulatory_pack_version.<transition>` through the shared FSM
 * mapping, in the caller's transaction, so it commits or rolls back with the write it records. A
 * refusal is audited `DENIED` through [AuditService.recordIndependently], so it survives the
 * rollback the refusal causes.
 *
 * No row carries a value, a citation, a reason, a digest or a summary (ADR 0060 W4, ERD): the
 * metadata is the fixed keys each caller passes (counts, revisions, identifiers), and the reason
 * and the digest live in the version's own rows and transition log. A refusal carries its stable
 * code as the row's reason, never a sentence.
 */
@Component
class PackVersionAudit(
    private val auditService: AuditService,
) {
    /**
     * Records that [transition] took [version] from [from] to its current status, in the caller's
     * transaction. [metadata] holds only the keys the plan lists for the transition, each a number
     * or an identifier; `packId` is added here, from the version, so every row names its pack, and
     * a caller that passes it is refused. Throws [IllegalArgumentException] before any write when
     * the metadata breaks that rule.
     */
    fun transition(
        actorId: UUID,
        version: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
        from: RegulatoryPackVersionStatus,
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        require(metadata.keys.all { it in ALLOWED_KEYS } && PACK_ID !in metadata) {
            METADATA_REFUSED
        }
        require(metadata.values.all { it is Number || it is UUID }) { METADATA_REFUSED }
        val command =
            auditService
                .lifecycleTransitionCommand(
                    actorId = actorId,
                    tenantId = PlatformOrganisation.ID,
                    aggregateType = RegulatoryPackVersion.AGGREGATE_TYPE,
                    aggregateId = version.id.toString(),
                    transition = transition.name,
                    fromState = from.name,
                    toState = version.status.name,
                    outcome = AuditOutcome.SUCCESS,
                    metadata = mapOf(PACK_ID to version.packId.toString()) + metadata,
                ).copy(severity = AuditSeverity.HIGH)
        auditService.record(command)
    }

    /**
     * Records that [actorId] was refused [transition] for [packId] with [code], as a `DENIED` row
     * written in its own transaction. [versionId] is null for a refusal before a version exists
     * (a proposal).
     *
     * A failure to write the row is logged by class name and [code] only, and is not thrown: the
     * caller's named refusal is what the client must see, not a database error (as
     * `AccountingControls.record`).
     */
    fun denied(
        actorId: UUID,
        packId: UUID,
        versionId: UUID?,
        transition: RegulatoryPackVersionTransition,
        code: String,
    ) {
        try {
            auditService.recordIndependently(
                AuditCommand(
                    actorType = if (SystemActor.isSystemActor(actorId)) SYSTEM else USER,
                    actorId = actorId.toString(),
                    tenantId = PlatformOrganisation.ID.toString(),
                    action = action(transition),
                    resourceType = RegulatoryPackVersion.AGGREGATE_TYPE,
                    resourceId = versionId?.toString(),
                    outcome = AuditOutcome.DENIED,
                    severity = AuditSeverity.HIGH,
                    reason = code,
                    metadata = mapOf(PACK_ID to packId.toString()),
                ),
            )
        } catch (ex: DataAccessException) {
            logLostRecord(code, ex)
        } catch (ex: TransactionException) {
            logLostRecord(code, ex)
        }
    }

    private fun logLostRecord(
        code: String,
        cause: RuntimeException,
    ) {
        log.error(
            "DENIED regulatory audit row not recorded for refusal {}: {}",
            code,
            cause.javaClass.name,
        )
    }

    private fun action(transition: RegulatoryPackVersionTransition): String =
        "${RegulatoryPackVersion.AGGREGATE_TYPE.lowercase()}.${transition.name.lowercase()}"

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PackVersionAudit::class.java)
        const val PACK_ID = "packId"
        const val SYSTEM = "SYSTEM"
        const val USER = "USER"
        const val METADATA_REFUSED =
            "The pack-version audit metadata holds a key or value it may not."

        /** The keys a transition's audit row may carry, the plan's decision M and no others. */
        val ALLOWED_KEYS =
            setOf(
                "versionNumber",
                "parameterRevision",
                "parameterCount",
                "reasonLength",
                "supersededVersionId",
                "supersededBy",
            )
    }
}

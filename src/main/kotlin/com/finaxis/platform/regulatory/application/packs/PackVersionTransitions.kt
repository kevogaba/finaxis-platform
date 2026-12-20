package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionAggregate
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionLifecycle
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What one act writes beside its version row (#509, decision N): the transition log's [reason] and
 * metadata, and the audit row's metadata. Only the keys the plan lists go into either map; a reason
 * goes to the log alone (decision E).
 */
data class PackVersionAct(
    val reason: String? = null,
    val logMetadata: Map<String, Any?> = emptyMap(),
    val auditMetadata: Map<String, Any?> = emptyMap(),
)

/**
 * The shared runner of the pack-version acts (#509, decisions C, J and M): locks and checks a
 * version and its pack, writes its change, runs the transition through the shared executor (one
 * transition-log row) and writes its audit row. Every call joins the caller's transaction, so the
 * version's write, its log, its audit and its change rows commit or roll back together.
 */
@Component
class PackVersionTransitions(
    private val versions: RegulatoryPackVersionStore,
    private val packs: RegulatoryPackStore,
    private val executor: TransitionExecutor,
    private val audit: PackVersionAudit,
) {
    /**
     * Takes the pack of a version `FOR SHARE` (decision J's second lock) and returns it, whatever
     * its status: 404 when the pack does not exist. The acts a retired pack still allows (return,
     * reject) take this lock too (ERD "As built (#509)", "Lock order"). Withdraw takes no pack
     * lock at all: a draft's
     * withdrawal reads no pack, so it is not one of the acts that orders these locks.
     */
    fun lockPack(packId: UUID): RegulatoryPack =
        packs.lockForShare(packId) ?: throw RegulatoryPackVersionErrors.packNotFound

    /**
     * As [lockPack], then 409 `regulatory.pack_retired` when the pack is retired. A retired pack
     * refuses propose, amend, submit and approve; return, reject and withdraw stay open so that a
     * pending version has a legal exit and a draft can be withdrawn (ADR 0060 W1).
     */
    fun lockActivePack(packId: UUID): RegulatoryPack = requireActive(lockPack(packId))

    /**
     * As [lockActivePack], but the pack is taken `FOR NO KEY UPDATE` (#512, decision J's upgrade),
     * the version approval's lock: it excludes a binding activation of the same pack, which holds
     * `FOR SHARE`, so the approval's future-date check sees every binding committed before it.
     */
    fun lockActivePackExclusive(packId: UUID): RegulatoryPack {
        val pack =
            packs.lockForNoKeyUpdate(packId) ?: throw RegulatoryPackVersionErrors.packNotFound
        return requireActive(pack)
    }

    private fun requireActive(pack: RegulatoryPack): RegulatoryPack {
        val retired = pack.status != RegulatoryPackStatus.ACTIVE
        if (retired) throw RegulatoryPackVersionErrors.packRetired
        return pack
    }

    /**
     * Takes [versionId] `FOR UPDATE` and returns it once [transition] is legal from its status:
     * 404 when the version does not exist, then 409 `transition_not_allowed` (decision D: read
     * under the lock, after the transition is found legal). When [expectedPackId] is given (the
     * pack a route names, #513, decision D), a version of another pack is the same 404, checked
     * after the lock and before the legality check, so a wrong pack never reveals the state.
     */
    fun lockLegal(
        versionId: UUID,
        transition: RegulatoryPackVersionTransition,
        expectedPackId: UUID? = null,
    ): RegulatoryPackVersion {
        val version = versions.lockForUpdate(versionId)
        if (version == null || (expectedPackId != null && version.packId != expectedPackId)) {
            throw RegulatoryPackVersionErrors.versionNotFound
        }
        if (!RegulatoryPackVersionLifecycle.GRAPH.isAllowed(version.status, transition)) {
            throw RegulatoryPackVersionErrors.transitionNotAllowed
        }
        return version
    }

    /**
     * Writes [change] to [current] and records [transition] from its status: the conditional
     * update (null, the version changed since it was read, is 409 `stale`), then [record]. A
     * constraint the write breaks is translated to its 409 (decision K).
     */
    fun move(
        actorId: UUID,
        current: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
        change: RegulatoryPackVersionLifecycleChange,
        act: PackVersionAct,
    ): RegulatoryPackVersion {
        val written =
            translating { versions.updateLifecycle(current, change) }
                ?: throw RegulatoryPackVersionErrors.stale
        return record(actorId, written, transition, current.status, act)
    }

    /**
     * Records [transition] of [version] from [from] to its current status: one transition-log row
     * through the executor (the act's metadata and reason), and one audit row carrying the act's
     * audit metadata. For a version whose row is already written (a proposal's insert, or
     * [move]'s update).
     */
    fun record(
        actorId: UUID,
        version: RegulatoryPackVersion,
        transition: RegulatoryPackVersionTransition,
        from: RegulatoryPackVersionStatus,
        act: PackVersionAct,
    ): RegulatoryPackVersion {
        val result =
            executor.execute(
                TransitionExecution(
                    aggregate = RegulatoryPackVersionAggregate(version.id, from),
                    graph = RegulatoryPackVersionLifecycle.GRAPH,
                    transition = transition,
                    actor = TransitionActor(type = ACTOR_TYPE_USER, id = actorId.toString()),
                    command = TransitionCommand(reason = act.reason, metadata = act.logMetadata),
                    persist = { it },
                ),
            )
        check(result.toState == version.status) {
            "The version status and the transition disagree."
        }
        audit.transition(actorId, version, transition, from, act.auditMetadata)
        return version
    }

    /**
     * Runs [write], translating a [PackVersionConstraintViolation] to the 409 the service names
     * for that constraint (decision K), and a [PackVersionFunctionRefused] (a lifecycle function's
     * SQLSTATE 42501, review F2) to the domain refusal it stands for. The transaction is aborted by
     * either, so the caller writes nothing after it.
     */
    fun <T> translating(write: () -> T): T =
        try {
            write()
        } catch (violation: PackVersionConstraintViolation) {
            throw conflictFor(violation.constraint).also { it.addSuppressed(violation) }
        } catch (refused: PackVersionFunctionRefused) {
            throw RegulatoryPackVersionErrors
                .forFunctionRefusal(refused.refusal)
                .also { it.addSuppressed(refused) }
        }

    private fun conflictFor(constraint: PackVersionConstraint): ConflictException =
        when (constraint) {
            PackVersionConstraint.NUMBER_TAKEN -> RegulatoryPackVersionErrors.numberTaken
            PackVersionConstraint.OPEN_VERSION_EXISTS -> RegulatoryPackVersionErrors.inPreparation
            PackVersionConstraint.DATES_OVERLAP -> RegulatoryPackVersionErrors.datesOverlap
        }

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
    }
}

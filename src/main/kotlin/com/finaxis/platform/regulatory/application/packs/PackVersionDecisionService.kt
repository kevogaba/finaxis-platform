package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDiff
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.APPROVED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.DRAFT
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.PENDING_APPROVAL
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.REJECTED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.SUPERSEDED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition.APPROVE
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition.REJECT
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition.RETURN
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition.SUPERSEDE
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID

/**
 * The checker's acts on a pack version (#509, decisions C, D, J and K): return it to its author,
 * reject it, or approve it, and approval supersedes the predecessor. Each is one transaction
 * (`@Transactional`); a refusal of an identity rule is recorded `DENIED` and survives the rollback.
 *
 * Lock order (decision J; the same as the maker's acts, so no two acts wait on each other): the
 * version `FOR UPDATE`, then its pack (`FOR SHARE` for return and reject, `FOR NO KEY UPDATE` for
 * approve, #512), then the pack's latest approved predecessor `FOR UPDATE`. The approval's pack
 * lock excludes a binding activation of the pack (which takes `FOR SHARE`), so a tenant bound
 * meanwhile is seen by the future-date check. A checker is never the author or the submitter of the
 * version, and a system actor is never a checker (decisions C and D).
 *
 * The permission port is a direct dependency, so the web adapter may call this service (#513,
 * decision E; `ReadGateRules`).
 */
@Service
class PackVersionDecisionService(
    private val permissions: RegulatoryPermissionGuard,
    private val versions: RegulatoryPackVersionStore,
    private val controls: PackVersionControls,
    private val transitions: PackVersionTransitions,
    private val changes: PackVersionChangeRows,
    private val storedParameters: PackVersionStoredParameters,
) {
    /**
     * Returns a `PENDING_APPROVAL` version to its author with the checker's reason (decision E):
     * the version is a `DRAFT` again, its digest and submission cleared, so the author must submit
     * it anew and the next approval recomputes the digest of the new content.
     */
    @Transactional
    fun returnToDraft(command: ReturnPackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, APPROVE_CODE)
        val current = transitions.lockLegal(command.versionId, RETURN, command.packId)
        controls.requirePerson(actor, current.packId, current.id, RETURN)
        controls.requireChecker(actor, current, RETURN)
        transitions.lockPack(current.packId)
        val reason = controls.requireReason(command.reason)
        val change =
            RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                status = DRAFT,
                statusReason = reason,
                contentDigest = null,
                submittedBy = null,
                submittedAt = null,
            )
        val moved =
            transitions.move(
                actor,
                current,
                RETURN,
                change,
                PackVersionAct(reason = reason),
            )
        changes.versionColumns(
            actor,
            current.id,
            listOf(
                statusColumn(PENDING_APPROVAL, DRAFT),
                ColumnChange.modified("content_digest", current.contentDigest, null),
            ),
        )
        return moved
    }

    /** Rejects a `PENDING_APPROVAL` version with the checker's reason (decision E). Terminal. */
    @Transactional
    fun reject(command: RejectPackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, APPROVE_CODE)
        val current = transitions.lockLegal(command.versionId, REJECT, command.packId)
        controls.requirePerson(actor, current.packId, current.id, REJECT)
        controls.requireChecker(actor, current, REJECT)
        transitions.lockPack(current.packId)
        val reason = controls.requireReason(command.reason)
        val change =
            RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                status = REJECTED,
                statusReason = reason,
            )
        val moved =
            transitions.move(
                actor,
                current,
                REJECT,
                change,
                PackVersionAct(reason = reason),
            )
        changes.versionColumns(actor, current.id, listOf(statusColumn(PENDING_APPROVAL, REJECTED)))
        return moved
    }

    /**
     * Approves a `PENDING_APPROVAL` version (decision J): every check runs under the locks, then
     * the predecessor is superseded and the version approved, so the exclusion constraint on
     * approved windows, which is not deferrable, sees the predecessor closed first.
     *
     * The pack is taken `FOR NO KEY UPDATE` (#512), so a binding activation of the pack waits for
     * this approval or this approval waits for it. `requireFuture` runs after that lock, under READ
     * COMMITTED, so its bound-date read sees every binding committed before the lock was granted;
     * a binding activated first is refused here with `effective_from_not_future`, and an approval
     * first leaves the binding to activate after it, so no tenant is bound to a superseded pack.
     * The bound-date read is unlocked; the ERD's known limit covers the business-date advance.
     *
     * The guarantee relies on READ COMMITTED statement snapshots: under REPEATABLE READ or
     * SERIALIZABLE the snapshot would predate the pack lock's wait, so a binding committed during
     * the wait would be invisible. The method therefore runs `READ_COMMITTED` (its declared
     * isolation applies only to a transaction it starts, so [requireReadCommitted] refuses an outer
     * REPEATABLE READ or SERIALIZABLE transaction, #512). No caller may run it inside one.
     *
     * The predecessor is `ORDER BY effective_from DESC LIMIT 1 FOR UPDATE`, which can return no row
     * after a wait: a concurrent approval may have superseded the row this read chose. That is safe
     * because a pack holds one open version at a time (`uq_regulatory_pack_version_open`). Two
     * approvals of one pack therefore cannot both be in preparation, and the version this call
     * holds `FOR UPDATE` is the only one that can be approved for the pack. The loser of a race
     * waits on the version lock and then answers `transition_not_allowed` (the version is
     * `APPROVED` by then), never a 500. The constraint names are translated too (decision K).
     *
     * The digest is recomputed from the stored rows through the catalogue, never from the stored
     * text, and must equal the recorded one (409 `content_mismatch`, `DENIED`). The approval's
     * change rows carry the difference against the predecessor's parameters (all `ADDED` for a
     * first version), each with the approver.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun approve(command: ApprovePackVersionCommand): RegulatoryPackVersion {
        requireReadCommitted()
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, APPROVE_CODE)
        val current = transitions.lockLegal(command.versionId, APPROVE, command.packId)
        controls.requirePerson(actor, current.packId, current.id, APPROVE)
        controls.requireChecker(actor, current, APPROVE)
        val pack = transitions.lockActivePackExclusive(current.packId)
        val validated = storedParameters.validated(current, pack)
        val digest =
            PackVersionDigest.of(
                pack.packCode,
                current.versionNumber,
                current.effectiveFrom,
                validated,
            )
        controls.requireDigest(actor, current, digest, APPROVE)
        controls.requireFuture(current.effectiveFrom, pack.id)
        val predecessor = versions.lockLatestApproved(current.packId)
        val before = predecessor?.let { storedParameters.revision(it) }.orEmpty()
        val superseded = predecessor?.let { mapOf(SUPERSEDED_VERSION to it.id) }.orEmpty()
        if (predecessor != null) {
            requireAfterPredecessor(predecessor, current.effectiveFrom)
        }
        val approvedAt = controls.now()
        // One call writes the predecessor's supersession and the approval (V68, ADR 0060 Q18): a
        // role cannot supersede alone.
        val approved =
            transitions.translating {
                versions.approve(current, predecessor, actor, approvedAt)
            } ?: throw RegulatoryPackVersionErrors.stale
        if (predecessor != null) {
            recordSupersession(actor, predecessor, current)
        }
        val act =
            PackVersionAct(
                logMetadata =
                    mapOf(
                        "contentDigest" to digest,
                        "parameterRevision" to current.parameterRevision,
                    ) + superseded,
                auditMetadata =
                    mapOf(
                        "parameterRevision" to current.parameterRevision,
                    ) + superseded,
            )
        val moved = transitions.record(actor, approved, APPROVE, PENDING_APPROVAL, act)
        changes.versionColumns(
            actor,
            current.id,
            listOf(statusColumn(PENDING_APPROVAL, APPROVED)),
            approvedBy = actor,
        )
        changes.parameters(
            actor,
            current.id,
            RegulatoryParameterDiff.between(before, validated),
            approvedBy = actor,
        )
        return moved
    }

    /**
     * Refuses to run inside an outer REPEATABLE READ or SERIALIZABLE transaction (#512): Spring
     * ignores a declared isolation when it joins an existing transaction, so the outer level would
     * otherwise stand. The message names no data.
     */
    private fun requireReadCommitted() {
        val level = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()
        check(
            level != Connection.TRANSACTION_REPEATABLE_READ &&
                level != Connection.TRANSACTION_SERIALIZABLE,
        ) {
            "pack version approval must run READ COMMITTED, not inside a REPEATABLE READ " +
                "or SERIALIZABLE transaction"
        }
    }

    /**
     * Requires the approved [predecessor] to start before [effectiveFrom] (422
     * `starts_before_predecessor`) and to have been closed no earlier than the day before it (409
     * `not_contiguous`, a gap a planted row could leave; the services never write one).
     */
    private fun requireAfterPredecessor(
        predecessor: RegulatoryPackVersion,
        effectiveFrom: LocalDate,
    ) {
        if (!predecessor.effectiveFrom.isBefore(effectiveFrom)) {
            throw RegulatoryPackVersionErrors.startsBeforePredecessor
        }
        val closedOn = predecessor.effectiveTo
        if (closedOn != null && closedOn < effectiveFrom.minusDays(1)) {
            throw RegulatoryPackVersionErrors.notContiguous
        }
    }

    /**
     * Records the supersession of [predecessor] the day before [successor] starts (decision J):
     * its transition-log row, its audit row and its change rows, in the approval's transaction. The
     * write itself was made by `approve_pack_version` (V68), which closed the row to the same date.
     * A predecessor that already ends the day before writes no `effective_to` change row, since
     * nothing changed (ERD "As built (#509)", "Change rows (decision O)").
     */
    private fun recordSupersession(
        actorId: UUID,
        predecessor: RegulatoryPackVersion,
        successor: RegulatoryPackVersion,
    ) {
        val closedOn = successor.effectiveFrom.minusDays(1)
        val written =
            checkNotNull(versions.findById(predecessor.id)) {
                "The superseded regulatory pack version is missing after its approval."
            }
        check(written.status == SUPERSEDED && written.effectiveTo == closedOn) {
            "The approval did not supersede the predecessor the day before its successor."
        }
        val metadata = mapOf(SUPERSEDED_BY to successor.id)
        transitions.record(
            actorId,
            written,
            SUPERSEDE,
            APPROVED,
            PackVersionAct(logMetadata = metadata, auditMetadata = metadata),
        )
        val columns = mutableListOf(statusColumn(APPROVED, SUPERSEDED))
        if (predecessor.effectiveTo != closedOn) {
            columns += ColumnChange.modified("effective_to", predecessor.effectiveTo, closedOn)
        }
        changes.versionColumns(actorId, predecessor.id, columns, approvedBy = actorId)
    }

    private companion object {
        const val APPROVE_CODE = "regulatory_pack.approve"
        const val SUPERSEDED_VERSION = "supersededVersionId"
        const val SUPERSEDED_BY = "supersededBy"
    }
}

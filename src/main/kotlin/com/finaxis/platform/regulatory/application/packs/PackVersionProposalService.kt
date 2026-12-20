package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDiff
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The maker's acts on a pack version (#509, ADR 0060 W1): propose, amend, submit and withdraw. Each
 * is one transaction (`@Transactional`): the version's write, its parameters, its transition log,
 * its audit row and its configuration change rows commit or roll back together. The order of a
 * call is the plan's (decision C onward): permission, lock and legal transition, the person and the
 * author, the inputs, the catalogue, the dates, then the write.
 *
 * Lock order (decision J; every act takes its locks in this order, so no two can wait on each
 * other): the version `FOR UPDATE`, then its pack `FOR SHARE` (approve: `FOR NO KEY UPDATE`, #512),
 * then the pack's latest approved predecessor `FOR UPDATE`. A proposal has no version yet, so it
 * takes the pack `FOR SHARE` and then reads the predecessor without a lock: its refusal is early,
 * and the approval that changes the predecessor takes the lock. A retired pack refuses propose,
 * amend, submit and approve (`PACK_RETIRED`); return, reject and withdrawal stay open.
 *
 * A system actor is refused (decision C) and so is anyone but the author (decision D). A refused
 * `DENIED` row survives the rollback (`recordIndependently`).
 *
 * The permission port is a direct dependency, so the web adapter may call this service (#513,
 * decision E; `ReadGateRules`), which puts the constructor over the detekt limit of six.
 */
@Service
@Suppress("LongParameterList")
class PackVersionProposalService(
    private val permissions: RegulatoryPermissionGuard,
    private val versions: RegulatoryPackVersionStore,
    private val parameters: RegulatoryParameterStore,
    private val controls: PackVersionControls,
    private val transitions: PackVersionTransitions,
    private val changes: PackVersionChangeRows,
    private val storedParameters: PackVersionStoredParameters,
) {
    /**
     * Creates a `DRAFT` version of the pack at the next number, with [ProposePackVersionCommand]'s
     * parameters at revision 1 (decision G), refused when the pack is retired, has a version in
     * preparation, or its dates are not in the future and after its latest approved version.
     */
    @Transactional
    fun propose(command: ProposePackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, PROPOSE_CODE)
        controls.requirePerson(actor, command.packId, null, PROPOSE)
        val pack = transitions.lockActivePack(command.packId)
        requireNoOpenVersion(command.packId)
        controls.requireSummary(command.changeSummary)
        controls.requireParameterCount(command.parameters.size)
        val validated =
            RegulatoryParameterCatalog
                .checkVersion(pack.licenceClass, command.parameters)
                .requireValid()
        controls.requireFuture(command.effectiveFrom, pack.id)
        requireAfterPredecessor(command.packId, command.effectiveFrom)
        val inserted =
            transitions.translating {
                versions.insert(
                    NewRegulatoryPackVersion(
                        packId = command.packId,
                        versionNumber = versions.nextVersionNumber(command.packId),
                        effectiveFrom = command.effectiveFrom,
                        changeSummary = command.changeSummary,
                        proposedBy = actor,
                    ),
                )
            }
        parameters.insertAll(validated.map { newParameter(inserted.id, 1, it, actor) })
        val metadata =
            mapOf(
                "versionNumber" to inserted.versionNumber,
                "parameterRevision" to 1,
                "parameterCount" to validated.size,
            )
        val version =
            transitions.record(
                actor,
                inserted,
                PROPOSE,
                RegulatoryPackVersionStatus.DRAFT,
                PackVersionAct(auditMetadata = metadata, logMetadata = metadata),
            )
        changes.versionColumns(actor, version.id, proposalColumns(version))
        changes.parameters(
            actor,
            version.id,
            RegulatoryParameterDiff.between(emptyList(), validated),
        )
        return version
    }

    /**
     * Replaces the parameters of a `DRAFT` with a new revision (decision G). When the validated
     * set equals the stored one, nothing is written and the version is returned unchanged.
     */
    @Transactional
    fun amend(command: AmendPackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, PROPOSE_CODE)
        val current = transitions.lockLegal(command.versionId, AMEND, command.packId)
        controls.requirePerson(actor, current.packId, current.id, AMEND)
        controls.requireAuthor(actor, current, AMEND)
        val pack = transitions.lockActivePack(current.packId)
        controls.requireParameterCount(command.parameters.size)
        val validated =
            RegulatoryParameterCatalog
                .checkVersion(pack.licenceClass, command.parameters)
                .requireValid()
        val stored = storedParameters.revision(current)
        val differences = RegulatoryParameterDiff.between(stored, validated)
        if (differences.isEmpty()) return current
        val revision = current.parameterRevision + 1
        parameters.insertAll(validated.map { newParameter(current.id, revision, it, actor) })
        val counts = mapOf("parameterRevision" to revision, "parameterCount" to validated.size)
        val moved =
            transitions.move(
                actor,
                current,
                AMEND,
                RegulatoryPackVersionLifecycleChange
                    .from(current, actor)
                    .copy(parameterRevision = revision),
                PackVersionAct(auditMetadata = counts, logMetadata = counts),
            )
        changes.versionColumns(
            actor,
            current.id,
            listOf(
                ColumnChange.modified(
                    "parameter_revision",
                    current.parameterRevision,
                    revision,
                ),
            ),
        )
        changes.parameters(actor, current.id, differences)
        return moved
    }

    /**
     * Submits a `DRAFT` for a checker (decision H): the stored parameters are re-validated against
     * the catalogue, the content digest is computed and recorded, and the version is
     * `PENDING_APPROVAL`, its `status_reason` cleared. Refused on a retired pack (`PACK_RETIRED`).
     */
    @Transactional
    fun submit(command: SubmitPackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, PROPOSE_CODE)
        val current = transitions.lockLegal(command.versionId, SUBMIT, command.packId)
        controls.requirePerson(actor, current.packId, current.id, SUBMIT)
        controls.requireAuthor(actor, current, SUBMIT)
        val pack = transitions.lockActivePack(current.packId)
        val validated = storedParameters.validated(current, pack)
        controls.requireFuture(current.effectiveFrom, pack.id)
        val digest =
            PackVersionDigest.of(
                pack.packCode,
                current.versionNumber,
                current.effectiveFrom,
                validated,
            )
        val change =
            RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                status = RegulatoryPackVersionStatus.PENDING_APPROVAL,
                statusReason = null,
                contentDigest = digest,
                submittedBy = actor,
                submittedAt = controls.now(),
            )
        val counts = mapOf("parameterRevision" to current.parameterRevision)
        val moved =
            transitions.move(
                actor,
                current,
                SUBMIT,
                change,
                PackVersionAct(
                    logMetadata = mapOf("contentDigest" to digest) + counts,
                    auditMetadata = counts + ("parameterCount" to validated.size),
                ),
            )
        changes.versionColumns(actor, current.id, submissionColumns(current, digest))
        return moved
    }

    /**
     * Withdraws a `DRAFT` by its author, with a reason (decision E, W1): the version is `CANCELLED`
     * and the reason is kept in its `status_reason` and the log, never in an audit or change row.
     * Allowed on a retired pack: withdrawing a draft changes no rule in force, and it is the one
     * act `PACK_RETIRED` leaves open. It takes no pack lock for that reason.
     */
    @Transactional
    fun withdraw(command: WithdrawPackVersionCommand): RegulatoryPackVersion {
        val actor = command.actorId
        permissions.requirePlatformPermission(actor, PROPOSE_CODE)
        val current = transitions.lockLegal(command.versionId, WITHDRAW, command.packId)
        controls.requirePerson(actor, current.packId, current.id, WITHDRAW)
        controls.requireAuthor(actor, current, WITHDRAW)
        val reason = controls.requireReason(command.reason)
        val change =
            RegulatoryPackVersionLifecycleChange.from(current, actor).copy(
                status = RegulatoryPackVersionStatus.CANCELLED,
                statusReason = reason,
            )
        val moved =
            transitions.move(
                actor,
                current,
                WITHDRAW,
                change,
                PackVersionAct(
                    reason = reason,
                    auditMetadata =
                        mapOf(
                            "reasonLength" to reason.codePointCount(0, reason.length),
                        ),
                ),
            )
        changes.versionColumns(
            actor,
            current.id,
            listOf(statusColumn(current.status, RegulatoryPackVersionStatus.CANCELLED)),
        )
        return moved
    }

    private fun requireNoOpenVersion(packId: UUID) {
        val open = versions.findOpenVersion(packId)
        if (open != null) throw RegulatoryPackVersionErrors.inPreparation
    }

    /**
     * Refuses a proposal whose effective date is not after the pack's latest approved start
     * (decision J's order, read here so a proposal is refused early). The predecessor is read
     * without a lock (see the class KDoc); the approval takes it.
     */
    private fun requireAfterPredecessor(
        packId: UUID,
        effectiveFrom: LocalDate,
    ) {
        val predecessor = versions.findLatestApproved(packId) ?: return
        if (!predecessor.effectiveFrom.isBefore(effectiveFrom)) {
            throw RegulatoryPackVersionErrors.startsBeforePredecessor
        }
    }

    private fun newParameter(
        versionId: UUID,
        revision: Int,
        parameter: ValidatedParameter,
        actor: UUID,
    ): NewRegulatoryParameter =
        NewRegulatoryParameter(
            packVersionId = versionId,
            parameterRevision = revision,
            parameterKey = parameter.parameterKey,
            valueType = parameter.valueType,
            valueJson = parameter.canonicalValueJson,
            sourceCitation = parameter.sourceCitation,
            createdBy = actor,
        )

    private fun proposalColumns(version: RegulatoryPackVersion): List<ColumnChange> =
        listOf(
            ColumnChange.added("pack_id", version.packId.toString()),
            ColumnChange.added("version_number", version.versionNumber),
            ColumnChange.added("effective_from", version.effectiveFrom.toString()),
            ColumnChange.added("change_summary", version.changeSummary),
            ColumnChange.added("status", version.status.name),
            ColumnChange.added("parameter_revision", version.parameterRevision),
        )

    private fun submissionColumns(
        current: RegulatoryPackVersion,
        digest: String,
    ): List<ColumnChange> =
        listOf(
            statusColumn(current.status, RegulatoryPackVersionStatus.PENDING_APPROVAL),
            ColumnChange.modified("content_digest", current.contentDigest, digest),
        )

    private companion object {
        const val PROPOSE_CODE = "regulatory_pack.propose"
        val PROPOSE = RegulatoryPackVersionTransition.PROPOSE
        val AMEND = RegulatoryPackVersionTransition.AMEND
        val SUBMIT = RegulatoryPackVersionTransition.SUBMIT
        val WITHDRAW = RegulatoryPackVersionTransition.WITHDRAW
    }
}

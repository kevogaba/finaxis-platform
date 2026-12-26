package com.finaxis.platform.member.application.change

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberNoticeSettings
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.IdentifierPlan
import com.finaxis.platform.member.application.IdentityAttestation
import com.finaxis.platform.member.application.IdentitySources
import com.finaxis.platform.member.application.IdentityVerificationRecorder
import com.finaxis.platform.member.application.MemberApprovalChangeLog
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberChangeRecorder
import com.finaxis.platform.member.application.MemberDocument
import com.finaxis.platform.member.application.MemberDocumentRecorder
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberIdentifierLiveness
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.NewIdentityVerification
import com.finaxis.platform.member.application.StoredIdentifierIndex
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.application.selfApprovalFacts
import com.finaxis.platform.member.domain.CHANGEABLE_STATUSES
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.member.domain.VerificationStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Who approves, and whether they are a maker of what they approve, a switch being off. */
data class ChangeApprover(
    val actorId: UUID,
    val selfApproved: Boolean,
)

/** The rules an approval holds a change to, before and after it is written. */
@Component
class MemberChangeRules(
    val drift: MemberChangeDrift,
    val confirmations: MemberChangeConfirmations,
    val checks: MemberChangeChecks,
    val verifiers: MemberChangeVerifierRule,
)

/**
 * What an approval keeps as proof: the files proposed with the change, and the check of each
 * number the approver typed from its document.
 */
@Component
class MemberChangeEvidence(
    private val documents: MemberDocumentStore,
    private val documentLog: MemberDocumentRecorder,
    private val sources: IdentitySources,
    private val verifications: IdentityVerificationRecorder,
    private val replacements: MemberChangeReplacements,
) {
    /** The files waiting with the change. */
    fun proposedFiles(
        organisationId: UUID,
        changeId: UUID,
    ): List<MemberDocument> = documents.proposed(organisationId, changeId)

    /** The documents the files supersede, or a refusal; see [MemberChangeReplacements]. */
    fun replacedDocuments(
        member: MemberRecord,
        files: List<MemberDocument>,
        payload: MemberChangePayload,
    ): List<MemberDocument> = replacements.superseded(member, files, payload)

    /**
     * Makes [files] the member's current documents and supersedes [replaced]; their files are
     * kept, as the evidence of an admitted member.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun promote(
        member: MemberRecord,
        files: List<MemberDocument>,
        replaced: List<MemberDocument>,
        actorId: UUID,
    ) {
        documents.end(
            member.organisationId,
            replaced.map { it.id },
            MemberDocumentStatus.SUPERSEDED,
            actorId,
        )
        documents.endProposed(
            member.organisationId,
            files.map { it.id },
            MemberDocumentStatus.CURRENT,
            actorId,
        )
        documentLog.applied(actorId, member, files, replaced)
    }

    /**
     * The check of each number the approver typed from its document, as a manual verification
     * by the approver (decisions 14 and 26), and returns the member as it then stands.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun verify(
        applied: AppliedChange,
        actorId: UUID,
        changeLog: MemberChangeRecorder,
        selfApproved: Boolean,
    ): MemberRecord {
        var member = applied.member
        val provable = applied.identifiers.filter { (_, it) -> it.type.verifiable }
        if (provable.isEmpty()) return member
        val source = sources.select(member.organisationId)
        provable.forEach { (id, new) ->
            val evidence =
                source.adapter.check(
                    IdentityAttestation(
                        VerificationOutcome.VERIFIED,
                        checkNotNull(new.type.provingDocument),
                    ),
                )
            member =
                verifications.record(
                    member,
                    StoredIdentifierIndex(
                        id,
                        new.type,
                        new.blindIndex,
                        new.expiresOn,
                        VerificationStatus.UNVERIFIED,
                    ),
                    NewIdentityVerification(
                        member.organisationId,
                        id,
                        source.adapter.source,
                        evidence,
                        source.fallback,
                        actorId,
                    ),
                    changeLog,
                    selfApproved,
                )
        }
        return member
    }
}

/** What an approval writes, and what follows the writes. */
@Component
class MemberChangeWrites(
    val applier: MemberChangeApplier,
    val evidence: MemberChangeEvidence,
    val effects: MemberChangeEffects,
)

/** What follows the writes of an approval: the claim on each new number, and the notice. */
@Component
class MemberChangeEffects(
    private val liveness: MemberIdentifierLiveness,
    private val auditService: AuditService,
    private val notices: MemberNoticeSettings,
    private val messaging: MemberMessaging,
) {
    /**
     * Makes the added identifiers live, last of all. A value another member holds aborts the
     * transaction; the refusal is recorded in its own and names nobody.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun claim(
        member: MemberRecord,
        hand: ChangeInHand,
        actorId: UUID,
    ) {
        try {
            liveness.markLive(member.organisationId, member.id, actorId)
        } catch (ex: ConflictException) {
            auditService.recordIndependently(
                MemberAuditCommands.denied(
                    MemberAuditActions.CHANGE_APPROVE,
                    actorId,
                    hand.member,
                    ex.code,
                    changeAuditFacts(hand.revision),
                ),
            )
            throw ex
        }
    }

    /** Tells the number the member held before, when the phone is changed or removed. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun announce(
        member: MemberRecord,
        changeId: UUID,
        plan: IdentifierPlan,
    ) {
        val old = plan.ended.firstOrNull { it.type == IdentifierType.PHONE } ?: return
        val kept =
            plan.wanted.any {
                it.type == IdentifierType.PHONE && it.blindIndex.contentEquals(old.blindIndex)
            }
        if (kept || !notices.noticesContactChange(member.organisationId)) return
        messaging.request(
            MemberMessage(
                organisationId = member.organisationId,
                eventCode = MemberEvents.CONTACT_CHANGED,
                recipientKind = RecipientKind.MEMBER,
                recipientId = member.id,
                dedupeKey = "${MemberEvents.CONTACT_CHANGED}:$changeId",
                subjectId = old.id,
            ),
        )
    }
}

/** The records an approval reads under lock and closes the change with. */
@Component
class MemberChangeLedger(
    private val revisions: MemberRevisionStore,
    private val members: MemberStore,
    private val businessDates: MemberBusinessDateLookup,
    private val changeLogs: MemberApprovalChangeLog,
    private val auditService: AuditService,
) {
    /** The business date, held for the rest of the transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockBusinessDate(member: MemberRecord): LocalDate =
        businessDates.lockCurrentBusinessDate(member.organisationId)
            ?: throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )

    /** The values of the change; refused when they were erased. */
    fun values(hand: ChangeInHand): MemberChangePayload =
        revisions.payload(hand.member.organisationId, hand.revision.id)
            ?: throw ConflictException(
                code = MemberErrors.ERASED,
                safeDetail = "The values of this change were erased.",
            )

    /** The branch the change would move the member to, if it moves them. */
    fun moveTarget(hand: ChangeInHand): UUID? =
        revisions.payload(hand.member.organisationId, hand.revision.id)?.homeBranch?.after

    /** The change log naming [actorId] as approver. */
    fun changeLog(actorId: UUID): MemberChangeRecorder = changeLogs.approvedBy(actorId)

    /** Moves the member's version once, however many sections the change wrote. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun advance(
        before: MemberRecord,
        written: MemberRecord,
        actorId: UUID,
    ): MemberRecord =
        if (written.rowVersion == before.rowVersion) {
            members.touch(written, actorId)
        } else {
            written
        }

    /** Closes the change as approved and writes its audit row: ids and counts only. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun close(
        hand: ChangeInHand,
        member: MemberRecord,
        approver: ChangeApprover,
        plans: ChangePlans,
        files: List<MemberDocument>,
    ): MemberRevision {
        val approved =
            revisions.decide(
                hand.revision,
                MemberRevisionDecision(MemberRevisionStatus.APPROVED, approver.actorId),
            )
        auditService.record(
            MemberAuditCommands.success(
                MemberAuditActions.CHANGE_APPROVE,
                approver.actorId,
                member,
                changeAuditFacts(approved) + counts(plans, files) +
                    selfApprovalFacts(approver.selfApproved),
            ),
        )
        return approved
    }

    private fun counts(
        plans: ChangePlans,
        files: List<MemberDocument>,
    ): Map<String, Any> =
        listOfNotNull(
            plans.identifiers?.let { MemberAuditCommands.IDENTIFIER_COUNT to it.wanted.size },
            plans.relatedParties?.let {
                MemberAuditCommands.RELATED_PARTY_COUNT to it.wanted.size
            },
            plans.employments?.let { MemberAuditCommands.EMPLOYMENT_COUNT to it.wanted.size },
            plans.signatories?.let { MemberAuditCommands.SIGNATORY_COUNT to it.wanted.size },
            (MemberAuditCommands.DOCUMENT_COUNT to files.size).takeIf { files.isNotEmpty() },
        ).toMap()
}

/**
 * Approves and applies a proposed change to an admitted member (ADR 0062 P12), in one
 * transaction. Under the member, signatory and change row locks and the business date, a second
 * person's approval holds only while the old values still do, the official numbers and a new
 * phone are typed again, the change carries its evidence, and the member that results is
 * complete. Any refusal leaves nothing written. Approving verifies the numbers a change adds, so
 * the proposer approves such a change only with the identity-verification switch off too, and on
 * an imported member an importer of theirs approves none (#550).
 */
@Service
class MemberChangeApprovalService(
    private val guard: MemberPermissionGuard,
    private val locks: MemberChangeLock,
    private val rules: MemberChangeRules,
    private val writes: MemberChangeWrites,
    private val ledger: MemberChangeLedger,
) {
    /**
     * Needs `member_change.approve` at the home branch, and at the new one for a move, and a
     * person who did not propose the change, unless the member-changes switch is off.
     */
    @Transactional
    fun approve(command: ApproveMemberChangeCommand): MemberRevision {
        val act = command.act
        val actorId = act.actor.actorId
        val hand = locks.lockForApproval(act, MemberPermissions.CHANGE_APPROVE)
        requireAtNewBranch(actorId, hand)
        locks.requirePending(hand.revision, act.rowVersion)
        val ownChange =
            locks.requireSecondPerson(actorId, hand, MemberAuditActions.CHANGE_APPROVE)
        val businessDate = ledger.lockBusinessDate(hand.member)
        val payload = requireApplicable(hand)
        rules.drift.requireUnchanged(hand.member, payload)
        val files = writes.evidence.proposedFiles(hand.member.organisationId, hand.revision.id)
        rules.checks.requireSomething(payload, files)
        val replaced = writes.evidence.replacedDocuments(hand.member, files, payload)
        val plans = writes.applier.plan(hand.member, payload)
        val selfApproved = requireMayVerify(actorId, hand, plans, ownChange) || ownChange
        rules.confirmations.require(
            actorId,
            hand,
            plans.identifiers?.added.orEmpty(),
            command.confirmations,
        )
        rules.checks.requireEvidence(plans, files, businessDate)

        val changeLog = ledger.changeLog(actorId)
        val applied = writes.applier.apply(hand.member, payload, plans, actorId, changeLog)
        writes.evidence.promote(applied.member, files, replaced, actorId)
        rules.checks.requireComplete(applied.member, payload, plans, businessDate)
        val verified = writes.evidence.verify(applied, actorId, changeLog, selfApproved)
        if (applied.identifiers.isNotEmpty()) writes.effects.claim(verified, hand, actorId)
        val member = ledger.advance(hand.member, verified, actorId)
        plans.identifiers?.let { writes.effects.announce(member, hand.revision.id, it) }
        return ledger.close(hand, member, ChangeApprover(actorId, selfApproved), plans, files)
    }

    /** As [MemberChangeVerifierRule], for a change that adds a number a document proves. */
    private fun requireMayVerify(
        actorId: UUID,
        hand: ChangeInHand,
        plans: ChangePlans,
        ownChange: Boolean,
    ): Boolean {
        if (plans.identifiers
                ?.added
                .orEmpty()
                .none { it.type.verifiable }
        ) {
            return false
        }
        return rules.verifiers.requireMayVerify(actorId, hand.member, ownChange) {
            locks.deny(
                actorId,
                hand,
                MemberAuditActions.CHANGE_APPROVE,
                MemberErrors.VERIFIER_IS_MAKER,
            )
        }
    }

    /** A move needs the permission at the branch the member would move to, too. */
    private fun requireAtNewBranch(
        actorId: UUID,
        hand: ChangeInHand,
    ) {
        val target = ledger.moveTarget(hand) ?: return
        guard.requireBranchPermission(
            actorId,
            hand.member.organisationId,
            target,
            MemberPermissions.CHANGE_APPROVE,
        )
    }

    private fun requireApplicable(hand: ChangeInHand): MemberChangePayload {
        hand.member.requireNotErased()
        if (hand.member.status !in CHANGEABLE_STATUSES) {
            throw ConflictException(
                code = MemberErrors.CHANGE_NOT_ALLOWED,
                safeDetail =
                    "Only an active, dormant, suspended or exiting member is changed.",
            )
        }
        return ledger.values(hand)
    }
}

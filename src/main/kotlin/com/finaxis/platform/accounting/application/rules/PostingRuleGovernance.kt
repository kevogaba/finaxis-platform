package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionTransition
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The maker-checker, window and selection guards [PostingRuleService] applies to a posting-rule
 * version.
 *
 * Every guard here is called by the service **under the rule's row lock**, which every version
 * transition of a rule takes, so the maker, submitter and approver it reads cannot change between
 * the check and the write. None of them is switchable by a tenant setting: posting rules decide
 * which accounts every automated posting lands in, so their separation of duties is enforced
 * unconditionally (`docs/security/accounting-authorization.md`, issue #127).
 */
@Component
class PostingRuleGovernance(
    private val rules: PostingRuleStore,
    private val makers: PostingRuleVersionMakerResolver,
    private val businessDates: AccountingBusinessDateLookup,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
) {
    /**
     * Only the author of a version touches its draft.
     *
     * `posting_rule.update` and `posting_rule.submit` are tenant-wide permissions, so without this
     * any holder of them could rewrite the legs another administrator wrote, or submit them - which
     * would make the real author eligible to approve their own configuration. The author is
     * `posting_rule_version.created_by`. A version with no recorded author is refused rather than
     * opened to everyone: the service always records one, so a null here is a row it did not write.
     */
    fun requireMaker(
        version: PostingRuleVersion,
        actorId: UUID,
    ) {
        if (version.createdBy != actorId) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.POSTING_RULE_NOT_THE_MAKER,
                safeDetail = "Only the author of a posting-rule version may amend or submit it.",
            )
        }
    }

    /**
     * Who may cancel a draft: its author under `posting_rule.update`, or anyone else under
     * `posting_rule.approve`.
     *
     * The second half is the recovery path [requireMaker] would otherwise remove. A draft blocks
     * its rule's next version until it is submitted, and only its author may submit or amend it,
     * so an author who leaves the tenant would freeze the rule for good. Cancelling moves nothing
     * into force - a cancelled version never governed a date and is never selectable - so letting
     * a checker withdraw someone else's draft gives nobody the power to approve their own legs.
     */
    fun requireMayCancel(
        command: PostingRuleVersionTransitionCommand,
        version: PostingRuleVersion,
    ) {
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            if (version.createdBy == command.actorId) {
                AccountingPermissions.POSTING_RULE_UPDATE
            } else {
                AccountingPermissions.POSTING_RULE_APPROVE
            },
        )
    }

    /**
     * The up-front half of [requireMayCancel], before the reason, the lookup and the lock (SEC-08,
     * #364): the actor holds `posting_rule.update` or `posting_rule.approve`, one of the two codes
     * a cancellation can be authorised by. Which one this version needs depends on its author,
     * which needs the row; [requireMayCancel] decides that under the lock. A caller holding
     * neither is refused here with the named 403 for `posting_rule.approve`, so learns nothing
     * about the version, its existence or the reason rule, and takes no lock.
     *
     * Only a refusal of `posting_rule.update` **itself** falls through to `posting_rule.approve`
     * (#393). A refusal naming anything else - the view the guard couples with the mutation (ADR
     * 0030) - is the caller's real gap: approve needs the same view, so falling through could only
     * replace the true answer with `Missing permission: posting_rule.approve`.
     */
    fun requireMayCancelSomeVersion(command: PostingRuleVersionTransitionCommand) {
        try {
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.POSTING_RULE_UPDATE,
            )
        } catch (refused: MissingPermissionException) {
            if (refused.permissionCode != AccountingPermissions.POSTING_RULE_UPDATE) throw refused
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.POSTING_RULE_APPROVE,
            )
        }
    }

    /**
     * The amendment or the decision was prepared against the version as it stands, not against an
     * earlier view.
     *
     * The expected version comes from the *caller*: read under the lock it would always equal
     * itself, and comparing a value to itself protects nobody - the defect issue #127 removed.
     */
    fun requireCurrentVersion(
        version: PostingRuleVersion,
        expectedRowVersion: Long,
    ) {
        if (version.rowVersion != expectedRowVersion) {
            throw staleEdit()
        }
    }

    /**
     * Refuses an approval by the version's submitter or its author, or by a system actor, and an
     * approval of a version whose log records no submission; each refusal is audited `DENIED`.
     *
     * [requireMaker] makes the submitter and the author the same actor for every version submitted
     * since issue #127, so the author check is defence in depth: it still refuses the author of a
     * version another actor submitted before that guard existed, which would otherwise wait in
     * `PENDING_APPROVAL` for exactly the self-approval the guard was added to prevent.
     */
    fun requireDifferentActorFromTheMaker(
        command: PostingRuleVersionTransitionCommand,
        version: PostingRuleVersion,
    ) {
        val attempt = attempt(command, AccountingAuditActions.POSTING_RULE_APPROVE)
        val submitter =
            makers.lastActorFor(
                command.organisationId,
                version.id,
                PostingRuleVersionTransition.SUBMIT,
            )
        controls.requireRecordedMakerOtherThan(attempt, submitter) {
            selfApproval("The actor who submitted a posting-rule version cannot approve it.")
        }
        controls.requireNotMaker(attempt, listOf(version.createdBy)) {
            selfApproval("The actor who authored a posting-rule version cannot approve it.")
        }
    }

    /** Refuses a retirement by the actor who activated the version, or by a system actor. */
    fun requireDifferentActorFromTheApprover(
        command: PostingRuleVersionTransitionCommand,
        version: PostingRuleVersion,
    ) {
        val approver =
            makers.lastActorFor(
                command.organisationId,
                version.id,
                PostingRuleVersionTransition.APPROVE,
            )
        controls.requireNotMaker(
            attempt(command, AccountingAuditActions.POSTING_RULE_RETIRE),
            listOf(approver),
        ) { selfApproval("The actor who activated a posting-rule version cannot retire it.") }
    }

    private fun attempt(
        command: PostingRuleVersionTransitionCommand,
        action: String,
    ) = ControlAttempt(
        actorId = command.actorId,
        organisationId = command.organisationId,
        action = action,
        resourceType = PostingRuleAuditWriter.RESOURCE_TYPE,
        resourceId = command.versionId,
    )

    private fun selfApproval(detail: String) =
        ForbiddenOperationException(
            code = PostingErrorCodes.POSTING_RULE_SELF_APPROVAL,
            safeDetail = detail,
        )

    /**
     * Refuses a retirement cutoff before the tenant's current business date.
     *
     * A backdated `effective_to` would leave every posting date between it and today with no
     * approved version, so a prior-period correction that must re-post under the rule in force on
     * its posting date could no longer be made. The business date, not the wall clock, is the
     * authority, because it is what the ledger itself posts by.
     *
     * Read **under a shared lock** on the `business_date` row, not with the plain lookup. A plain
     * read could answer D while a concurrent advance to D+1 commits before this retirement does,
     * which would persist a cutoff of D after the tenant had moved on - exactly the backdating
     * this check exists to refuse. `BusinessDateService.advance` updates that row, so it and a
     * retirement now serialise: whichever commits second sees the other's result.
     */
    fun requireNotBeforeTheBusinessDate(
        organisationId: UUID,
        closeOn: LocalDate,
    ) {
        val businessDate = lockedBusinessDate(organisationId)
        if (closeOn.isBefore(businessDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                safeDetail =
                    "A version cannot be retired before the current business date, " +
                        "$businessDate: the dates in between have already been governed by it.",
            )
        }
    }

    /**
     * Refuses a successor that does not take effect strictly after the tenant's current business
     * date (#365, RUL-01).
     *
     * Approving it closes the head's window the day before, so every date from there to today -
     * dates already posted under the head, whose `posting_request` rows still name it - would be
     * governed by the successor instead: the recorded version would no longer be the one in force
     * on the date it posted on, and a re-post or a correction for those dates would answer with
     * the new legs. This is retirement's guard, [requireNotBeforeTheBusinessDate], applied to the
     * other way a window is closed, with the same boundary: a retirement on the business date
     * keeps that day governed by the version it closes, so a successor may start the day after it
     * and not on it, where the head would be closed the day before today. It reads the date under
     * the same shared lock for the same reason. A posting date never exceeds the business date
     * (`chk_posting_request_dates`), so a successor strictly after it can strand no posting, and
     * nothing needs to look at the postings themselves.
     */
    fun requireSuccessionNotRetroactive(
        organisationId: UUID,
        head: PostingRuleVersion,
        successor: PostingRuleVersion,
    ) {
        val businessDate = lockedBusinessDate(organisationId)
        if (!successor.effectiveFrom.isAfter(businessDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                safeDetail =
                    "A successor must take effect after the current business date, " +
                        "$businessDate: version ${head.versionNumber} still governs that day and " +
                        "every day before it.",
            )
        }
    }

    /**
     * Refuses a version that closes no head but would take over dates already governed by another
     * rule of the event (#365, RUL-01).
     *
     * A first version, or one following a retired head, closes nothing - but starting back before
     * the business date it can still change which version answers a date that has already
     * happened: another rule of the event has been resolving those dates, and a rule that now
     * governs them as well takes them over (or ties with them), so a re-post, a correction or a
     * dry run answers with other legs than the ones posted. Neither the rival's window nor the
     * recorded versions change, so the window proof cannot see it. Refused when an approved
     * version of another rule of [rulesOfTheEvent] covers any date in
     * `[effective_from, business date)`.
     *
     * Deliberately blunt: it does not ask whether the two selectors could match one intent, so a
     * second product class's rule cannot start in the past under the first's either. A first
     * version with nothing else governing may still start in the past, and the business date is
     * not even read then, so a tenant still being configured is not blocked. The rules are held
     * under the locks approval already takes, so a rival cannot be approved in between.
     */
    fun requireNoGovernedDateReassigned(
        organisationId: UUID,
        version: PostingRuleVersion,
        rulesOfTheEvent: List<PostingRule>,
    ) {
        val rivals =
            rulesOfTheEvent
                .filter { it.id != version.ruleId }
                .flatMap { rules.findVersions(organisationId, it.id) }
                .filter { it.status.isApproved }
        if (rivals.isEmpty()) return
        val lastPastDate = lockedBusinessDate(organisationId).minusDays(1)
        val reassigned =
            rivals.firstOrNull {
                !it.effectiveFrom.isAfter(lastPastDate) &&
                    (it.effectiveTo == null || !it.effectiveTo.isBefore(version.effectiveFrom))
            }
        if (!version.effectiveFrom.isAfter(lastPastDate) && reassigned != null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                safeDetail =
                    "A version starting on ${version.effectiveFrom} would take over dates " +
                        "before the current business date that ${describeWindows(
                            listOf(reassigned),
                        )} " +
                        "of another rule has already governed.",
            )
        }
    }

    /**
     * The single open-ended head among [overlapped], or null when [successor] overlaps nothing.
     *
     * Anything else is a conflict the caller may not resolve by closing a window: a head that did
     * not start before the successor cannot be closed the day before it without ending before it
     * began, and an already-closed window cannot be closed again at all.
     */
    fun headToClose(
        overlapped: List<PostingRuleVersion>,
        successor: PostingRuleVersion,
    ): PostingRuleVersion? {
        if (overlapped.isEmpty()) return null
        // An open-ended approved window is necessarily the ACTIVE head:
        // chk_posting_rule_version_closed_when_ended gives every SUPERSEDED or RETIRED row an
        // effective_to. That is what lets the caller hand this straight to a SUPERSEDE transition,
        // which the lifecycle graph admits from ACTIVE only.
        val head = overlapped.singleOrNull()?.takeIf { it.effectiveTo == null }
        if (head == null) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                safeDetail =
                    "A successor taking effect on ${successor.effectiveFrom} would overlap " +
                        "${describeWindows(overlapped)}, which the rule has already governed.",
            )
        }
        if (!head.effectiveFrom.isBefore(successor.effectiveFrom)) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                safeDetail =
                    "A successor version must take effect after ${head.effectiveFrom}, when the " +
                        "current version began.",
            )
        }
        return head
    }

    /**
     * Locks every rule of the event the version belongs to, in id order, before anything else is
     * decided, so two approvals of rules that could tie take turns (#365).
     *
     * Without it each would read the other's version as still pending and both would activate. The
     * fixed order is what stops two approvals of one event from deadlocking; the version's own
     * rule is among those locked, so the later lock of it is a no-op. A version that does not
     * exist locks nothing, and the transition then refuses it as not found.
     */
    fun lockRulesOfTheEventOf(
        organisationId: UUID,
        versionId: UUID,
    ): List<PostingRule> {
        val version = rules.findVersion(organisationId, versionId)
        val rule = version?.let { rules.findRule(organisationId, it.ruleId) }
        return rule
            ?.let { rules.lockRulesForEvent(organisationId, it.selector.eventCode) }
            .orEmpty()
    }

    /**
     * Refuses a version whose rule would tie another rule of the event on a date both are in force
     * (#365, RUL-03).
     *
     * Two rules of one event that match the same intent at the same specificity cannot be
     * resolved - [PostingRulePolicy.select] fails every such posting as
     * `accounting.posting_rule_ambiguous` - and a posting is a product transaction that fails with
     * it. A version activates open-ended, so a rival conflicts when any approved version of it
     * governs [version]'s first day or a later one. Creating a rule is not refused for the tie: a
     * rule with no version in force is inert, and this is the moment it stops being.
     */
    fun requireNoSelectorOverlap(
        organisationId: UUID,
        version: PostingRuleVersion,
        rulesOfTheEvent: List<PostingRule>,
    ) {
        // Fails closed (#393): approval locks the event of this version's own rule, so the rule is
        // always in the set. Missing, it is a caller defect, and returning would approve unchecked.
        val rule =
            checkNotNull(rulesOfTheEvent.firstOrNull { it.id == version.ruleId }) {
                "rule ${version.ruleId} of version ${version.id} is not among the rules locked " +
                    "for its event; the selector-overlap check cannot run"
            }
        PostingRulePolicy.sameSpecificityRivals(rule, rulesOfTheEvent).forEach { rival ->
            val inForce =
                rules
                    .findVersions(organisationId, rival.id)
                    .firstOrNull { it.governsAnyDateFrom(version.effectiveFrom) }
            if (inForce != null) {
                throw ConflictException(
                    code = PostingErrorCodes.POSTING_RULE_SELECTOR_OVERLAP,
                    safeDetail =
                        "Rule '${rival.code}' matches the same intents as rule '${rule.code}' at " +
                            "the same specificity and has ${describeWindows(listOf(inForce))} in " +
                            "force; approving this version from ${version.effectiveFrom} would " +
                            "make selection ambiguous.",
                )
            }
        }
    }

    private fun describeWindows(versions: List<PostingRuleVersion>) =
        versions.sortedBy { it.effectiveFrom }.joinToString(", ") { version ->
            "version ${version.versionNumber} " +
                "(${version.effectiveFrom} to ${version.effectiveTo ?: "open-ended"})"
        }

    private fun lockedBusinessDate(organisationId: UUID): LocalDate =
        businessDates.currentBusinessDateForPosting(organisationId)?.businessDate
            ?: throw ConflictException(
                code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                safeDetail = "The organisation has no initialised business date.",
            )

    /** Stale-edit refusals. */
    companion object {
        /**
         * The one refusal every stale-edit path raises, so the comparison under the lock and the
         * store's compare-and-set cannot answer a retrying caller differently.
         */
        fun staleEdit(): ConflictException =
            ConflictException(
                code = PostingErrorCodes.POSTING_RULE_VERSION_STALE,
                safeDetail = "The version changed since it was read; reload and retry.",
            )
    }
}

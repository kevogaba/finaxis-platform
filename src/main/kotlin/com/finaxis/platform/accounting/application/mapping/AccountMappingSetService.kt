package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.orKeep
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rates.recordSuccess
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetAggregate
import com.finaxis.platform.accounting.domain.AccountMappingSetLifecycle
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountMappingSetTransition
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.UuidLockOrder
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Account-role mapping sets (#518, ADR 0061 D2, W1, B3): a named, approved, effectively immutable
 * map from each [AccountRole] to one GL account, which a posting names to resolve its rule's roles.
 *
 * The lifecycle follows the posting rule's, because it is the same control: a person proposes a
 * `DRAFT` and only its author amends or submits it; a second person approves, returns or retires
 * it, never the one who created or submitted it; a draft is withdrawn by its author, or by an
 * approver recovering an orphan (ruling R8). Every act locks the set first, then the accounts it
 * maps, in ascending id (R5, the order [GlAccountStore.lockForPosting] takes), so an approval and
 * an account's deactivation cannot each miss the other.
 *
 * Compatibility with the posting rules (A6, [AccountMappingCompatibility]) is checked at the two
 * acts that could make a pair unpostable: submission and approval of a set, which read every
 * approved rule version that still governs today or later (R2).
 */
@Service
@Suppress("TooManyFunctions", "LongParameterList")
class AccountMappingSetService(
    private val sets: AccountMappingSetStore,
    private val accounts: GlAccountStore,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val transitions: TransitionExecutor,
    private val changes: AccountMappingSetChangeRecorder,
    private val compatibility: AccountMappingCompatibility,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /**
     * Creates a `DRAFT` set with its mappings. One to eighteen mappings, each role at most once;
     * every account must be mappable to its role. A code another live set holds is 409.
     */
    @Transactional
    fun create(command: CreateAccountMappingSetCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_PROPOSE,
        )
        val attempt = attempt(command.actorId, command.organisationId, CREATE, null)
        controls.requireAccountableActor(attempt)
        requireCode(command.code)
        requireName(command.name)
        requireDescription(command.description)
        requireMappings(command.organisationId, command.mappings)
        val created =
            try {
                sets.insert(
                    NewAccountMappingSet(
                        organisationId = command.organisationId,
                        code = command.code,
                        name = command.name,
                        description = command.description,
                        actorId = command.actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PostingErrorCodes.MAPPING_SET_DUPLICATE,
                    safeDetail = "A mapping set with this code already exists.",
                    cause = ex,
                )
            }
        sets.replaceMappings(command.organisationId, created.id, command.mappings, command.actorId)
        changes.created(command.actorId, created, command.mappings)
        auditService.recordSuccess(
            attempt.copy(resourceId = created.id),
            AuditSeverity.MEDIUM,
            mapOf(AccountingAuditCommands.LINE_COUNT to command.mappings.size),
        )
        return created
    }

    /**
     * Amends a `DRAFT` set's name, description and mappings. Only its author may, and only from the
     * row version the author read: a set changed since is 409 `accounting.mapping_set_stale`.
     */
    @Transactional
    fun amend(command: AmendAccountMappingSetCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_PROPOSE,
        )
        val attempt = attempt(command.actorId, command.organisationId, AMEND, command.setId)
        controls.requireAccountableActor(attempt)
        command.name?.let(::requireName)
        (command.description as? Patch.Set)?.let { requireDescription(it.value) }
        command.mappings?.let { requireMappings(command.organisationId, it) }
        val set = lockedSet(command.organisationId, command.setId)
        if (set.status != AccountMappingSetStatus.DRAFT) {
            throw transitionNotAllowed(set.status)
        }
        if (set.createdBy != command.actorId) {
            controls.refuse(attempt, notTheMaker())
        }
        val beforeMappings = sets.findMappings(command.organisationId, set.id)
        val amended =
            set
                .takeIf { it.rowVersion == command.expectedRowVersion }
                ?.let {
                    sets.updateDraft(
                        it,
                        command.name ?: it.name,
                        command.description.orKeep(it.description),
                        command.actorId,
                    )
                } ?: throw stale()
        val afterMappings =
            command.mappings?.also {
                sets.replaceMappings(command.organisationId, set.id, it, command.actorId)
            } ?: beforeMappings
        changes.amended(command.actorId, set, amended, beforeMappings, afterMappings)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            mapOf(AccountingAuditCommands.LINE_COUNT to afterMappings.size),
        )
        return amended
    }

    /**
     * Submits a `DRAFT` for approval. The author's act. Re-checks every mapping against its
     * account and the approved rule versions the set would be used by, so a set that cannot post
     * is refused here rather than at approval.
     */
    @Transactional
    fun submit(command: AccountMappingSetDecisionCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_PROPOSE,
        )
        val attempt = attempt(command, SUBMIT)
        controls.requireAccountableActor(attempt)
        val set = lockedSet(command.organisationId, command.setId)
        requireLegal(set, AccountMappingSetTransition.SUBMIT)
        if (set.createdBy != command.actorId) {
            controls.refuse(attempt, notTheMaker())
        }
        requireAsRead(set, command)
        val mappings = sets.findMappings(command.organisationId, set.id)
        mappings.forEach { requireMappableNow(command.organisationId, it) }
        compatibility.requireSetFitsRules(command.organisationId, roleMap(mappings))
        val submitted = move(set, AccountMappingSetTransition.SUBMIT, command)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            facts(submitted) + mapOf(AccountingAuditCommands.LINE_COUNT to mappings.size),
        )
        return submitted
    }

    /**
     * Approves a pending set. A second person's act: neither its creator nor its submitter. The
     * mapped accounts are locked in ascending id and re-checked, then the set is checked against
     * the approved rule versions it would be used by. `HIGH`: it changes what a rule posts.
     */
    @Transactional
    fun approve(command: AccountMappingSetDecisionCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
        )
        val attempt = attempt(command, APPROVE)
        controls.requireAccountableActor(attempt)
        val set = lockedSet(command.organisationId, command.setId)
        requireLegal(set, AccountMappingSetTransition.APPROVE)
        controls.requireNotMaker(attempt, listOf(set.createdBy, set.submittedBy)) {
            selfApproval()
        }
        requireAsRead(set, command)
        val mappings = sets.findMappings(command.organisationId, set.id)
        lockMappedAccounts(command.organisationId, mappings)
        compatibility.requireSetFitsRules(command.organisationId, roleMap(mappings))
        val approved =
            move(set, AccountMappingSetTransition.APPROVE, command, approvedBy = command.actorId)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(approved) +
                mapOf(AccountingAuditCommands.LINE_COUNT to mappings.size) +
                requestedBy(set),
        )
        return approved
    }

    /** Returns a pending set to `DRAFT` with a required reason. The checker's act. */
    @Transactional
    fun returnToDraft(command: AccountMappingSetDecisionCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
        )
        val attempt = attempt(command, RETURN)
        controls.requireAccountableActor(attempt)
        requireReason(attempt, command.reason)
        val set = lockedSet(command.organisationId, command.setId)
        val returned = move(set, AccountMappingSetTransition.RETURN, command)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            facts(returned) + AccountingAuditCommands.reasonLength(command.reason),
        )
        return returned
    }

    /**
     * Withdraws a `DRAFT`, with a reason. Its author may do it under `account_mapping.propose`;
     * anyone else needs `account_mapping.approve`, the recovery path for an orphaned draft (R8).
     */
    @Transactional
    fun cancel(command: AccountMappingSetDecisionCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        requireSomeCancelPermission(command)
        val attempt = attempt(command, CANCEL)
        controls.requireAccountableActor(attempt)
        requireReason(attempt, command.reason)
        val set = lockedSet(command.organisationId, command.setId)
        if (set.createdBy != command.actorId) {
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
            )
        }
        val cancelled = move(set, AccountMappingSetTransition.CANCEL, command)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            facts(cancelled) + AccountingAuditCommands.reasonLength(command.reason),
        )
        return cancelled
    }

    /**
     * Retires an approved set, with a reason. Never by the person who approved it (R8): the
     * retirer is a second person, so a set's approval and its retirement are two acts.
     */
    @Transactional
    fun retire(command: AccountMappingSetDecisionCommand): AccountMappingSet {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
        )
        val attempt = attempt(command, RETIRE)
        controls.requireAccountableActor(attempt)
        requireReason(attempt, command.reason)
        val set = lockedSet(command.organisationId, command.setId)
        requireLegal(set, AccountMappingSetTransition.RETIRE)
        controls.requireNotMaker(attempt, listOf(set.decidedBy)) {
            ForbiddenOperationException(
                code = PostingErrorCodes.MAPPING_SET_RETIRER_IS_APPROVER,
                safeDetail = "The person who approved a mapping set cannot retire it.",
            )
        }
        val retired = move(set, AccountMappingSetTransition.RETIRE, command)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(retired) + AccountingAuditCommands.reasonLength(command.reason),
        )
        return retired
    }

    // ---- mechanics --------------------------------------------------------------------------

    /**
     * Moves [set] by [transition] as a compare-and-set on its status and row version, then runs the
     * transition through the shared executor (one log row), and records the configuration change.
     */
    private fun move(
        set: AccountMappingSet,
        transition: AccountMappingSetTransition,
        command: AccountMappingSetDecisionCommand,
        approvedBy: UUID? = null,
    ): AccountMappingSet {
        val definition = requireLegal(set, transition)
        requireAsRead(set, command)
        val moved =
            sets.move(
                set,
                AccountMappingSetMove(
                    to = definition.to,
                    actorId = command.actorId,
                    reason = command.reason,
                    at = OffsetDateTime.now(clock),
                ),
            ) ?: throw stale()
        transitions.execute(
            TransitionExecution(
                aggregate = AccountMappingSetAggregate(set.id, set.status),
                graph = AccountMappingSetLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = ACTOR_TYPE_USER, id = command.actorId.toString()),
                command =
                    TransitionCommand(
                        reason = command.reason,
                        metadata = mapOf(ORGANISATION_ID to command.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        changes.transitioned(command.actorId, set, moved, approvedBy)
        return moved
    }

    /** The transition the graph allows from the set's status, or 409 when it allows none. */
    private fun requireLegal(
        set: AccountMappingSet,
        transition: AccountMappingSetTransition,
    ) = try {
        AccountMappingSetLifecycle.GRAPH.requireDefinition(set.status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = PostingErrorCodes.MAPPING_SET_TRANSITION_NOT_ALLOWED,
            safeDetail =
                "A ${set.status} mapping set cannot undergo ${transition.name}.",
            cause = ex,
        )
    }

    /** The decision was taken on [set] as it stands, when the caller said which version it read. */
    private fun requireAsRead(
        set: AccountMappingSet,
        command: AccountMappingSetDecisionCommand,
    ) {
        if (command.expectedRowVersion != null && set.rowVersion != command.expectedRowVersion) {
            throw stale()
        }
    }

    private fun lockedSet(
        organisationId: UUID,
        setId: UUID,
    ): AccountMappingSet =
        sets.lockForChange(organisationId, setId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.MAPPING_SET_NOT_FOUND,
                safeDetail = "The account mapping set does not exist.",
            )

    /** Locks each mapped account in ascending id, then re-checks each mapping against it. */
    private fun lockMappedAccounts(
        organisationId: UUID,
        mappings: List<AccountMapping>,
    ) {
        val locked =
            UuidLockOrder
                .sorted(mappings.map { it.glAccountId })
                .associateWith { accounts.lockForPosting(organisationId, it) }
        mappings.forEach { AccountMappingPolicy.requireMappable(it.role, locked[it.glAccountId]) }
    }

    private fun requireMappableNow(
        organisationId: UUID,
        mapping: AccountMapping,
    ) = AccountMappingPolicy.requireMappable(
        mapping.role,
        accounts.findById(organisationId, mapping.glAccountId),
    )

    private fun requireSomeCancelPermission(command: AccountMappingSetDecisionCommand) {
        try {
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.ACCOUNT_MAPPING_PROPOSE,
            )
        } catch (refused: MissingPermissionException) {
            if (refused.permissionCode != AccountingPermissions.ACCOUNT_MAPPING_PROPOSE) {
                throw refused
            }
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
            )
        }
    }

    private fun requireReason(
        attempt: ControlAttempt,
        reason: String?,
    ) {
        controls.requireReason(
            attempt,
            reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.MAPPING_SET_REASON_REQUIRED,
                    safeDetail = "This account mapping set operation requires a reason.",
                )
            },
        )
    }

    /** One to eighteen mappings, each role at most once, each account mappable to its role. */
    private fun requireMappings(
        organisationId: UUID,
        mappings: List<AccountMapping>,
    ) {
        val roles = mappings.map { it.role }
        if (mappings.isEmpty() || mappings.size > AccountRole.entries.size ||
            roles.distinct().size != roles.size
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.MAPPING_SET_INVALID,
                safeDetail =
                    "A mapping set maps each role at most once, and has one to " +
                        "${AccountRole.entries.size} mappings.",
            )
        }
        mappings.forEach { requireMappableNow(organisationId, it) }
    }

    private fun requireCode(code: String) {
        if (!CODE.matches(code)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.MAPPING_SET_INVALID,
                safeDetail = "A mapping set code is upper-case letters, digits, '.', '_' or '-'.",
            )
        }
    }

    /** A name of one to 200 code points that is not blank. */
    private fun requireName(name: String) {
        if (name.isBlank() || name.codePointCount(0, name.length) > MAX_NAME) {
            throw invalidText("A mapping set needs a name of one to $MAX_NAME characters.")
        }
    }

    /** A description of at most 1000 code points, when one is given. */
    private fun requireDescription(description: String?) {
        if (description != null && description.codePointCount(0, description.length) > MAX_DESC) {
            throw invalidText("A mapping set's description is at most $MAX_DESC characters.")
        }
    }

    private fun invalidText(detail: String) =
        InvalidOperationException(code = PostingErrorCodes.MAPPING_SET_INVALID, safeDetail = detail)

    private fun roleMap(mappings: List<AccountMapping>): Map<AccountRole, UUID> =
        mappings.associate { it.role to it.glAccountId }

    /** A pending set always has a submitter: the database holds it (`V69`). */
    private fun requestedBy(set: AccountMappingSet): Map<String, Any?> =
        mapOf(
            AccountingAuditCommands.REQUESTED_BY to
                checkNotNull(set.submittedBy) { "a pending mapping set records its submitter" }
                    .toString(),
        )

    private fun facts(set: AccountMappingSet): Map<String, Any?> =
        mapOf(AccountingAuditCommands.STATUS to set.status.name)

    private fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.MAPPING_SET_SELF_APPROVAL,
            safeDetail = "The person who created or submitted a mapping set cannot approve it.",
        )

    private fun notTheMaker() =
        ForbiddenOperationException(
            code = PostingErrorCodes.MAPPING_SET_NOT_THE_MAKER,
            safeDetail = "Only the author of a mapping set may amend or submit it.",
        )

    private fun transitionNotAllowed(status: AccountMappingSetStatus) =
        ConflictException(
            code = PostingErrorCodes.MAPPING_SET_TRANSITION_NOT_ALLOWED,
            safeDetail = "Only a DRAFT mapping set can be amended; a $status set is frozen.",
        )

    private fun stale() =
        ConflictException(
            code = PostingErrorCodes.MAPPING_SET_STALE,
            safeDetail = "The mapping set changed while it was being changed.",
        )

    private fun attempt(
        command: AccountMappingSetDecisionCommand,
        action: String,
    ) = attempt(command.actorId, command.organisationId, action, command.setId)

    private fun attempt(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        setId: UUID?,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = setId,
    )

    private companion object {
        const val RESOURCE_TYPE = "ACCOUNT_MAPPING_SET"
        const val ACTOR_TYPE_USER = "USER"
        const val ORGANISATION_ID = "organisationId"
        const val MAX_NAME = 200
        const val MAX_DESC = 1000
        val CODE = Regex("^[A-Z0-9][A-Z0-9_.-]{0,63}$")

        val CREATE = AccountingAuditActions.ACCOUNT_MAPPING_CREATE
        val AMEND = AccountingAuditActions.ACCOUNT_MAPPING_AMEND
        val SUBMIT = AccountingAuditActions.ACCOUNT_MAPPING_SUBMIT
        val APPROVE = AccountingAuditActions.ACCOUNT_MAPPING_APPROVE
        val RETURN = AccountingAuditActions.ACCOUNT_MAPPING_RETURN
        val CANCEL = AccountingAuditActions.ACCOUNT_MAPPING_CANCEL
        val RETIRE = AccountingAuditActions.ACCOUNT_MAPPING_RETIRE
    }
}

/** A proposal by [actorId] of a set named [code], with its [mappings]. */
data class CreateAccountMappingSetCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val mappings: List<AccountMapping>,
)

/**
 * An amendment of a draft. [expectedRowVersion] is the row version the author read; [name] null
 * keeps the name, [description] is [Patch.Unchanged] to keep it, and [mappings] null keeps them.
 */
data class AmendAccountMappingSetCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val setId: UUID,
    val expectedRowVersion: Long,
    val name: String? = null,
    val description: Patch<String?> = Patch.Unchanged,
    val mappings: List<AccountMapping>? = null,
)

/** A status act on one set: submit, approve, return, cancel or retire, with a [reason] if due. */
data class AccountMappingSetDecisionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val setId: UUID,
    val reason: String? = null,
    val expectedRowVersion: Long? = null,
)

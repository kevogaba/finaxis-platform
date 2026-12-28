package com.finaxis.platform.accounting.application.classification

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountMakerResolver
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.requireAuthor
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ClassificationChanges
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Replaces an account's classifications with [classifications], as a whole set.
 *
 * [expectedLineIds] is the reporting lines the caller read the account with, or null to replace
 * whatever is there. A set that changed since is refused, so that two people who edit it at once
 * do not overwrite each other. The set is short and is its own version, so nothing is counted.
 */
data class ClassifyGlAccountCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val classifications: List<AccountClassification>,
    val expectedLineIds: Set<UUID>? = null,
)

/**
 * Classifies accounts to the pack's reporting lines (#521, ADR 0061 B6, R3 to R5).
 *
 * A replacement of the whole set, taken under the account's row lock, so two administrators
 * serialise and the change log keeps both. A draft's set is part of the draft and is its author's
 * alone; a live (`ACTIVE` or `INACTIVE`) account is reclassified in a single step under
 * `gl_account.update` and must stay complete; a submitted or cancelled account is not changed.
 * Every write is recorded in the configuration change log and audited. With no pack in force
 * nothing is classified, but an empty set still clears the account's rows.
 */
@Service
@Suppress("LongParameterList")
class GlAccountClassificationService(
    private val accounts: GlAccountStore,
    private val makers: GlAccountMakerResolver,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val requirements: ClassificationRequirements,
    private val classifications: GlAccountClassificationStore,
    private val changes: ConfigurationChangeRecorder,
    private val auditService: AuditService,
) {
    /** Replaces the account's classifications and returns the new set. */
    @Transactional
    fun classify(command: ClassifyGlAccountCommand): List<AccountClassification> {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_UPDATE,
        )
        controls.requireAccountableActor(
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.GL_ACCOUNT_CLASSIFY,
                resourceType = RESOURCE_TYPE,
                resourceId = command.accountId,
            ),
        )
        val pack = requirements.packOf(command.organisationId)
        if (pack == null && command.classifications.isNotEmpty()) {
            throw ConflictException(
                code = PostingErrorCodes.CLASSIFICATION_PACK_MISSING,
                safeDetail = "The organisation has no regulatory pack in force.",
            )
        }
        val account = lockedAmendable(command)
        requireUnchanged(command, pack)
        pack?.let { requireAcceptable(account, command.classifications, it) }
        apply(account, command.classifications, command.actorId, approvedBy = null)
        return classifications.of(command.organisationId, command.accountId)
    }

    /** Asked under the account's lock, and in the lines the reads show. */
    private fun requireUnchanged(
        command: ClassifyGlAccountCommand,
        pack: ClassificationRequirements.ActivePack?,
    ) {
        val expected = command.expectedLineIds ?: return
        val stored = classifications.of(command.organisationId, command.accountId)
        if (requirements.shownLineIds(stored, pack) != expected) {
            throw ConflictException(
                code = PostingErrorCodes.CLASSIFICATIONS_CHANGED,
                safeDetail =
                    "The account's reporting lines changed since they were read; read them again.",
            )
        }
    }

    /**
     * Writes [proposed] as the account's set, records each changed key and audits it; nothing when
     * nothing differs. The caller has validated the set and holds the account's lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun apply(
        account: GlAccount,
        proposed: List<AccountClassification>,
        actorId: UUID,
        approvedBy: UUID?,
    ) {
        val current = classifications.of(account.organisationId, account.id)
        val difference = ClassificationChanges.between(current, proposed)
        if (difference.isEmpty) return
        classifications.replace(account.organisationId, account.id, difference, actorId)
        record(account, difference, actorId, approvedBy)
        audit(account, actorId)
    }

    private fun requireAcceptable(
        account: GlAccount,
        proposed: List<AccountClassification>,
        pack: ClassificationRequirements.ActivePack,
    ) {
        requirements.requireValid(account, proposed, pack)
        if (account.status != GlAccountStatus.DRAFT) {
            requirements.requireComplete(account, proposed, pack)
        }
    }

    private fun lockedAmendable(command: ClassifyGlAccountCommand): GlAccount {
        val account =
            accounts.lockForStateChange(command.organisationId, command.accountId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                    safeDetail = "The general-ledger account does not exist.",
                )
        if (account.status !in AMENDABLE) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_AMENDABLE,
                safeDetail = "A ${account.status} account cannot be reclassified.",
            )
        }
        if (account.status == GlAccountStatus.DRAFT) {
            requireAuthor(makers, command.organisationId, command.accountId, command.actorId)
        }
        return account
    }

    private fun record(
        account: GlAccount,
        difference: ClassificationChanges,
        actorId: UUID,
        approvedBy: UUID?,
    ) {
        fun column(item: AccountClassification) = "${item.scheme.name}.${item.statementCode}"
        changes.record(
            ConfigurationChange(
                organisationId = account.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = RESOURCE_TYPE,
                entityId = account.id,
                tableAffected = TABLE,
                columns =
                    difference.added.map { ColumnChange.added(column(it), it.reportingLineId) } +
                        difference.modified.map { (before, after) ->
                            ColumnChange.modified(
                                column(after),
                                before.reportingLineId,
                                after.reportingLineId,
                            )
                        } +
                        difference.deleted.map {
                            ColumnChange.deleted(column(it), it.reportingLineId)
                        },
                approvedBy = approvedBy,
            ),
        )
    }

    private fun audit(
        account: GlAccount,
        actorId: UUID,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = actorId,
                organisationId = account.organisationId,
                action = AccountingAuditActions.GL_ACCOUNT_CLASSIFY,
                resourceType = RESOURCE_TYPE,
                resourceId = account.id,
                severity =
                    if (account.status == GlAccountStatus.DRAFT) {
                        AuditSeverity.MEDIUM
                    } else {
                        AuditSeverity.HIGH
                    },
                facts =
                    mapOf(
                        AccountingAuditCommands.ACCOUNT_CODE to account.code.value,
                        AccountingAuditCommands.STATUS to account.status.name,
                    ),
            ),
        )
    }

    private companion object {
        const val MODULE = "accounting"
        const val RESOURCE_TYPE = "GL_ACCOUNT"
        const val TABLE = "gl_account_classification"
        val AMENDABLE =
            setOf(GlAccountStatus.DRAFT, GlAccountStatus.ACTIVE, GlAccountStatus.INACTIVE)
    }
}

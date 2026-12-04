package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountField
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.changedFieldsTo
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes the audit rows of chart-of-accounts creation and amendment (#368, COA-10), all through
 * [AccountingAuditCommands].
 *
 * The lifecycle transitions (submit, approve, reject, deactivate) already have their own rows,
 * written beside their transition-log row. Creating an account and amending one are not
 * transitions, so before this they left only `created_by` and `updated_by` on the row: nobody could
 * reconstruct who renamed an approved account, or when.
 *
 * **No row carries a name or a description.** Both are typed text, `audit_event` is append-only and
 * kept for at least seven years, and every `audit.view` holder reads it with no accounting
 * permission (#366). So a row says *that* the name changed and how long the new one is, never what
 * it says, and an amendment lists which fields it changed from a closed vocabulary
 * ([GlAccountField]). The consequence is real and accepted: the row proves who renamed which
 * account and when, and not what it was called before, which is kept nowhere.
 *
 * The action names spell the permission codes (`gl_account.create`, `gl_account.update`), as for
 * submit, and are registered among the routine actions of [AccountingAuditActions]: neither is a
 * high-risk operation the audit-coverage ratchet tracks. An amendment is nonetheless `HIGH` once
 * the account has left `DRAFT`, because an approved account's name and description are on every
 * report (and a withdrawn account's control classification is what a reconciliation proof is
 * keyed on), and nobody approves a change to them.
 */
@Component
class GlAccountAuditWriter(
    private val auditService: AuditService,
) {
    /** Records that [account] was created, as a `DRAFT`. */
    fun created(
        actorId: UUID,
        account: GlAccount,
    ) = record(
        actorId = actorId,
        action = AccountingAuditActions.GL_ACCOUNT_CREATE,
        account = account,
        severity = AuditSeverity.MEDIUM,
        facts =
            AccountingAuditCommands.lengthOf(AccountingAuditCommands.NAME_LENGTH, account.name) +
                parentFact(account.parentAccountId),
    )

    /**
     * Records that [before] became [after], listing the fields that changed.
     *
     * A name change adds the new name's length and a move adds the new parent; the code is the one
     * the account has *after* the amendment, and [GlAccount.rowVersion] of [before] is the version
     * the amendment started from.
     */
    fun amended(
        actorId: UUID,
        before: GlAccount,
        after: GlAccount,
    ) {
        val changed = before.changedFieldsTo(after)
        record(
            actorId = actorId,
            action = AccountingAuditActions.GL_ACCOUNT_UPDATE,
            account = after,
            severity =
                if (before.status == GlAccountStatus.DRAFT) {
                    AuditSeverity.MEDIUM
                } else {
                    AuditSeverity.HIGH
                },
            facts =
                mapOf(
                    AccountingAuditCommands.AMENDED_FROM_ROW_VERSION to before.rowVersion,
                    AccountingAuditCommands.CHANGED_FIELDS to changed.map { it.name },
                ) + changedFacts(changed, after),
        )
    }

    private fun changedFacts(
        changed: List<GlAccountField>,
        after: GlAccount,
    ): Map<String, Any?> =
        (
            if (GlAccountField.NAME in changed) {
                AccountingAuditCommands.lengthOf(AccountingAuditCommands.NAME_LENGTH, after.name)
            } else {
                emptyMap()
            }
        ) +
            (
                if (GlAccountField.PARENT in changed) {
                    parentFact(after.parentAccountId)
                } else {
                    emptyMap()
                }
            )

    private fun parentFact(parentAccountId: UUID?): Map<String, Any?> =
        if (parentAccountId == null) {
            emptyMap()
        } else {
            mapOf(AccountingAuditCommands.PARENT_ACCOUNT_ID to parentAccountId.toString())
        }

    private fun record(
        actorId: UUID,
        action: String,
        account: GlAccount,
        severity: AuditSeverity,
        facts: Map<String, Any?>,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = actorId,
                organisationId = account.organisationId,
                action = action,
                resourceType = RESOURCE_TYPE_GL_ACCOUNT,
                resourceId = account.id,
                severity = severity,
                facts =
                    mapOf(
                        AccountingAuditCommands.ACCOUNT_CODE to account.code.value,
                        AccountingAuditCommands.STATUS to account.status.name,
                    ) + facts,
            ),
        )
    }

    private companion object {
        const val RESOURCE_TYPE_GL_ACCOUNT = "GL_ACCOUNT"
    }
}

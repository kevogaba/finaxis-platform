package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records GL account creation, amendment and lifecycle transitions in the configuration change log
 * (#504, ADR 0060 D9; ERD "Writing a change row").
 *
 * The change log is separate from `audit_event` and keeps the values the audit rows never do: the
 * account's configuration, column by column, with its old and new values. Configuration text (the
 * name and description) is stored in clear (ERD "Writing a change row", decision B); the
 * accounting audit rows keep their free-text rule unchanged, since neither value reaches them
 * from here.
 *
 * The fields recorded are a fixed list, so a column added to [GlAccount] later is not logged until
 * it is named here. `status_reason`, `row_version` and the audit columns are never recorded.
 *
 * Every call joins the caller's transaction through [ConfigurationChangeRecorder] (`MANDATORY`),
 * so a row commits or rolls back with the write it describes.
 */
@Component
class GlAccountChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records the account's stored columns as added; a `null` column has no value to record. */
    fun created(
        actorId: UUID,
        account: GlAccount,
    ) {
        record(
            actorId = actorId,
            account = account,
            approvedBy = null,
            columns =
                snapshot(account).mapNotNull { (column, value) ->
                    value?.let { ColumnChange.added(column, it) }
                },
        )
    }

    /** Records the columns that [before] and [after] differ on, each as a modification. */
    fun amended(
        actorId: UUID,
        before: GlAccount,
        after: GlAccount,
    ) {
        record(
            actorId = actorId,
            account = after,
            approvedBy = null,
            columns = diff(before, after),
        )
    }

    /**
     * Records a lifecycle transition as the modifications it made, with [approvedBy] set on an
     * approval (ERD "Writing a change row", decision E). The status is always among them.
     */
    fun transitioned(
        actorId: UUID,
        before: GlAccount,
        after: GlAccount,
        approvedBy: UUID?,
    ) {
        record(
            actorId = actorId,
            account = after,
            approvedBy = approvedBy,
            columns = diff(before, after),
        )
    }

    /** The columns whose normalised values differ; an unchanged column has no change. */
    private fun diff(
        before: GlAccount,
        after: GlAccount,
    ): List<ColumnChange> =
        snapshot(before).zip(snapshot(after)).mapNotNull { (old, new) ->
            ColumnChange.diff(old.first, old.second, new.second)
        }

    private fun record(
        actorId: UUID,
        account: GlAccount,
        approvedBy: UUID?,
        columns: List<ColumnChange>,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = account.organisationId,
                actorId = actorId,
                module = ACCOUNTING_MODULE,
                entityType = GL_ACCOUNT_ENTITY,
                entityId = account.id,
                tableAffected = GL_ACCOUNT_TABLE,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    /** The recorded columns of [account], in their physical names, in a fixed order. */
    private fun snapshot(account: GlAccount): List<Pair<String, Any?>> =
        listOf(
            "account_code" to account.code.value,
            "account_name" to account.name,
            "description" to account.description,
            "account_class" to account.accountClass,
            "account_usage" to account.usage,
            "parent_account_id" to account.parentAccountId,
            "is_contra_account" to account.isContraAccount,
            "manual_posting_allowed" to account.manualPostingAllowed,
            "is_control_account" to account.isControlAccount,
            "control_subledger_kind" to account.controlSubledgerKind,
            "currency_code" to account.currencyCode,
            "designation" to account.designation,
            "is_monetary" to account.isMonetary,
            "balance_watch" to account.balanceWatch,
            "status" to account.status,
        )

    private companion object {
        const val ACCOUNTING_MODULE = "accounting"
        const val GL_ACCOUNT_ENTITY = "GL_ACCOUNT"
        const val GL_ACCOUNT_TABLE = "gl_account"
    }
}

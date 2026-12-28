package com.finaxis.platform.accounting.application.classification

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The rules a set of classifications must meet (ADR 0061 D6, B6, R2, R5, R6), judged against the
 * tenant's pack on its business date.
 */
@Component
class ClassificationRequirements(
    private val packs: ReportingPackPolicy,
    private val lines: ReportingLineStore,
    private val classifications: GlAccountClassificationStore,
    private val dates: AccountingBusinessDateLookup,
) {
    /** The pack in force and the date it is read on. */
    data class ActivePack(
        val pack: ReportingPack,
        val asOf: LocalDate,
    )

    /** The tenant's pack today; null without a business date or a binding. */
    fun packOf(organisationId: UUID): ActivePack? {
        val date = dates.currentBusinessDate(organisationId)?.businessDate ?: return null
        return packs.packOf(organisationId, date)?.let { ActivePack(it, date) }
    }

    /**
     * Refuses a set that could not be stored: too long or a scheme and form twice, a line that is
     * not a line of [pack] in force with the same scheme and form, or a scheme the account does
     * not take. An empty list is always valid here.
     */
    fun requireValid(
        account: GlAccount,
        proposed: List<AccountClassification>,
        pack: ActivePack,
    ) {
        requireBoundedAndUnique(proposed)
        val found = linesOf(proposed)
        proposed.forEach { item ->
            val line = found[item.reportingLineId]
            requireLineOf(line, item, pack)
            requireApplies(account, item)
            requireNoEquityAsCash(account, line)
        }
    }

    private fun requireBoundedAndUnique(proposed: List<AccountClassification>) {
        val keys = proposed.distinctBy { it.scheme to it.statementCode }.size
        if (proposed.size > MAXIMUM || keys != proposed.size) {
            throw invalid(
                PostingErrorCodes.CLASSIFICATION_INVALID,
                "Give at most $MAXIMUM classifications, one per scheme and statement code.",
            )
        }
    }

    private fun requireLineOf(
        line: ReportingLine?,
        item: AccountClassification,
        pack: ActivePack,
    ) {
        val matches =
            line?.takeIf { it.isInForce(pack.pack.packId, pack.asOf) }?.let {
                it.scheme to it.statementCode
            } == item.scheme to item.statementCode
        if (!matches) {
            throw invalid(
                PostingErrorCodes.CLASSIFICATION_LINE_INVALID,
                "Each classification names a line in force of the tenant's pack, under its " +
                    "own scheme and statement code.",
            )
        }
    }

    private fun requireApplies(
        account: GlAccount,
        item: AccountClassification,
    ) {
        val postable = account.usage == AccountUsage.POSTABLE
        if (!postable || !item.scheme.appliesTo(account.accountClass)) {
            throw notApplicable()
        }
    }

    /** Equity is never cash: a cash line would take it out of every section of the cash flow. */
    private fun requireNoEquityAsCash(
        account: GlAccount,
        line: ReportingLine?,
    ) {
        if (account.accountClass == AccountClass.EQUITY && line?.section == CashFlowSection.CASH) {
            throw invalid(
                PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE,
                "An equity account cannot be classified to a cash and cash equivalents line.",
            )
        }
    }

    /**
     * Refuses [account] with [proposed] rows when it may not carry them: a header carries none,
     * and a postable account lacks none of the schemes its pack requires that apply to it, each
     * held by at least one line of the pack in force, or by a replaced line whose successor is in
     * force. Without a pack nothing is required.
     * A caller that has already resolved the pack passes it as [resolved].
     */
    fun requireComplete(
        account: GlAccount,
        proposed: List<AccountClassification>,
        resolved: ActivePack? = null,
    ) {
        if (account.usage == AccountUsage.HEADER) {
            if (proposed.isNotEmpty()) throw notApplicable()
            return
        }
        val active = resolved ?: packOf(account.organisationId) ?: return
        val required =
            active.pack.requiredSchemes.filter { it.appliesTo(account.accountClass) }
        if (required.isEmpty()) return
        val current = lines.inForceOn(proposed.map { it.reportingLineId }.toSet(), active.asOf)
        val held =
            proposed
                .filter { current[it.reportingLineId]?.packId == active.pack.packId }
                .map { it.scheme }
                .toSet()
        val missing = required.filterNot { it in held }.sortedBy(ClassificationScheme::ordinal)
        if (missing.isNotEmpty()) {
            throw invalid(
                PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED,
                "The account is not classified under: ${missing.joinToString { it.name }}.",
            )
        }
    }

    /** [requireComplete] over the account's stored rows. */
    fun requireComplete(account: GlAccount) =
        requireComplete(account, classifications.of(account.organisationId, account.id))

    /** The line each of [rows] is shown with: its successor in force today, else its own. */
    fun shownLineIds(
        rows: List<AccountClassification>,
        pack: ActivePack?,
    ): Set<UUID> {
        val ids = rows.map { it.reportingLineId }.toSet()
        val current = pack?.let { lines.inForceOn(ids, it.asOf) }.orEmpty()
        return ids.map { current[it]?.id ?: it }.toSet()
    }

    private fun linesOf(proposed: List<AccountClassification>): Map<UUID, ReportingLine> =
        lines.findByIds(proposed.map { it.reportingLineId }.toSet())

    private fun notApplicable() =
        invalid(
            PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE,
            "Only a postable account is classified, under a scheme that applies to its class.",
        )

    private fun invalid(
        code: String,
        detail: String,
    ) = InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val MAXIMUM = 50
    }
}

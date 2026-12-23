package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationService
import com.finaxis.platform.accounting.application.classification.ReportingLineFilter
import com.finaxis.platform.accounting.application.classification.ReportingLineStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The classification half of an adoption: resolves a template account's line codes to the lines
 * of the pack in force and writes them on the draft, as its maker.
 */
@Component
class ChartTemplateClassifier(
    private val lines: ReportingLineStore,
    private val requirements: ClassificationRequirements,
    private val classifications: GlAccountClassificationService,
) {
    /** The lines in force of the pack, keyed by scheme, statement code and line code. */
    fun linesOf(
        pack: ClassificationRequirements.ActivePack,
    ): Map<Triple<String, String, String>, ReportingLine> {
        val filter = ReportingLineFilter(pack.pack.packId, pack.asOf)
        val total = lines.count(filter)
        return lines
            .list(filter, 0, total.toInt().coerceAtLeast(1))
            .associateBy { Triple(it.scheme.name, it.statementCode, it.lineCode) }
    }

    /** Classifies [draft] as [template] says, against [available]; nothing when it says nothing. */
    fun classify(
        draft: GlAccount,
        template: ChartTemplateAccount,
        available: Map<Triple<String, String, String>, ReportingLine>,
        pack: ClassificationRequirements.ActivePack,
        makerId: UUID,
    ) {
        val proposed = resolve(template, available)
        if (proposed.isEmpty()) return
        requirements.requireValid(draft, proposed, pack)
        classifications.apply(draft, proposed, makerId, approvedBy = null)
    }

    private fun resolve(
        template: ChartTemplateAccount,
        available: Map<Triple<String, String, String>, ReportingLine>,
    ): List<AccountClassification> =
        template.classifications.flatMap { (scheme, byStatement) ->
            byStatement.map { (statementCode, lineCode) ->
                val line =
                    available[Triple(scheme.name, statementCode, lineCode)]
                        ?: throw ConflictException(
                            code = PostingErrorCodes.CHART_TEMPLATE_LINE_MISSING,
                            safeDetail =
                                "Template account ${template.accountCode} names line " +
                                    "$lineCode, which the pack does not have in force.",
                        )
                AccountClassification(scheme, statementCode, line.id)
            }
        }
}

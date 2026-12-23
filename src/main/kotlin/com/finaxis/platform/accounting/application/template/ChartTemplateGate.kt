package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Whether a tenant may adopt a template now (ADR 0061 R4), asked at the request and again at the
 * approval, since the pack, the template and the chart can all move between the two.
 */
@Component
class ChartTemplateGate(
    private val requirements: ClassificationRequirements,
    private val templates: ChartTemplateStore,
    private val accounts: GlAccountStore,
) {
    /**
     * The tenant's pack, after refusing, in this order: no pack in force, a template of another
     * pack, one not active and effective, a language the pack or an account lacks, a template not
     * of 1 to [MAXIMUM_ACCOUNTS] accounts, and a chart that has started.
     */
    fun requireAdoptable(
        organisationId: UUID,
        template: ChartTemplate,
        languageCode: String,
    ): ClassificationRequirements.ActivePack {
        val active =
            requirements.packOf(organisationId)
                ?: throw conflict(
                    PostingErrorCodes.CLASSIFICATION_PACK_MISSING,
                    "The organisation has no regulatory pack in force.",
                )
        requireOffered(template, active)
        val found = templates.accountsOf(template.id)
        requireLanguage(active, found, languageCode)
        requireBoundedAndEmpty(organisationId, found.size)
        return active
    }

    private fun requireBoundedAndEmpty(
        organisationId: UUID,
        size: Int,
    ) {
        if (size !in 1..MAXIMUM_ACCOUNTS) {
            throw conflict(
                PostingErrorCodes.CHART_TEMPLATE_TOO_LARGE,
                "A template holds 1 to $MAXIMUM_ACCOUNTS accounts.",
            )
        }
        if (accounts.hasLiveAccounts(organisationId)) {
            throw conflict(
                PostingErrorCodes.CHART_NOT_EMPTY,
                "A template is adopted only before the chart has an account.",
            )
        }
    }

    private fun requireOffered(
        template: ChartTemplate,
        active: ClassificationRequirements.ActivePack,
    ) {
        if (template.packId != active.pack.packId) {
            throw invalid(
                PostingErrorCodes.CHART_TEMPLATE_NOT_IN_PACK,
                "The template is not of the organisation's regulatory pack.",
            )
        }
        val offered =
            template.status == ChartTemplateStatus.ACTIVE &&
                !template.effectiveFrom.isAfter(active.asOf)
        if (!offered) {
            throw conflict(
                PostingErrorCodes.CHART_TEMPLATE_NOT_ACTIVE,
                "The template is not active on the business date.",
            )
        }
    }

    private fun requireLanguage(
        active: ClassificationRequirements.ActivePack,
        found: List<ChartTemplateAccount>,
        languageCode: String,
    ) {
        val available =
            languageCode in active.pack.languages && found.all { languageCode in it.names }
        if (!available) {
            throw invalid(
                PostingErrorCodes.CHART_TEMPLATE_LANGUAGE_UNAVAILABLE,
                "The template is not available in that language.",
            )
        }
    }

    private fun conflict(
        code: String,
        detail: String,
    ) = ConflictException(code = code, safeDetail = detail)

    private fun invalid(
        code: String,
        detail: String,
    ) = InvalidOperationException(code = code, safeDetail = detail)

    private companion object {
        const val MAXIMUM_ACCOUNTS = 500
    }
}

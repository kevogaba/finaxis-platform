package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A page asked of a tenant; [page] from 0. */
data class ChartTemplatePageQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/**
 * A tenant's reads of the chart templates of its pack and of its adoptions (#523), each under
 * `gl_account.view`. A template of another pack, retired or not yet effective, reads as unknown.
 */
@Service
@Suppress("LongParameterList")
class ChartTemplateQueryService(
    private val permissions: AccountingPermissionGuard,
    private val templates: ChartTemplateStore,
    private val adoptions: ChartTemplateAdoptionStore,
    private val requirements: ClassificationRequirements,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /** The templates offered to the tenant today; none without a pack in force. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun offered(query: ChartTemplatePageQuery): HistoryPage<ChartTemplate> {
        requireView(query.actorId, query.organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        val pack =
            requirements.packOf(query.organisationId)
                ?: return HistoryPage(emptyList(), query.page, size, 0)
        val filter =
            ChartTemplateFilter(pack.pack.packId, ChartTemplateStatus.ACTIVE, pack.asOf)
        return HistoryPage(
            templates.list(filter, query.page.toLong() * size, size),
            query.page,
            size,
            templates.count(filter),
        )
    }

    /** A page of an offered template's accounts, each named in [languageCode] alone. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun preview(
        query: ChartTemplatePageQuery,
        templateId: UUID,
        languageCode: String,
    ): HistoryPage<ChartTemplateAccount> {
        requireView(query.actorId, query.organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        val pack = requirements.packOf(query.organisationId)
        val template = templates.find(templateId)
        val offered =
            pack != null && template != null && template.packId == pack.pack.packId &&
                template.status == ChartTemplateStatus.ACTIVE &&
                !template.effectiveFrom.isAfter(pack.asOf)
        if (!offered) {
            throw ResourceNotFoundException(
                code = PostingErrorCodes.CHART_TEMPLATE_NOT_FOUND,
                safeDetail = "The chart template does not exist.",
            )
        }
        // The whole template, at most 500 rows: a page that passes must not precede one that
        // cannot be adopted.
        val named =
            languageCode in requireNotNull(pack).pack.languages &&
                templates.accountsOf(templateId).all { languageCode in it.names }
        if (!named) {
            throw InvalidOperationException(
                code = PostingErrorCodes.CHART_TEMPLATE_LANGUAGE_UNAVAILABLE,
                safeDetail = "The template is not available in that language.",
            )
        }
        val accounts = templates.accountPage(templateId, query.page.toLong() * size, size)
        return HistoryPage(
            accounts.map {
                it.copy(names = mapOf(languageCode to it.names.getValue(languageCode)))
            },
            query.page,
            size,
            templates.accountCount(templateId),
        )
    }

    /** The tenant's adoptions, newest first. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun adoptions(
        query: ChartTemplatePageQuery,
        status: ChartTemplateAdoptionStatus?,
    ): HistoryPage<ChartTemplateAdoption> {
        requireView(query.actorId, query.organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        return HistoryPage(
            adoptions.list(query.organisationId, status, query.page.toLong() * size, size),
            query.page,
            size,
            adoptions.count(query.organisationId, status),
        )
    }

    /** One of the tenant's adoptions. */
    @Transactional(readOnly = true)
    @GatedRead
    fun adoption(
        organisationId: UUID,
        adoptionId: UUID,
        actorId: UUID,
    ): ChartTemplateAdoption {
        requireView(actorId, organisationId)
        return adoptions.find(organisationId, adoptionId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_FOUND,
                safeDetail = "The adoption does not exist.",
            )
    }

    private fun requireView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.GL_ACCOUNT_VIEW,
    )

    private fun stableSnapshot() =
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading chart templates",
        )
}

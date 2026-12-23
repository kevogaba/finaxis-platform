package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import java.time.LocalDate
import java.util.UUID

/** Which templates to list; a null field does not restrict. */
data class ChartTemplateFilter(
    val packId: UUID? = null,
    val status: ChartTemplateStatus? = null,
    val effectiveOnOrBefore: LocalDate? = null,
)

/**
 * Read port of the chart templates, which only migrations write. A stored row that does not parse
 * is an [IllegalStateException] naming the template and account code: template data is ours.
 */
interface ChartTemplateStore {
    /** The template, or null. */
    fun find(templateId: UUID): ChartTemplate?

    /** A page of the templates, by code and version. */
    fun list(
        filter: ChartTemplateFilter,
        offset: Long,
        limit: Int,
    ): List<ChartTemplate>

    /** How many templates match [filter]. */
    fun count(filter: ChartTemplateFilter): Long

    /** Every account of the template, by sort order and code. */
    fun accountsOf(templateId: UUID): List<ChartTemplateAccount>

    /** A page of the template's accounts, by sort order and code. */
    fun accountPage(
        templateId: UUID,
        offset: Long,
        limit: Int,
    ): List<ChartTemplateAccount>

    /** How many accounts the template holds. */
    fun accountCount(templateId: UUID): Long
}

/** A request to write. */
data class NewChartTemplateAdoption(
    val organisationId: UUID,
    val chartTemplateId: UUID,
    val languageCode: String,
    val actorId: UUID,
)

/** A decision to write on a pending adoption. */
data class ChartTemplateAdoptionDecision(
    val status: ChartTemplateAdoptionStatus,
    val decidedBy: UUID,
    val reason: String? = null,
    val accountCount: Int? = null,
)

/** Store of a tenant's adoption requests. */
interface ChartTemplateAdoptionStore {
    /**
     * Writes a pending request. A second open request of the tenant is the database's
     * `DuplicateKeyException`.
     */
    fun create(adoption: NewChartTemplateAdoption): ChartTemplateAdoption

    /** The tenant's adoption, or null. */
    fun find(
        organisationId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption?

    /** As [find], holding the row's lock. */
    fun lock(
        organisationId: UUID,
        adoptionId: UUID,
    ): ChartTemplateAdoption?

    /** A page of the tenant's adoptions, newest first. */
    fun list(
        organisationId: UUID,
        status: ChartTemplateAdoptionStatus?,
        offset: Long,
        limit: Int,
    ): List<ChartTemplateAdoption>

    /** How many adoptions match. */
    fun count(
        organisationId: UUID,
        status: ChartTemplateAdoptionStatus?,
    ): Long

    /** Writes the decision on [adoption]; null when it changed underneath. */
    fun decide(
        adoption: ChartTemplateAdoption,
        decision: ChartTemplateAdoptionDecision,
    ): ChartTemplateAdoption?
}

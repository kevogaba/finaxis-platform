package com.finaxis.platform.accounting.application.classification

import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.ClassificationChanges
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.ReportingLine
import java.time.LocalDate
import java.util.UUID

/** The tenant's pack for reporting and the schemes it requires (ADR 0061 A4, A5). */
data class ReportingPack(
    val packId: UUID,
    val requiredSchemes: Set<ClassificationScheme>,
    /** The language codes the pack's version supports. */
    val languages: List<String>,
    /** The approved version these were read from, which a statement records (ADR 0060 D4). */
    val packVersionId: UUID,
    /** The language a statement uses when the caller names none. */
    val defaultLanguage: String,
)

/** The tenant's pack for reporting; null when it has no binding on [date] (ADR 0061 R6). */
fun interface ReportingPackPolicy {
    /** The pack of the tenant on [date], or null. */
    fun packOf(
        organisationId: UUID,
        date: LocalDate,
    ): ReportingPack?
}

/** Which lines of a pack in force on a date to list. */
data class ReportingLineFilter(
    val packId: UUID,
    val asOf: LocalDate,
    val scheme: ClassificationScheme? = null,
    val statementCode: String? = null,
)

/** Read port of the reporting lines, which only migrations write. */
interface ReportingLineStore {
    /** The lines the ids name, whatever their pack or dates, keyed by id. */
    fun findByIds(ids: Set<UUID>): Map<UUID, ReportingLine>

    /**
     * For each id, the line in force on [date] with the same pack, scheme, statement code and
     * line code as the line the id names: that line itself, or the one that replaced it (ADR 0061
     * D7). An id whose code has no line in force on [date] is absent.
     */
    fun inForceOn(
        ids: Set<UUID>,
        date: LocalDate,
    ): Map<UUID, ReportingLine>

    /** A page of the lines, by scheme, form, sort order and code. */
    fun list(
        filter: ReportingLineFilter,
        offset: Long,
        limit: Int,
    ): List<ReportingLine>

    /** How many lines match [filter]. */
    fun count(filter: ReportingLineFilter): Long
}

/** Which accounts to report as unclassified: [schemes], against the lines of [packId]. */
data class IncompleteAccountsQuery(
    val organisationId: UUID,
    val packId: UUID,
    val asOf: LocalDate,
    val schemes: Set<ClassificationScheme>,
)

/** A postable, live account that lacks a line in [missing] schemes. */
data class IncompleteAccount(
    val accountId: UUID,
    val code: String,
    val name: String,
    val accountClass: AccountClass,
    val status: GlAccountStatus,
    val missing: Set<ClassificationScheme>,
)

/** Store of the classifications of a tenant's accounts. */
interface GlAccountClassificationStore {
    /** The account's rows, by scheme and form. */
    fun of(
        organisationId: UUID,
        accountId: UUID,
    ): List<AccountClassification>

    /** Writes only the rows [changes] names: inserts, updates and deletes. */
    fun replace(
        organisationId: UUID,
        accountId: UUID,
        changes: ClassificationChanges,
        actorId: UUID,
    )

    /**
     * For each account of the tenant classified under [scheme] to a line of [packId] in force on
     * [asOf], or to a replaced line whose successor is, the id of that line in force (ADR 0061
     * D7). One query, bounded by the chart.
     */
    fun linesByAccount(
        organisationId: UUID,
        packId: UUID,
        asOf: LocalDate,
        scheme: ClassificationScheme,
    ): Map<UUID, UUID>

    /** A page of the tenant's unclassified accounts, by code. */
    fun listIncomplete(
        query: IncompleteAccountsQuery,
        offset: Long,
        limit: Int,
    ): List<IncompleteAccount>

    /** How many accounts [query] finds. */
    fun countIncomplete(query: IncompleteAccountsQuery): Long
}

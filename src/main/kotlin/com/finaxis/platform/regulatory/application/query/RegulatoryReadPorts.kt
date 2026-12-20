package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** A page request already validated by the query service (`requireValidPage`). */
data class RegulatoryPageRequest(
    val page: Int,
    val size: Int,
)

/** Filters of the pack list; null means any. */
data class PackFilter(
    val marketCode: String?,
    val status: RegulatoryPackStatus?,
)

/** One page of rows and the total the filter matches. */
data class RegulatoryPage<T>(
    val items: List<T>,
    val totalItems: Long,
)

/**
 * A binding as a platform reader sees it (#513), with its pack code and the checker's decision
 * text. Platform-only data behind `regulatory_pack.view`; it never reaches `audit_event`.
 */
data class BindingView(
    val id: UUID,
    val organisationId: UUID,
    val packId: UUID,
    val packCode: String,
    val status: RegulatoryBindingStatus,
    val effectiveFrom: LocalDate?,
    val effectiveTo: LocalDate?,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val approvedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
)

/** Read-only queries over packs and versions for the platform routes (#513). Takes no locks. */
interface PackQueryStore {
    /** One page of packs matching [filter], ordered by `pack_code`. */
    fun listPacks(
        filter: PackFilter,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<RegulatoryPack>

    /** The pack by id, or null when none. */
    fun findPack(packId: UUID): RegulatoryPack?

    /** One page of [packId]'s versions, newest version number first, optionally by [status]. */
    fun listVersions(
        packId: UUID,
        status: RegulatoryPackVersionStatus?,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<RegulatoryPackVersion>

    /** The version [versionId] when it belongs to [packId], or null. */
    fun findVersion(
        packId: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion?

    /** The version by id regardless of its pack, or null. */
    fun findVersionById(versionId: UUID): RegulatoryPackVersion?

    /**
     * The `APPROVED` or `SUPERSEDED` version of [packId] whose `effective_from` is strictly before
     * [before], other than [excludingId], with the latest such start; or null.
     */
    fun findPredecessor(
        packId: UUID,
        before: LocalDate,
        excludingId: UUID,
    ): RegulatoryPackVersion?
}

/** Read-only queries over bindings and the tenant facts the routes need (#513). Takes no locks. */
interface BindingQueryStore {
    /** Whether an organisation with [organisationId] exists. */
    fun organisationExists(organisationId: UUID): Boolean

    /**
     * One page of [organisationId]'s bindings, newest request first, optionally by [status]. A
     * binding of another organisation is never listed.
     */
    fun listBindings(
        organisationId: UUID,
        status: RegulatoryBindingStatus?,
        page: RegulatoryPageRequest,
    ): RegulatoryPage<BindingView>

    /** The binding [bindingId] when it belongs to [organisationId], or null. */
    fun findBinding(
        organisationId: UUID,
        bindingId: UUID,
    ): BindingView?

    /** The organisation's current business date, or null when it has none. */
    fun currentBusinessDate(organisationId: UUID): LocalDate?
}

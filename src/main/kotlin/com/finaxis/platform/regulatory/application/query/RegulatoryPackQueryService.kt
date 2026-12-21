package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.regulatory.RegulatoryPermissionGuard
import com.finaxis.platform.regulatory.application.catalog.ParameterDifference
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterDiff
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionErrors
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A pack version with its pack and the parameters of its current revision (#513, row 4).
 *
 * @property version the version as stored
 * @property pack the pack the version belongs to
 * @property parameters the cited parameters at [RegulatoryPackVersion.parameterRevision], by key
 */
data class PackVersionDetail(
    val version: RegulatoryPackVersion,
    val pack: RegulatoryPack,
    val parameters: List<RegulatoryParameter>,
)

/**
 * The key-by-key difference between a version and its baseline (#513, row 5, decision G).
 *
 * @property versionId the version diffed (the "after" side)
 * @property againstVersionId the baseline (the "before" side), or null when there is none
 * @property differences the keys that differ, sorted by key; empty when nothing differs
 */
data class PackVersionDiff(
    val versionId: UUID,
    val againstVersionId: UUID?,
    val differences: List<ParameterDifference>,
)

/**
 * The `@GatedRead` reads of the platform regulatory packs and their versions (#513, rows 1-5).
 *
 * Every read first asks [RegulatoryPermissionGuard] for `regulatory_pack.view` in the platform
 * organisation, before any lookup, so an unknown id is refused with the same named 403 as a real
 * one. Pages are validated with `requireValidPage`. Each lookup of a version is by its pack, so a
 * version of another pack reads as not found.
 */
@Service
class RegulatoryPackQueryService(
    private val permissions: RegulatoryPermissionGuard,
    private val packs: PackQueryStore,
    private val parameters: RegulatoryParameterStore,
) {
    /** One page of the packs matching [filter], for a holder of `regulatory_pack.view`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun listPacks(
        actor: RegulatoryActor,
        filter: PackFilter,
        page: Int,
        size: Int,
    ): RegulatoryPage<RegulatoryPack> {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        requireValidPage(page, size)
        return packs.listPacks(filter, RegulatoryPageRequest(page, size))
    }

    /** The pack [packId]; an unknown id is `regulatory.pack_not_found`. */
    @GatedRead
    @Transactional(readOnly = true)
    fun pack(
        actor: RegulatoryActor,
        packId: UUID,
    ): RegulatoryPack {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        return packOf(packId)
    }

    /** One page of the versions of [packId], newest number first, optionally by [status]. */
    @GatedRead
    @Transactional(readOnly = true)
    fun versions(
        actor: RegulatoryActor,
        packId: UUID,
        status: RegulatoryPackVersionStatus?,
        page: Int,
        size: Int,
    ): RegulatoryPage<RegulatoryPackVersion> {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        requireValidPage(page, size)
        packOf(packId)
        return packs.listVersions(packId, status, RegulatoryPageRequest(page, size))
    }

    /** The version [versionId] of [packId] with its parameters at its current revision. */
    @GatedRead
    @Transactional(readOnly = true)
    fun version(
        actor: RegulatoryActor,
        packId: UUID,
        versionId: UUID,
    ): PackVersionDetail {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        val pack = packOf(packId)
        val version = versionOf(packId, versionId)
        return PackVersionDetail(
            version = version,
            pack = pack,
            parameters = parameters.findByRevision(version.id, version.parameterRevision),
        )
    }

    /**
     * The difference between [versionId] and its baseline (decision G). The baseline is [againstId]
     * when given, otherwise the predecessor: the approved or superseded version of the pack with
     * the latest start strictly before [versionId]'s. With no baseline every key is ADDED.
     */
    @GatedRead
    @Transactional(readOnly = true)
    fun diff(
        actor: RegulatoryActor,
        packId: UUID,
        versionId: UUID,
        againstId: UUID?,
    ): PackVersionDiff {
        permissions.requirePlatformPermission(actor.actorId, RegulatoryPermissions.PACK_VIEW)
        packOf(packId)
        val version = versionOf(packId, versionId)
        val baseline =
            if (againstId != null) {
                versionOf(packId, againstId)
            } else {
                packs.findPredecessor(packId, version.effectiveFrom, version.id)
            }
        val before =
            baseline?.let { parameters.findByRevision(it.id, it.parameterRevision) }.orEmpty()
        val after = parameters.findByRevision(version.id, version.parameterRevision)
        return PackVersionDiff(
            versionId = version.id,
            againstVersionId = baseline?.id,
            differences = RegulatoryParameterDiff.ofStored(before, after),
        )
    }

    /** The pack [packId], or the named refusal for an unknown one. */
    private fun packOf(packId: UUID): RegulatoryPack =
        packs.findPack(packId) ?: throw RegulatoryPackVersionErrors.packNotFound

    /** The version [versionId] of [packId]; a version of another pack reads as not found. */
    private fun versionOf(
        packId: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        packs.findVersion(packId, versionId) ?: throw RegulatoryPackVersionErrors.versionNotFound
}

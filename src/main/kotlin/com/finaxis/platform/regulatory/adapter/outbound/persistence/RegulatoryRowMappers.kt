package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.RegulatoryPackRecord
import com.finaxis.platform.jooq.tables.records.RegulatoryPackVersionRecord
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus

/**
 * Maps a `regulatory_pack` row to a [RegulatoryPack]. Shared by the pack store and the read
 * adapter (#513), so both read a pack the same way.
 */
internal fun toPack(row: RegulatoryPackRecord): RegulatoryPack =
    RegulatoryPack(
        id = checkNotNull(row.id),
        packCode = checkNotNull(row.packCode),
        marketCode = checkNotNull(row.marketCode),
        regulator = checkNotNull(row.regulator),
        licenceClass = checkNotNull(row.licenceClass),
        name = checkNotNull(row.name),
        status = RegulatoryPackStatus.valueOf(checkNotNull(row.status)),
        rowVersion = checkNotNull(row.rowVersion),
    )

/**
 * Maps a `regulatory_pack_version` row to a [RegulatoryPackVersion]. Shared by the version store
 * and the read adapter (#513), so both read a version the same way.
 */
internal fun toVersion(row: RegulatoryPackVersionRecord): RegulatoryPackVersion =
    RegulatoryPackVersion(
        id = checkNotNull(row.id),
        packId = checkNotNull(row.packId),
        versionNumber = checkNotNull(row.versionNumber),
        status = RegulatoryPackVersionStatus.valueOf(checkNotNull(row.status)),
        statusReason = row.statusReason,
        effectiveFrom = checkNotNull(row.effectiveFrom),
        effectiveTo = row.effectiveTo,
        changeSummary = checkNotNull(row.changeSummary),
        parameterRevision = checkNotNull(row.parameterRevision),
        contentDigest = row.contentDigest,
        proposedBy = checkNotNull(row.proposedBy),
        submittedBy = row.submittedBy,
        submittedAt = row.submittedAt,
        approvedBy = row.approvedBy,
        approvedAt = row.approvedAt,
        rowVersion = checkNotNull(row.rowVersion),
    )

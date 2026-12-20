package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.packs.NewRegulatoryParameter
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [RegulatoryParameterStore] that counts its revision reads (#510). A content load reads a
 * version's revision once, so the count shows whether a resolution loaded or was served from the
 * cache.
 */
internal class CountingParameterStore(
    private val delegate: RegulatoryParameterStore,
) : RegulatoryParameterStore {
    /** How many times [findByRevision] has been called. */
    val reads = AtomicInteger()

    override fun insertAll(parameters: List<NewRegulatoryParameter>): List<RegulatoryParameter> =
        delegate.insertAll(parameters)

    override fun findByRevision(
        packVersionId: UUID,
        parameterRevision: Int,
    ): List<RegulatoryParameter> {
        reads.incrementAndGet()
        return delegate.findByRevision(packVersionId, parameterRevision)
    }
}

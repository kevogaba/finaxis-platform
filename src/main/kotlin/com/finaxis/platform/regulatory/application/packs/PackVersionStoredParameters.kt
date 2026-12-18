package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import org.springframework.stereotype.Component

/**
 * The stored parameters of a version, read back in the catalogue's canonical form (#509, decisions
 * G and H). A stored value is the database's `jsonb` text, which can read back longer than it was
 * written (PostgreSQL adds a space after each `,` and `:`), so it is canonicalised, never judged
 * as read: the catalogue's own input cap applies to canonical text, and the digest is taken from
 * the catalogue's output, never from the stored text.
 */
@Component
class PackVersionStoredParameters(
    private val parameters: RegulatoryParameterStore,
) {
    /** The stored revision of [version] in canonical form, as the diff and the digest take it. */
    fun revision(version: RegulatoryPackVersion): List<ValidatedParameter> =
        parameters.findByRevision(version.id, version.parameterRevision).map {
            ValidatedParameter(
                parameterKey = it.parameterKey,
                valueType = it.valueType,
                canonicalValueJson = CanonicalJson.canonicalizeStored(it.valueJson),
                sourceCitation = it.sourceCitation,
            )
        }

    /**
     * The stored revision of [version] judged by the catalogue for [pack]'s licence class (decision
     * G). Its values are the catalogue's canonical output, so a refusal of a stored row is the
     * catalogue's own code.
     */
    fun validated(
        version: RegulatoryPackVersion,
        pack: RegulatoryPack,
    ): List<ValidatedParameter> =
        RegulatoryParameterCatalog
            .checkVersion(
                pack.licenceClass,
                revision(version).map {
                    ProposedParameter(
                        parameterKey = it.parameterKey,
                        valueType = it.valueType,
                        valueJson = it.canonicalValueJson,
                        sourceCitation = it.sourceCitation,
                    )
                },
            ).requireValid()
}

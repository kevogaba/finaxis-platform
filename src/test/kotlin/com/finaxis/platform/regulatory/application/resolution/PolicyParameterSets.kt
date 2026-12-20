package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter

/**
 * Parameter sets for the policy tests (#510). [everyKey] carries every catalogue key a class
 * requires plus one valid sample of each key it does not require, so every accessor has a value.
 */
internal object PolicyParameterSets {
    /** The valid version of [licenceClass] with one sample of every catalogue key. */
    fun everyKey(licenceClass: String): List<ProposedParameter> {
        val required = CatalogueSamples.validVersion(licenceClass)
        val present = required.map { it.parameterKey }.toSet()
        val others =
            CatalogueSamples.samples
                .filter { it.key !in present }
                .map { sample ->
                    ProposedParameter(
                        parameterKey = sample.key,
                        valueType = null,
                        valueJson = sample.accepted.first(),
                        sourceCitation = sample.citation,
                    )
                }
        return required + others
    }

    /** The judged, canonical parameters of [everyKey] for [licenceClass]. */
    fun validated(licenceClass: String): List<ValidatedParameter> =
        RegulatoryParameterCatalog.checkVersion(licenceClass, everyKey(licenceClass)).requireValid()
}

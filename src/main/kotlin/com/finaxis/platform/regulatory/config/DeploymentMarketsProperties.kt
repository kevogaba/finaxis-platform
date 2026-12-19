package com.finaxis.platform.regulatory.config

import com.finaxis.platform.regulatory.application.bindings.DeploymentMarkets
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `finaxis.deployment.markets` (ADR 0060 D8): the ISO 3166-1 alpha-2 countries this deployment
 * serves. A tenant draft outside them is refused; #514 adds the start-up check. Not empty, each
 * entry two upper-case letters, none listed twice; validated when bound, so a wrong value stops
 * the start.
 *
 * Validated in `init` because Kotlin emits no type-use annotation for `List<@Pattern String>`,
 * so no bean-validation constraint can state the element shape.
 */
@ConfigurationProperties(prefix = "finaxis.deployment")
data class DeploymentMarketsProperties(
    /** The served market codes. Local and test default to `KE,TZ`; production names none. */
    val markets: List<String>,
) : DeploymentMarkets {
    init {
        require(markets.isNotEmpty()) { "finaxis.deployment.markets must name a market" }
        require(markets.all { MARKET.matches(it) }) {
            "finaxis.deployment.markets entries must be two upper-case letters"
        }
        require(markets.distinct().size == markets.size) {
            "finaxis.deployment.markets lists a market twice"
        }
    }

    override fun serves(marketCode: String): Boolean = marketCode in markets

    private companion object {
        val MARKET = Regex("^[A-Z]{2}$")
    }
}

package com.finaxis.platform.regulatory.config

import com.finaxis.platform.regulatory.application.bindings.DeploymentMarkets
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `finaxis.deployment.*` (ADR 0060 D8; #514): the ISO 3166-1 alpha-2 countries this deployment
 * serves, and what the two start-up checks do about a database that disagrees with them.
 *
 * - [markets] (`finaxis.deployment.markets`, `FINAXIS_DEPLOYMENT_MARKETS`): not empty, each entry
 *   two upper-case letters, none listed twice; validated when bound, so a wrong value stops the
 *   start. A tenant draft outside them is refused (#512).
 * - [marketCheck] (`finaxis.deployment.market-check`, `FINAXIS_DEPLOYMENT_MARKET_CHECK`, default
 *   `FAIL`): a live tenant (`PROVISIONING`, `ACTIVE`, `SUSPENDED`, `DEPROVISIONING`) whose market
 *   is outside [markets] refuses the start; a tenant in any other status only warns.
 * - [bindingCheck] (`finaxis.deployment.binding-check`, `FINAXIS_DEPLOYMENT_BINDING_CHECK`, default
 *   `WARN`): an `ACTIVE` or `SUSPENDED` tenant with no regulatory binding in force on its business
 *   date is reported; `FAIL` refuses the start while one exists.
 *
 * Both checks are beans (`DeploymentTenantStartupCheck`) because no property can compare stored
 * tenants with configuration. Listed in `docs/development/configuration-properties.md`.
 *
 * Validated in `init` because Kotlin emits no type-use annotation for `List<@Pattern String>`,
 * so no bean-validation constraint can state the element shape.
 */
@ConfigurationProperties(prefix = "finaxis.deployment")
data class DeploymentMarketsProperties(
    /** The served market codes. Local and test default to `KE,TZ`; production names none. */
    val markets: List<String>,
    /** What the market check does with a live tenant outside [markets]; default `FAIL`. */
    val marketCheck: DeploymentCheckMode = DeploymentCheckMode.FAIL,
    /** What the binding check does with an unbound live tenant; default `WARN`. */
    val bindingCheck: DeploymentCheckMode = DeploymentCheckMode.WARN,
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

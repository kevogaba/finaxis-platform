package com.finaxis.platform.regulatory.adapter.inbound.startup

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.regulatory.application.deployment.BindingFindings
import com.finaxis.platform.regulatory.application.deployment.DeploymentTenantReport
import com.finaxis.platform.regulatory.application.deployment.MarketFindings
import com.finaxis.platform.regulatory.application.deployment.TenantGroup
import com.finaxis.platform.regulatory.config.DeploymentCheckMode
import com.finaxis.platform.regulatory.config.DeploymentMarketsProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.util.UUID
import org.jooq.exception.DataAccessException as JooqDataAccessException

/**
 * The two start-up checks of a country deployment (ADR 0060 D8, Q13; #514), so that a database
 * that belongs to another deployment, or a tenant the deployment does not serve, is refused at
 * start instead of served.
 *
 * - **Market** (`finaxis.deployment.market-check`, default `FAIL`): a tenant in a live status
 *   (`PROVISIONING`, `ACTIVE`, `SUSPENDED`, `DEPROVISIONING`) whose `country_code` is outside
 *   `finaxis.deployment.markets` refuses the start. A tenant in any other status is only logged at
 *   `WARN`: a draft cannot go live outside the markets, and a terminated tenant is never served.
 * - **Binding** (`finaxis.deployment.binding-check`, default `WARN`): an `ACTIVE` or `SUSPENDED`
 *   tenant with no regulatory binding in force on its business date is logged at `WARN`, or refuses
 *   the start under `FAIL`.
 *
 * `OFF` skips a half entirely; with both `OFF` the check does not even read the database. A
 * `DataAccessException` while reading refuses the start under that half's `FAIL` (the database
 * cannot be shown to belong to this deployment) and is logged at `WARN` otherwise; the message
 * names the exception's simple class name only, never its text.
 *
 * A bean because no Spring Boot, Flyway or HikariCP property compares the stored tenants with the
 * configured markets. It is a `SmartInitializingSingleton`, so it runs once every singleton exists
 * and after Flyway, and before the web server lifecycle and the AMQP listeners start. JobRunr
 * starts later still, on `ApplicationReadyEvent`. A line names the property and its override, the
 * served markets, counts per country code and status, up to ten organisation ids, and the
 * runbook section (`docs/operations/country-deployments.md`, "Start-up checks"). It never names a
 * tenant code, a display or legal name, a registration number, an email or a URL.
 */
@Component
class DeploymentTenantStartupCheck(
    private val report: DeploymentTenantReport,
    private val properties: DeploymentMarketsProperties,
) : SmartInitializingSingleton {
    /** Runs the enabled halves once per start; see the class KDoc. */
    override fun afterSingletonsInstantiated() {
        // OFF first: a deployment that opted out reads nothing (the unit tests prove it).
        if (properties.marketCheck == DeploymentCheckMode.OFF &&
            properties.bindingCheck == DeploymentCheckMode.OFF
        ) {
            return
        }
        if (properties.marketCheck != DeploymentCheckMode.OFF) checkMarkets()
        if (properties.bindingCheck != DeploymentCheckMode.OFF) checkBindings()
    }

    private fun checkMarkets() {
        val mode = properties.marketCheck
        val findings = read(MARKET_PROPERTY, mode) { report.markets() } ?: return
        if (findings.refused.isNotEmpty()) {
            val message = refusalMessage(findings)
            check(mode != DeploymentCheckMode.FAIL) { message }
            log.error(message)
        }
        if (findings.warned.isNotEmpty()) {
            log.warn(warningMessage(findings))
        }
    }

    private fun checkBindings() {
        val mode = properties.bindingCheck
        val findings = read(BINDING_PROPERTY, mode) { report.bindings() } ?: return
        if (findings.unbound == 0L) return
        val message = bindingMessage(findings)
        check(mode != DeploymentCheckMode.FAIL) { message }
        log.warn(message)
    }

    /**
     * Runs [query]; a database error of either exception family (Spring's or jOOQ's, which the
     * store may surface) is handled by [unreadable] and yields null, so the caller returns.
     */
    private fun <T : Any> read(
        property: String,
        mode: DeploymentCheckMode,
        query: () -> T,
    ): T? =
        try {
            query()
        } catch (failure: DataAccessException) {
            unreadable(property, mode, failure)
            null
        } catch (failure: JooqDataAccessException) {
            unreadable(property, mode, failure)
            null
        }

    private fun unreadable(
        property: String,
        mode: DeploymentCheckMode,
        failure: RuntimeException,
    ) {
        val message =
            "Could not read the tenants of this deployment at startup " +
                "(${failure.javaClass.simpleName}), so $property cannot be checked. " +
                "Fix the database connection, or set $property=WARN or OFF to start without " +
                "the check; docs/operations/country-deployments.md, \"Start-up checks\"."
        check(mode != DeploymentCheckMode.FAIL) { message }
        log.warn(message)
    }

    private fun refusalMessage(findings: MarketFindings): String =
        "${findings.refused.total()} live tenant(s) are outside finaxis.deployment.markets " +
            "${marketList()}: ${describe(findings.refused)}; first ids " +
            "${ids(findings.refusedSample)}. This database holds tenants of another country, or " +
            "the deployment does not serve their market; see docs/operations/" +
            "country-deployments.md, \"Start-up checks\". ${MARKET_PROPERTY}=WARN or OFF " +
            "overrides this check."

    private fun warningMessage(findings: MarketFindings): String =
        "${findings.warned.total()} tenant(s) outside finaxis.deployment.markets " +
            "${marketList()} in a status that is not live: ${describe(findings.warned)}; first " +
            "ids ${ids(findings.warnedSample)}. They are not served; their retained data is " +
            "still in this database (docs/operations/country-deployments.md, \"Start-up checks\")."

    private fun bindingMessage(findings: BindingFindings): String =
        "${findings.unbound} active or suspended tenant(s) have no regulatory binding in force " +
            "on their business date; first ids ${ids(findings.sample)}. Bind each one with " +
            "POST $BINDINGS_ROUTE, as the runbook " +
            "describes (docs/operations/country-deployments.md, \"Start-up checks\"). " +
            "$BINDING_PROPERTY=FAIL refuses the start until every one is bound; WARN or OFF " +
            "overrides this check."

    private fun marketList(): String = "[${properties.markets.sorted().joinToString(",")}]"

    private fun List<TenantGroup>.total(): Long = sumOf { it.count }

    private fun describe(groups: List<TenantGroup>): String =
        groups.joinToString(", ") { "${it.countryCode} ${it.status}: ${it.count}" }

    private fun ids(sample: List<UUID>): String = sample.joinToString(", ").ifEmpty { "none" }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(DeploymentTenantStartupCheck::class.java)
        const val MARKET_PROPERTY = "finaxis.deployment.market-check"
        const val BINDING_PROPERTY = "finaxis.deployment.binding-check"

        /** The platform route that binds a tenant, as the operator calls it (#513). */
        val BINDINGS_ROUTE: String =
            "${ApiPaths.API_V1}${ApiPaths.Routes.PLATFORM_TENANT_REGULATORY_BINDINGS}"
    }
}

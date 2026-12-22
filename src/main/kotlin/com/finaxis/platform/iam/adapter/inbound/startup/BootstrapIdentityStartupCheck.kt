package com.finaxis.platform.iam.adapter.inbound.startup

import com.finaxis.platform.iam.application.port.outbound.ActiveBootstrapMembership
import com.finaxis.platform.iam.application.port.outbound.BootstrapIdentityStore
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties.Mode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Component
import java.util.UUID
import org.jooq.exception.DataAccessException as JooqDataAccessException

/**
 * The bootstrap identity start-up check (#477; condition 1 of the accounting readiness report,
 * #54): a production database seeds two full tenant administrators, `local.admin` (V3) and
 * `local.checker` (V4), with `ACTIVE` memberships. While either holds one in any organisation,
 * the environment is exposed to a known identity, so the start is refused under
 * `finaxis.security.bootstrap-identity-check=FAIL` (the `production` profile's value), logged at
 * `ERROR` under `WARN`, and not checked under `OFF`.
 *
 * The check reads the memberships through [BootstrapIdentityStore] and matches them by the two
 * seeded user ids. It does not look at the Keycloak accounts, which it cannot see: the runbook's
 * evidence covers those. A `DataAccessException` of either family while reading refuses the start
 * under `FAIL` (the environment cannot be shown to be clear) and is logged at `WARN` otherwise. A
 * line names the handle, the organisation id and the property; it never names an email, a tenant
 * code, a credential or the exception's message, only the exception's simple class name.
 *
 * A bean, not a property, because no Spring Boot property asks whether a seeded row is `ACTIVE`.
 * It is a `SmartInitializingSingleton`, so it runs after Flyway and before the web server and the
 * AMQP listeners start, the way `DeploymentTenantStartupCheck` does.
 */
@Component
class BootstrapIdentityStartupCheck(
    private val store: BootstrapIdentityStore,
    private val properties: BootstrapIdentityCheckProperties,
) : SmartInitializingSingleton {
    /** Runs the check once per start; see the class KDoc. */
    override fun afterSingletonsInstantiated() {
        val mode = properties.bootstrapIdentityCheck
        if (mode == Mode.OFF) return
        val findings = read(mode)
        if (findings.isEmpty()) return
        val message = findingMessage(findings)
        check(mode != Mode.FAIL) { message }
        log.error(message)
    }

    /**
     * Reads the findings. A database error of either exception family is handled by [unreadable]
     * and yields no findings, so the caller goes on: under `FAIL` [unreadable] has already refused.
     */
    private fun read(mode: Mode): List<ActiveBootstrapMembership> =
        try {
            store.activeMemberships(BOOTSTRAP_USER_IDS)
        } catch (failure: DataAccessException) {
            unreadable(mode, failure)
            emptyList()
        } catch (failure: JooqDataAccessException) {
            unreadable(mode, failure)
            emptyList()
        }

    private fun unreadable(
        mode: Mode,
        failure: RuntimeException,
    ) {
        val message =
            "Could not read the bootstrap identities' memberships at startup " +
                "(${failure.javaClass.simpleName}), so $PROPERTY cannot be checked. " +
                "Fix the database connection, or set it to WARN or OFF to start without the " +
                "check; docs/security/production-hardening.md, \"Bootstrap identities\"."
        check(mode != Mode.FAIL) { message }
        log.warn(message)
    }

    private fun findingMessage(findings: List<ActiveBootstrapMembership>): String {
        val described =
            findings.joinToString(", ") {
                "${HANDLES.getValue(it.userId)} in organisation ${it.organisationId}"
            }
        return "${findings.size} bootstrap identity membership(s) are ACTIVE: $described. " +
            "These seeded identities are full tenant administrators; revoke the memberships or " +
            "deprovision the tenant before this environment is exposed. See " +
            "docs/security/production-hardening.md, \"Bootstrap identities\". $PROPERTY=WARN or " +
            "OFF overrides this check."
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(BootstrapIdentityStartupCheck::class.java)
        const val PROPERTY = "finaxis.security.bootstrap-identity-check"

        /** The seeded bootstrap users by `user_account.id` (V3, V4); the value is the handle. */
        val HANDLES: Map<UUID, String> =
            mapOf(
                UUID.fromString("11111111-1111-1111-1111-111111111111") to "local.admin",
                UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd01") to "local.checker",
            )
        val BOOTSTRAP_USER_IDS: Set<UUID> = HANDLES.keys
    }
}

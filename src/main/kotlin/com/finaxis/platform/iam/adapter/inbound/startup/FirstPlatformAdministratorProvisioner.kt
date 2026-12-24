package com.finaxis.platform.iam.adapter.inbound.startup

import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorRequest
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorResult
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorService
import com.finaxis.platform.iam.config.FirstPlatformAdministratorProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties
import org.springframework.stereotype.Component

/**
 * Provisions the first platform administrators named by
 * `finaxis.security.first-platform-administrators.subjects` (#719). An empty setting reads nothing.
 *
 * An `ApplicationRunner`, not a `SmartInitializingSingleton`, on purpose: runners start after the
 * context is refreshed, so **every start-up refusal has already passed** (another country's
 * database, a bootstrap identity under `FAIL`), and a refused start never gains an administrator.
 *
 * **It never refuses a start.** A stale or wrong setting must not take down a running platform, so
 * every outcome, a failure included, is one log line, and the next start tries again. No line holds
 * a subject, the configured value or an exception's message, which can quote a subject.
 */
@Component
class FirstPlatformAdministratorProvisioner(
    private val service: FirstPlatformAdministratorService,
    private val properties: FirstPlatformAdministratorProperties,
    private val resourceServer: OAuth2ResourceServerProperties,
    @Value($$"""${finaxis.keycloak.admin.realm:finaxis}""") private val realm: String,
) : ApplicationRunner {
    /** Provisions once per start; see the class KDoc. */
    override fun run(args: ApplicationArguments) {
        if (properties.subjects.isBlank()) return
        runCatching { service.provision(request()) }
            .onSuccess(::report)
            .onFailure(::reportFailure)
    }

    private fun request() =
        FirstPlatformAdministratorRequest(
            subjects = properties.subjects.split(',').map(String::trim),
            issuer = resourceServer.jwt.issuerUri.orEmpty(),
            realmName = realm,
        )

    private fun report(result: FirstPlatformAdministratorResult) {
        when (result.outcome) {
            FirstPlatformAdministratorOutcome.PROVISIONED -> {
                log.warn(
                    "First platform administrators: created users {}, withdrew unclaimed users " +
                        "{}. Check them and remove {} once each person has signed in; {}.",
                    result.createdUserIds,
                    result.withdrawnUserIds,
                    PROPERTY,
                    RUNBOOK,
                )
            }

            FirstPlatformAdministratorOutcome.UNCHANGED -> {
                log.info(
                    "{} is set and every named identity already has its grant; none has signed " +
                        "in yet.",
                    PROPERTY,
                )
            }

            FirstPlatformAdministratorOutcome.ALREADY_PROVISIONED -> {
                log.info(
                    "{} is ignored: a platform administrator exists. Remove the setting.",
                    PROPERTY,
                )
            }

            FirstPlatformAdministratorOutcome.INVALID_SETTING,
            FirstPlatformAdministratorOutcome.ROLE_UNAVAILABLE,
            FirstPlatformAdministratorOutcome.SUBJECT_ALREADY_KNOWN,
            -> {
                log.error(
                    "{} was refused ({}), nothing was changed; known users: {}. See {}.",
                    PROPERTY,
                    result.outcome,
                    result.knownUserIds,
                    RUNBOOK,
                )
            }
        }
    }

    private fun reportFailure(failure: Throwable) {
        if (failure is Error) throw failure
        log.error(
            "{} could not be applied ({}), nothing was changed; the next start tries again. " +
                "See {}.",
            PROPERTY,
            failure.javaClass.simpleName,
            RUNBOOK,
        )
    }

    private companion object {
        val log: Logger =
            LoggerFactory.getLogger(FirstPlatformAdministratorProvisioner::class.java)
        const val PROPERTY = "finaxis.security.first-platform-administrators.subjects"
        const val RUNBOOK =
            "docs/security/production-hardening.md, \"First platform administrators\""
    }
}

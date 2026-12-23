package com.finaxis.platform.iam.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `finaxis.security.bootstrap-identity-check` (`FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK`; #477):
 * what the start-up check does while a seeded bootstrap identity (`local.admin`, `local.checker`)
 * holds an `ACTIVE` membership in any organisation.
 *
 * - `FAIL` refuses the start. The class default is `FAIL` so that a configuration that loses the
 *   YAML line fails closed; `application.yaml` sets `OFF` for local and test, and
 *   `application-production.yaml` sets `FAIL` (the production profile, the only one that refuses).
 * - `WARN` logs the findings at `ERROR` and starts.
 * - `OFF` does not read the database at all.
 *
 * Bound through `@ConfigurationPropertiesScan`, not a `@Profile` or a property condition, because
 * Spring AOT freezes a property-conditioned bean at image build. Listed in
 * `docs/development/configuration-properties.md`.
 */
@ConfigurationProperties(prefix = "finaxis.security")
data class BootstrapIdentityCheckProperties(
    /** What the check does with an `ACTIVE` bootstrap identity membership; default `FAIL`. */
    val bootstrapIdentityCheck: Mode = Mode.FAIL,
) {
    /** The three modes of the check; see the class KDoc. */
    enum class Mode {
        /** Refuse the start while a bootstrap identity holds an `ACTIVE` membership. */
        FAIL,

        /** Log the findings at `ERROR` and start. */
        WARN,

        /** Do not check, and do not read the database. */
        OFF,
    }
}

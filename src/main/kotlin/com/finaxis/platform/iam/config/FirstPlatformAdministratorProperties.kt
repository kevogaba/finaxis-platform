package com.finaxis.platform.iam.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `finaxis.security.first-platform-administrators.subjects`
 * (`FINAXIS_SECURITY_FIRST_PLATFORM_ADMINISTRATORS_SUBJECTS`; #719): one or two Keycloak subjects,
 * comma-separated, to make platform administrators while no platform administrator exists. A
 * subject is the `sub` claim of an access token this application accepts, a lower-case UUID. It is
 * not a secret and no credential.
 *
 * Empty, the default in every profile, means off. The value is **not** validated when it is bound:
 * a binding failure prints the rejected value, which could be an email typed by mistake, and would
 * stop a running platform over a setting that is normally ignored.
 * `FirstPlatformAdministratorService` validates it when it is used.
 *
 * Bound through `@ConfigurationPropertiesScan`, not a `@Profile` or a property condition, because
 * Spring AOT freezes a property-conditioned bean at image build. Listed in
 * `docs/development/configuration-properties.md`.
 */
@ConfigurationProperties(prefix = "finaxis.security.first-platform-administrators")
data class FirstPlatformAdministratorProperties(
    /** The comma-separated subjects; empty means off. */
    val subjects: String = "",
)

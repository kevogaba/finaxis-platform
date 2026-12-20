package com.finaxis.platform.regulatory.config

/**
 * What a deployment start-up check does with what it finds (ADR 0060 D8, Q13; #514). Its own enum
 * because `regulatory` may not depend on `config`, where `DatabaseApplicationRoleProperties.Mode`
 * lives.
 */
enum class DeploymentCheckMode {
    /** Refuse to start while the check finds a problem. */
    FAIL,

    /** Log the finding at `ERROR` (market) or `WARN` (binding) and start. */
    WARN,

    /** Do not check; the check does not even read the database. */
    OFF,
}

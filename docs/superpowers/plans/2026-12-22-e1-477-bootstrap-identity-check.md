# Bootstrap identity start-up check (#477) Implementation Plan

> **For agentic workers:** use superpowers:test-driven-development. Steps use checkbox syntax.

**Goal:** The `production` profile refuses to start while a seeded bootstrap identity holds an `ACTIVE` membership.

**Architecture:** A `SmartInitializingSingleton` in `iam`'s inbound start-up adapter reads through an outbound port, following `DeploymentTenantStartupCheck`. No migration.

**Tech Stack:** Kotlin, Spring Boot, jOOQ, JUnit 5, Testcontainers.

## Global Constraints

- No new Flyway migration. Never edit `V1`-`V68`.
- KDoc on every public production class and function; no compiler or Gradle warnings; max line length 100.
- Tables in hand-written SQL are qualified with `public.` (jOOQ DSL is out of scope).
- Never log an email, tenant code, credential or exception message.
- One conventional commit; `./gradlew qualityGate` passes before push.

## Review Focus

1. Database unreadable at start: `FAIL` refuses, `WARN` starts, neither leaks the host.
2. Configuration that loses the YAML line: the class default must fail closed.
3. Other test contexts using the `production` profile must still start.
4. A membership in the `PLATFORM` organisation must count.
5. `OFF` must not touch the database.

## Tasks

- [ ] 1. Write the failing unit tests (spec "Tests" 1) and see them fail.
- [ ] 2. Add properties, port, jOOQ store and check (spec "Classes", "What counts", "Messages"); unit tests pass.
- [ ] 3. Write the integration and properties tests (spec "Tests" 2 and 3); add the two YAML keys; tests pass.
- [ ] 4. Update the documents (spec "Documents to change").
- [ ] 5. Run the existing production-profile tests, `spotlessCheck`, `ktlintCheck`, `detekt`; commit once.

---

# Specification



## Decision

**In the `production` profile the start is refused; elsewhere the check is off. No migration.**

| Option | Verdict |
| --- | --- |
| Refuse in production, off elsewhere | **Chosen** |
| Warn only | Rejected: the readiness gate's condition is already written down and was still missed; a log line adds nothing |
| Migration that revokes the memberships | Rejected: V3 and V4 run in every environment, so it breaks local, tests and the smoke script, and it would revoke an owner's working tenant without a decision |
| Base default `FAIL` | Rejected: local and every test context hold both memberships |

Cost if wrong: a refused start on an upgrade, undone by one variable. The opposite mistake is two known full tenant administrators in an exposed environment.

## Consequence that must be in the runbook

V3 and V4 seed both memberships `ACTIVE`, so **every new production database refuses its first start** (Flyway has committed by then). First start therefore needs `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK=WARN`, off public ingress, as the market check already does (`docs/operations/country-deployments.md`, section 7, step 3). An existing production deployment refuses on upgrade until it is dealt with.

`OrganisationProvisioningService.deprovision` revokes every membership of the tenant (verified), so deprovisioning `FINAXIS-LOCAL` satisfies the check. **But it needs a platform administrator, and no migration gives anyone that role** (open item O13 in the same document, not built). Until O13 is settled a new production environment cannot clear the check through the API. The runbook must say so: disable both Keycloak accounts first, keep `WARN`, keep it off public ingress.

## Specification

### Property

`finaxis.security.bootstrap-identity-check`: `FAIL`, `WARN` or `OFF`.

- `application.yaml`, under `finaxis.security`:
  `bootstrap-identity-check: ${FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK:OFF}`
- `application-production.yaml`, under `finaxis.security`:
  `bootstrap-identity-check: ${FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK:FAIL}`

Do not add a `@Profile` or a property condition to the bean: Spring AOT freezes it at image build.

### Classes

| Class | Package |
| --- | --- |
| `BootstrapIdentityCheckProperties` | `com.finaxis.platform.iam.config` |
| `BootstrapIdentityStore` (interface), `ActiveBootstrapMembership` (data class) | `com.finaxis.platform.iam.application.port.outbound` |
| `JooqBootstrapIdentityStore` (`@Repository`) | `com.finaxis.platform.iam.adapter.outbound.persistence` |
| `BootstrapIdentityStartupCheck` (`@Component`) | `com.finaxis.platform.iam.adapter.inbound.startup` |

```kotlin
@ConfigurationProperties(prefix = "finaxis.security")
data class BootstrapIdentityCheckProperties(
    val bootstrapIdentityCheck: Mode = Mode.FAIL,
) { enum class Mode { FAIL, WARN, OFF } }

data class ActiveBootstrapMembership(
    val membershipId: UUID, val organisationId: UUID, val userId: UUID,
)

interface BootstrapIdentityStore {
    /** Every ACTIVE membership, in any organisation, of the given users. */
    fun activeMemberships(userIds: Set<UUID>): List<ActiveBootstrapMembership>
}
```

- Class default is `FAIL`, so a configuration that loses the line fails closed; the base YAML sets `OFF`. `@ConfigurationPropertiesScan` on `PlatformApplication` registers it. No other class uses exactly the prefix `finaxis.security` today (checked); the other keys below it (`cors`, `headers`, ...) are ignored by this binding, not rejected.
- `BootstrapIdentityStartupCheck` implements `SmartInitializingSingleton`. Copy the structure of `regulatory/adapter/inbound/startup/DeploymentTenantStartupCheck.kt`, including both `DataAccessException` catches (Spring's and jOOQ's) and the private companion logger. Return before touching the store when the mode is `OFF`. KDoc on every public class and function, and the reason no Spring property fits.

### What counts

| Handle | `user_account.id` (V1 table, V3, V4 rows) |
| --- | --- |
| `local.admin` | `11111111-1111-1111-1111-111111111111` |
| `local.checker` | `dddddddd-dddd-dddd-dddd-dddddddddd01` |

Private constants in the check, as a map from id to handle.

```sql
SELECT id, organisation_id, user_id
FROM public.user_organisation_membership
WHERE membership_status = 'ACTIVE'
  AND user_id IN ('11111111-1111-1111-1111-111111111111',
                  'dddddddd-dddd-dddd-dddd-dddddddddd01')
ORDER BY organisation_id, user_id;
```

Written with jOOQ's DSL. It matches by id, never by username or email, which can be edited. **Any** organisation counts, `PLATFORM` included: `config/LocalPlatformSmokeMembershipSeeder.kt` gives `local.admin` a platform membership under the `local` profile. Organisation status and user status are ignored on purpose: the evidence the gate asks for is "no `ACTIVE` membership". `PENDING_APPROVAL`, `SUSPENDED` and `REVOKED` do not count.

### Messages

Findings, thrown as `IllegalStateException` through `check(...)` under `FAIL`, logged at `ERROR` under `WARN`:

> `2 bootstrap identity membership(s) are ACTIVE: local.admin in organisation 22222222-2222-2222-2222-222222222222, local.checker in organisation 22222222-2222-2222-2222-222222222222. These seeded identities are full tenant administrators; revoke the memberships or deprovision the tenant before this environment is exposed. See docs/security/production-hardening.md, "Bootstrap identities". finaxis.security.bootstrap-identity-check=WARN or OFF overrides this check.`

Database unreadable: `FAIL` refuses, `WARN` logs at `WARN` and starts:

> `Could not read the bootstrap identities' memberships at startup (<SimpleClassName>), so finaxis.security.bootstrap-identity-check cannot be checked. Fix the database connection, or set it to WARN or OFF to start without the check; docs/security/production-hardening.md, "Bootstrap identities".`

Nothing found: no line. Never an email, a tenant code, a credential or the exception's message.

### Tests

1. `iam/adapter/inbound/startup/BootstrapIdentityStartupCheckTests` (unit, fake store; log capture as in `StoredTimeZoneStartupWarningTests`):
   - `OFF` never calls the store (fake throws if called) and logs nothing.
   - `FAIL` with one finding throws `IllegalStateException`; message contains the count, `local.checker`, the organisation id, the property name and `production-hardening.md`.
   - `WARN` with two findings does not throw; exactly one `ERROR` line with the same text.
   - `FAIL` and `WARN` with no finding: no throw, no line.
   - Store throws Spring's `DataAccessResourceFailureException("host db-1 refused")`: `FAIL` throws with the class name and without `db-1`; `WARN` logs one `WARN` line without `db-1`.
   - The same with `org.jooq.exception.DataAccessException`.
   - The store is asked for exactly the two ids.
2. `BootstrapIdentityStartupCheckIntegrationTests` (copy the set-up of `DeploymentTenantStartupCheckIntegrationTests`: `SharedTestContainers.newDatabase()`, Flyway as superuser, `ApplicationContextRunner`, pool as the application login role):
   - Fresh database, `FAIL`: context fails; message names both handles.
   - Fresh database, `WARN` and `OFF`: starts.
   - Only the V3 membership (`55555555-5555-5555-5555-555555555555`) set to `REVOKED`: `FAIL` refuses, names `local.checker` and not `local.admin`.
   - One `REVOKED`, one (`dddddddd-dddd-dddd-dddd-dddddddddd03`) `SUSPENDED`: `FAIL` starts.
   - Both `REVOKED`, then `local.admin` given an `ACTIVE` membership in the `PLATFORM` organisation (insert as owner, `member_number` from `TestMemberNumbers`): `FAIL` refuses and names organisation `00000000-0000-0000-0000-000000000000`.
   - `user_account` of both renamed and set inactive, memberships still `ACTIVE`: `FAIL` refuses.
3. `iam/config/BootstrapIdentityCheckPropertiesTests` (pattern: `DeploymentMarketsPropertiesTests`, which loads the real YAML files):
   - base profile: `OFF`; `production`: `FAIL`; `production` with the variable set to `WARN`: `WARN`; value `MAYBE`: binding fails.

Existing production-profile tests are unaffected: they load small configurations without component scanning (`ProductionDatabaseStartupTests.RealStart` imports only `DatabaseApplicationRoleCheck`'s configuration; `ProductionSecurityProfileTests` has its own `@Configuration`). By reading only; run them.

### Documents to change in the same commit

- `docs/security/production-hardening.md`, "Bootstrap identities": the check, its modes, the query, what satisfies it.
- `docs/operations/country-deployments.md`: section 6 (third start-up check with its query), section 7 steps 3 to 5 (step 3's `WARN` now applies to **every** new deployment, not only a non-`KE` one; step 5 removes the variable after the query returns no rows), and O13's effect.
- `docs/operations/coolify-deployment.md`: variable row next to line 61, and an upgrade note.
- `docs/development/configuration-properties.md`: inventory row after line 73.
- `docs/architecture/accounting-readiness-report.md`, "Waived: bootstrap identities": the control now exists; **condition 1 stays open** until the evidence is recorded.
- `CLAUDE.md`, "Security": one sentence. Comments beside both YAML keys.

### Migration

None. `SELECT` on the table is already granted by V42.

### Rotated rather than removed

An environment that rotates the credentials and keeps the identities still has `ACTIVE` memberships, so it is refused. It must record the owner's signed waiver and set `WARN` explicitly. The check cannot see Keycloak and must not pretend to.

### Evidence only the owner can supply

1. For each real environment: its name, the date, and the result of the query above.
2. Confirmation that both Keycloak accounts are disabled or removed there. The committed realm file holds demo passwords for both.
3. Or a signed waiver per environment.
4. The decision on O13: how the first platform administrator of a new environment is created.

#477 can merge without these. It cannot close condition 1 without them.

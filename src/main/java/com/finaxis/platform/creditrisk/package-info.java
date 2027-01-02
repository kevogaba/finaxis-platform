/**
 * Credit risk (epic #621, ADR 0070): what secures a loan besides the borrower's own deposits, how
 * good each loan is, what is set aside for it, and what happens when it is not repaid.
 *
 * <p>#623 declares the module, its first permission and the two control accounts it will prove, the
 * allowance for loan losses and the interest in suspense. Every table and act comes with its own
 * sub-issue. {@code lending} never depends on this module: what it needs from here it asks through
 * ports in its own base package, such as {@code LoanSecurity}.
 *
 * <p>#625 adds the members who guarantee a loan: their consent through {@code member}, and the hold
 * on their money, which {@code deposits} keeps. The base package is what other modules may use:
 * {@code iam} implements {@code CreditRiskPermissionGuard} and {@code lifecycle} implements {@code
 * CreditRiskTenantLookup} there, and this module depends on neither.
 *
 * <p>BIAN: Collateral Asset Administration (adapted), Collections (adapted). See
 * docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Credit risk",
    allowedDependencies = {
      "common::application",
      "common::audit",
      "common::context",
      "common::id",
      "common::maker-checker",
      "common::persistence",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "deposits",
      "lending",
      "member",
      "jooq"
    })
package com.finaxis.platform.creditrisk;

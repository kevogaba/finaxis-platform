/**
 * Member loans (epic #603, ADR 0069).
 *
 * <p>#606 holds what stands around a loan before there is one: the policies that say who approves
 * which loans, the register of insiders, and the core capital that limits one borrower. The base
 * package is what other modules may use: {@code iam} implements {@code LendingPermissionGuard} and
 * {@code lifecycle} implements {@code LendingTenantLookup} there, and this module depends on
 * neither.
 *
 * <p>BIAN: Consumer Loan (adapted), Loan (adapted). See
 * docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Lending",
    allowedDependencies = {
      "common::application",
      "common::audit",
      "common::context",
      "common::maker-checker",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "member",
      "regulatory::policy",
      "jooq"
    })
package com.finaxis.platform.lending;

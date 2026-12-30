/**
 * Member loans (epic #603, ADR 0069).
 *
 * <p>#606 holds what stands around a loan before there is one: the policies that say who approves
 * which loans, the register of insiders, and the core capital that limits one borrower. #605 adds
 * the products and the versions of their terms, checked against the market's law, the by-laws and
 * the accounts a loan posts to. #608 adds the applications: what a member asks for, their files and
 * the stages that have to look at it. The base package is what other modules may use: {@code iam}
 * implements {@code LendingPermissionGuard} and {@code lifecycle} implements {@code
 * LendingTenantLookup} there, and this module depends on neither.
 *
 * <p>BIAN: Consumer Loan (adapted), Loan (adapted). See
 * docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Lending",
    allowedDependencies = {
      "accounting",
      "accounting::domain",
      "accounting::posting",
      "common::application",
      "common::audit",
      "common::context",
      "common::data-keys",
      "common::documents",
      "common::id",
      "common::maker-checker",
      "common::payments",
      "common::persistence",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "member",
      "member::policy",
      "regulatory::policy",
      "jooq"
    })
package com.finaxis.platform.lending;

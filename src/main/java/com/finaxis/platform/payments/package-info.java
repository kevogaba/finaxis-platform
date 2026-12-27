/**
 * How money reaches and leaves a society (epic #566, ADR 0067): settlement accounts, receipts,
 * payouts, tills, statements, cheques and check-off. It moves money and never posts a product's own
 * entry.
 *
 * <p>#568 holds the settlement accounts, each with the GL account behind it, and the file profiles
 * that say how a provider's or an employer's file is laid out, so that no code names one. The base
 * package is what other modules may use: {@code iam} implements {@code PaymentPermissionGuard} and
 * {@code lifecycle} implements {@code PaymentTenantLookup} there, and this module depends on
 * neither.
 *
 * <p>BIAN: Payment Order Initiation (adapted), Branch Currency Management (adapted), Account
 * Reconciliation (adapted), Cheque Processing (adapted) — settlement accounts and file profiles are
 * the ground each of them stands on. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Payments",
    allowedDependencies = {
      "accounting",
      "accounting::domain",
      "accounting::posting",
      "common::application",
      "common::audit",
      "common::context",
      "common::data-keys",
      "common::id",
      "common::maker-checker",
      "common::persistence",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "jooq"
    })
package com.finaxis.platform.payments;

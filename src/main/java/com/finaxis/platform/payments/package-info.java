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
 * <p>#569 decides where a receipt's money goes. A product is reached only through {@code
 * ObligationProvider} in {@code common::payments}, which this module alone calls.
 *
 * <p>#570 holds the tills, their sessions and the cash that moves between them, posted when it is
 * received. A transfer's approver is held to the authority limit of {@code common::authority}.
 *
 * <p>#571 takes in the statements of settlement accounts. A file is kept encrypted, read by a job
 * and kept whole or refused, and a transaction is kept once however many files repeat it.
 *
 * <p>#572 pays members out. A product asks through {@code PayoutDispatcher} and answers for a
 * payout that failed through {@code PayoutSource}, both in {@code common::payments}. Where a member
 * is paid is kept here, encrypted, so this module depends on the base package of {@code member}.
 *
 * <p>#575 asks each employer what to deduct from its staff. The schedule is what the products
 * expect of each member, built by a job and kept encrypted; the staff and their payroll numbers
 * come from {@code member::check-off}.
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
      "common::authority",
      "common::context",
      "common::data-keys",
      "common::day-end",
      "common::documents",
      "common::id",
      "common::jobs",
      "common::maker-checker",
      "common::payments",
      "common::persistence",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "member",
      "member::check-off",
      "member::policy",
      "jooq"
    })
package com.finaxis.platform.payments;

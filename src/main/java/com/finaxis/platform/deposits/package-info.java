/**
 * Member deposits and savings (epic #585, ADR 0068): non-withdrawable member deposits (BOSA) and
 * withdrawable savings (FOSA) on one engine, with a ledger, a control account and permissions of
 * their own.
 *
 * <p>What differs between the two families is in {@code FamilyPolicy} and nowhere else. #587 holds
 * the products and their versioned terms, #588 the accounts and the one writer of a balance, #591
 * the opening balances and the proof of both control accounts, #592 the daily interest on savings
 * and #593 the yearly interest on member deposits, which is declared, approved, posted and paid.
 * #595 pays savings out, #596 holds the fixed and call deposits, and #597 the charges and the
 * standing instructions. #598 finds the members behind with their monthly deposits, and #599 the
 * savings nobody touches: they go dormant, and in the end where the law sends them. #600 refunds
 * the members who leave, and pays loans from deposits for the module that lends. #601 loads the
 * opening balances from files. The base package is what other modules may use: {@code iam}
 * implements {@code DepositPermissionGuard} and {@code lifecycle} implements {@code
 * DepositTenantLookup} there, and this module depends on neither. It depends on {@code shares} for
 * one thing: it pays a dividend into savings (#594). Its port {@code SavingsCredits} pays a loan
 * into them (#610).
 *
 * <p>BIAN: Savings Account (adapted), Term Deposit (adapted). See
 * docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Deposits",
    allowedDependencies = {
      "accounting",
      "accounting::domain",
      "accounting::posting",
      "accounting::statements",
      "common::application",
      "common::audit",
      "common::context",
      "common::data-keys",
      "common::day-end",
      "common::documents",
      "common::id",
      "common::jobs",
      "common::maker-checker",
      "common::messaging",
      "common::payments",
      "common::persistence",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "member",
      "member::policy",
      "regulatory::policy",
      "shares",
      "jooq"
    })
package com.finaxis.platform.deposits;

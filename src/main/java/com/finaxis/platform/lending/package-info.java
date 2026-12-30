/**
 * Member loans (epic #603, ADR 0069).
 *
 * <p>#606 holds what stands around a loan before there is one: the policies that say who approves
 * which loans, the register of insiders, and the core capital that limits one borrower. #605 adds
 * the products and the versions of their terms, checked against the market's law, the by-laws and
 * the accounts a loan posts to. #608 adds the applications: what a member asks for, their files,
 * the stages that have to look at it, what each of them decides and the offer. The appraisal asks
 * {@code deposits} and {@code shares} what the member has. #609 adds the loan itself: its schedule,
 * what is owed on it and every movement of that, each posted with it. #610 pays it out: the member
 * accepts the offer, and a person who approved nothing of it sends the money to savings, through
 * {@code deposits}, or to a payout. #611 takes the repayments: from receipts, as the provider of
 * what a member owes on loans, and from the borrower's own deposits or shares through the ports of
 * those modules. #612 works out and posts what every loan earned each day and charges what falls
 * due with an instalment. #613 asks whether the security a loan needs is there and pledges the
 * borrower's own deposits for it. #617 tells the member of all that, through {@code
 * common::messaging}. #618 brings in the loans that ran in the old books, as the detail of an
 * opening batch, and states a loan under accounting's statement contract. The base package is what
 * other modules may use: {@code iam} implements {@code LendingPermissionGuard} and {@code
 * lifecycle} implements {@code LendingTenantLookup} there, and this module depends on neither.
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
      "accounting::statements",
      "common::application",
      "common::audit",
      "common::authority",
      "common::context",
      "common::data-keys",
      "common::day-end",
      "common::documents",
      "common::id",
      "common::maker-checker",
      "common::messaging",
      "common::payments",
      "common::persistence",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "deposits",
      "member",
      "member::policy",
      "regulatory::policy",
      "shares",
      "jooq"
    })
package com.finaxis.platform.lending;

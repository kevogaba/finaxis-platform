/**
 * Member share capital (epic #551, ADR 0064): share products, accounts, movements, transfers,
 * offsets and dividends.
 *
 * <p>#553 holds the share products and their versioned terms, #554 the accounts, their movements
 * and reversals ({@code ShareMovementService} is the one writer of a balance). The base package is
 * what other modules may use: {@code iam} implements {@code SharePermissionGuard} and {@code
 * lifecycle} implements {@code ShareTenantLookup} there, and this module depends on neither. A
 * module that receives money pays into an account through {@code ShareContributions} (#555), and
 * one that lends says who owes through {@code MemberIndebtedness} (#556). #557 answers accounting
 * for the share capital: the proof of its control account and the detail of an opening batch, and
 * #439 states one account over a window. #559 works out dividends in the background, out of what a
 * surplus appropriation set aside, and #562 has them approved, posted and reversed. #564 pays one
 * out, as shares or through {@code DividendPayout}, which the module that keeps members' savings or
 * cash implements. #560 tells the member register who is behind with their compulsory shares. #561
 * holds a member's exit until their shares are transferred or set off. #563 loads members' opening
 * shares from a file.
 *
 * <p>BIAN: Position Keeping (adapted), Corporate Action (adapted) — no BIAN domain covers a
 * member's equity in the society (FX-DEV-006). See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Shares",
    allowedDependencies = {
      "accounting",
      "accounting::domain",
      "accounting::posting",
      "accounting::statements",
      "common::application",
      "common::audit",
      "common::context",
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
      "jooq"
    })
package com.finaxis.platform.shares;

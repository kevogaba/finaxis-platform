/**
 * Lifecycle application services built on public transition, audit, and persistence contracts.
 *
 * <p>The business calendar (market holidays, tenant and branch closures and the {@code
 * BusinessCalendar} port) is held here too (#507).
 *
 * <p>BIAN: none — platform-specific boundary. Tenant, branch, user and membership state machines,
 * tenant provisioning, the controlled business date and the business calendar are SaaS platform
 * concerns with no BIAN Service Domain. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Lifecycle",
    allowedDependencies = {
      "accounting",
      "accounting::domain",
      "common::application",
      "common::audit",
      "common::context",
      "common::data-keys",
      "common::day-end",
      "common::id",
      "common::integration",
      "common::jobs",
      "common::maker-checker",
      "common::payments",
      "common::persistence",
      "common::scheduling",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "creditrisk",
      "deposits",
      "lending",
      "member",
      "notifications",
      "notifications::email",
      "regulatory",
      "regulatory::policy",
      "payments",
      "shares",
      "jooq"
    })
package com.finaxis.platform.lifecycle;

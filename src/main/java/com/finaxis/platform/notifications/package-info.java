/**
 * Notification delivery module: sends the emails other modules ask for, as background jobs.
 *
 * <p>#536 adds the member message templates: platform defaults, tenant overrides and their
 * resolution by language. Its permission and business-date ports, in the base package, are
 * implemented by {@code iam} and {@code lifecycle}. It implements {@code common::messaging}: a
 * message is recorded in the caller's transaction and sent by a job the outbox queues.
 *
 * <p>BIAN: Contact Handler (adapted) — outbound transactional email and SMS messages, not two-way
 * customer contact. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Notifications",
    allowedDependencies = {
      "common::application",
      "common::audit",
      "common::context",
      "common::integration",
      "common::jobs",
      "common::messaging",
      "common::persistence",
      "common::transitions",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "regulatory::policy",
      "jooq"
    })
package com.finaxis.platform.notifications;

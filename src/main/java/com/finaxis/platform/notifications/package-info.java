/**
 * Notification delivery module: sends the emails other modules ask for, as background jobs.
 *
 * <p>BIAN: Contact Handler (adapted) — outbound transactional email only, not multi-channel
 * customer contact. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Notifications",
    allowedDependencies = {
      "common::audit",
      "common::integration",
      "common::jobs",
      "common::persistence",
      "jooq"
    })
package com.finaxis.platform.notifications;

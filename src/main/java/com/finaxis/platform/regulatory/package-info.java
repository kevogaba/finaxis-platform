/**
 * Regulatory foundation (epic #501, ADR 0060): the market packs, their effective-dated versions and
 * the cited parameters each version holds. Packs are global platform reference data with no tenant
 * (ADR 0060 D1). The pack-version lifecycle (#509) is the platform maker-checker over those
 * versions, its permission port {@code RegulatoryPermissionGuard} implemented by identity; the
 * parameter catalogue is #506 and the read port other modules use is #510.
 *
 * <p>BIAN: Regulatory Compliance (adapted) — BIAN's Service Domain interprets regulatory
 * requirements and runs compliance tests; Finaxis holds the interpreted requirements as versioned,
 * cited parameters per pack and serves them to other modules, running no compliance tests of its
 * own. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Regulatory",
    allowedDependencies = {
      "common::transitions",
      "common::application",
      "common::audit",
      "common::context",
      "common::persistence",
      "common::web-api",
      "common::web-idempotency",
      "common::web-versioning",
      "jooq"
    })
package com.finaxis.platform.regulatory;

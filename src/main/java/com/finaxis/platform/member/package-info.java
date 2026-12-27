/**
 * The SACCO member register (epic #530, ADR 0062): the member, their KYC and their lifecycle, from
 * application to exit. A member is not a staff user; "membership" in {@code iam} and {@code
 * lifecycle} is a staff user's access to a tenant.
 *
 * <p>#532 holds the register schema, the member state machine, the member number and the capture,
 * amendment and reads of a draft member, #537 its identifiers, and #540 the employer register and a
 * draft's employments, read by check-off through the {@code check-off} named interface. #542 added
 * the consent register ({@code MemberConsents}), data-subject requests and erasure. The base
 * package is what other modules may use: {@code iam} implements {@code MemberPermissionGuard} and
 * {@code lifecycle} implements {@code MemberNumberFormatLookup}, {@code MemberBranchLookup}, {@code
 * MemberBusinessDateLookup} and {@code MemberCountryLookup} there, and this module depends on
 * neither {@code iam} nor {@code lifecycle}.
 *
 * <p>#544 posts the entrance fee at admission: one adapter, {@code LedgerMemberAdmissionFee}, calls
 * accounting's posting contract.
 *
 * <p>#549 imports a legacy register from a file, dry run by a background job.
 *
 * <p>A product learns what a member may do only through {@code MemberStandings} (#546); no class
 * outside this module reads its tables.
 *
 * <p>BIAN: Party Reference Data Directory (adapted), Party Lifecycle Management (adapted) — a SACCO
 * member is customer and owner at once, and the number, identifiers and status model are the
 * SACCO's own. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Member",
    allowedDependencies = {
      "accounting::domain",
      "accounting::posting",
      "common::application",
      "common::audit",
      "common::context",
      "common::data-keys",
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
      "regulatory::policy",
      "jooq"
    })
package com.finaxis.platform.member;

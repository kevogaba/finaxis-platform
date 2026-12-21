# Regulatory weekend seed: when `V66` skips

`V66` seeds version 2 of the four seeded packs, which adds `weekend_days` (ADR 0060 Q16). It runs
once, as a Flyway migration, and it is **fail-safe and all-or-nothing**: when it cannot seed, it
skips and writes nothing, so a deploy is never blocked by it. This page says what the skip means
and how to seed the weekend later through the platform routes.

## What the WARNING means

When `V66` skips, the database server log holds one `WARNING` that starts `V66 skipped, and nothing
was changed`. It names each pack and the reason. The migration itself succeeds, and Flyway records
`V66` as applied, so it will not run again. Nothing is changed: every pack keeps its version 1, and
no `weekend_days` row exists.

The skip has two reasons, and it applies to all four packs together:

- **`holds N versions`**: a pack already has a version other than version 1 (a proposed, pending,
  approved or superseded version). Find it with
  `GET /api/v1/platform/regulatory-packs/{pack_id}/versions` and read its status and dates.
- **`has a tenant bound to it whose business date has reached 01-01-2027`**: a tenant bound to the
  pack has a business date on or after 2027-01-01. Version 2 starts on that date, so it would
  rewrite that tenant's past (ADR 0060 Q2). The migration does not change the date to avoid this.

Until the weekend is seeded, a bound tenant's calendar keeps the stand-in weekend, Saturday and
Sunday, because its version in force omits `weekend_days`. That is the intended state, not an error.

A **damaged seed** is different: a pack missing, a version 1 that is not as `V64` left it, or a
`weekend_days` already on version 1. Those still fail the migration, because they are not states a
deploy can wait out. Investigate them before starting the release.

## Seeding the weekend later through the routes

Do not edit the seeded rows or re-run `V66`. Propose a new version instead, as a platform
maker-checker pair (ADR 0060 Q1, Q2):

1. **Choose the effective date.** It must be after the pack's current date: the later of the UTC
   date and the greatest business date of any tenant bound to the pack. The route refuses any other
   date with `regulatory.pack_version_effective_from_not_future` (422). Choose the first day of a
   month after every bound tenant's business date.
2. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of version 1's parameters, copied, plus `weekend_days` with the value
   `["SATURDAY","SUNDAY"]`, cited `ADR 0060 Q16`, as `V66` cites it. The version starts as a draft.
   Amend it with `PATCH .../versions/{version_id}` if needed.
3. **Submit** it with `POST .../versions/{version_id}/submit` (the maker).
4. **Approve** it with `POST .../versions/{version_id}/approve` as a second platform person. The
   approval supersedes version 1 the day before the new effective date, in one call (`V68`).
   A reject or a return to the author is `.../reject` or `.../return`.
5. **Check** the result. For a bound tenant, `GET /api/v1/tenant/regulatory-profile` shows the
   version in force, and once the effective date is reached its calendar takes the weekend from
   `weekend_days`.

The four seeded packs are `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT` and `KE-SASRA-NWDT`.
The approval path, the content digest and the transition log are the same as for any version
(`docs/database/regulatory-erd.md`).

## Related

- `docs/adr/0060-regulatory-packs-and-market-policy.md`, Q16 (the weekend and its departure from Q2)
- `docs/database/regulatory-erd.md`, "Version 2 of each pack (`V66`, Q16)"
- `docs/operations/regulatory-content-check.md` (the daily check of every approved version)

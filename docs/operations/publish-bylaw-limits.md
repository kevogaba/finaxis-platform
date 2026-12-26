# Publishing the legal limits on by-laws

A society's by-laws may be stricter than its market's law, never looser
([ADR 0062 P13](../adr/0062-member-register-kyc-and-lifecycle.md)). The limits are values of the
tenant's regulatory pack. **`V100` seeds them for the two Kenyan packs** (ADR 0060 Q19), from the day
after the latest business date of any tenant bound to the pack, at the earliest 02-01-2027. A pack
without them refuses, flags and replaces nothing. A later change is a platform act by two people.

**After the upgrade, look for `V100 left` in the start-up log.** That `WARNING` names a pack that
could not be extended: publish its values as below. A version already in preparation when the upgrade
ran must hold the seeded values too, or it removes them: its comparison shows which.

## The values

| Key | Kenya, deposit-taking | Kenya, non-deposit-taking | Tanzania, both tiers |
| --- | --- | --- | --- |
| `max_exit_notice_days` | `60` (LN 95 of 2010, reg 22(3)) | `60` (LN 82 of 2020, reg 23(6)) | leave out |
| `min_dormancy_months` | `6` (LN 95 of 2010, reg 27(1)) | `12` (LN 82 of 2020, reg 27(1)) | leave out |
| `share_buildup_months` | leave out | leave out | `24` ([share keys](publish-share-keys.md)) |

The owner approved the Kenyan values on 25-12-2026. What to check before changing one, or publishing
one by hand:

- The Kenyan regulations were read as first made, on public copies. Later amendments, among them the
  2022 revision, have not been checked.
- Reg 22(3) and reg 23(6) give the society sixty days from a member's written notice to refund the
  deposits. That a longer exit notice is therefore looser than the law is our reading.
- Reg 27(1) of both speaks of a dormant **account**. Applying it to a dormant member is our reading.
- Tanzania leaves both to the by-laws. The Cooperative Societies Regulations (GN 272 of 2015),
  reg 38(1), send a withdrawing member to the by-laws' own notice, and GN 675 of 2019 states neither.
  GN 496 of 2014, reg 62(1), calls an account dormant after one year, but whether GN 496 still
  applies is unconfirmed, so no value rests on it alone.

## Publishing

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`: the full
   set of the version it succeeds plus the keys above, each cited to its instrument. The effective
   date is after the start of the latest version and after the business date of every bound tenant.
2. **Submit** it, then **approve** it as a second platform person.

When the law changes, publish the new value the same way. No code changes.

## What a society sees

- A proposal beyond the limit is refused with `422 member.bylaw_beyond_legal_limit`, which states the
  limit. A proposal made before the limit cannot be approved: withdraw it and propose again.
- By-laws already in force keep their text. `GET /api/v1/tenant/bylaws` lists each overtaken value
  in `legal_limit_breaches`, and the legal limit applies from the day the pack version starts until
  the society adopts by-laws within it.

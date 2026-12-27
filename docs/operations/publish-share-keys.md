# Publishing the share settings of a market (#553 to #562)

A share product's terms are approved, and shares are held or transferred, only where the tenant's
bound pack states the share keys of [ADR 0064](../adr/0064-member-share-capital-and-dividends.md)
("Pack keys"). **No seeded pack version holds them**; until one that does is in force, those acts
answer `409 regulatory.parameter_missing`. Publishing is a platform act by two people.

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below. A version replaces
   its predecessor whole, so publish the member KYC keys
   ([`publish-member-kyc-keys.md`](publish-member-kyc-keys.md)) in the same version, or carry them
   over.

   | Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` | Tanzania | Citation |
   | --- | --- | --- | --- | --- |
   | `share_refund_allowed` | `false` | `false` | `false` | KE LN 95 reg 21(3), LN 82 reg 22(2); TZ owner decision 26-12-2026 |
   | `compulsory_shares_seizable` | `false` | `false` | `false` | owner decision 23-12-2026 |
   | `share_terms_increase_requires_approval` | `false` | `true` | `false` | LN 82 reg 21(2); others owner decision 23-12-2026 |
   | `max_share_ownership_percent` | `20` | `20` | `20` | KE Act s.15; TZ Act s.45(1) |
   | `share_transfer_allowed` | `true` | `true` | `true` | KE Rules r.10; TZ Act s.45(2) |
   | `share_transfer_min_holding_months` | `0` | `0` | `24` | KE no rule found, so `0`: the owner confirms it before it is published; TZ Act s.45(2)(a) |
   | `share_offset_notice_days` | `14` | `14` | `14` | KE Rules r.30; TZ owner decision 23-12-2026 |
   | `dividend_allowed_bases` | both | both | both | owner decision 25-12-2026 |
   | `dividend_requires_regulator_approval` | `false` | `false` | `true` | KE no rule found, owner decision 25-12-2026; TZ GN 675 reg 22(2)(d) |
   | `dividend_withholding_tax_percent` | `5` | `5` | `10` | KE Cap. 470, Third Schedule; TZ Cap. 332 s.54(1)(a), First Schedule |

   "Both" is `["YEAR_END_BALANCE", "WEIGHTED_AVERAGE"]`. A dividend also needs posting rules for
   `DIVIDEND_DECLARATION` and, where there is a tax, `DIVIDEND_TAX`, and a mapping set whose
   `DIVIDEND_RESERVE` is the account the appropriation sets the dividend aside in. Paying one out
   as shares, by a member's choice or for unpaid shares, needs a rule for `DIVIDEND_REINVESTMENT`,
   and paying one in money needs a rule for `DIVIDEND_PAYOUT`.

   Two more are Tanzania's only: `share_buildup_initial_percent` `50` (Act s.41(1)) and
   `share_buildup_months` `24` (Act s.41(2)). Leave them out for Kenya, where the by-laws alone may
   state the months. **The night after both a compulsory product and one of these are in force, every
   member behind is sent a message**, so record what members already hold first
   ([`opening-member-shares.md`](opening-member-shares.md)).

   The laws were read as first made. Confirm each against its current text before approving.
2. **Choose the effective date.** It must be after the start of the pack's latest version (`V66`'s
   starts on 2027-01-01, and `V100`'s, in Kenya, on 2027-01-02 or later) and after the business date
   of every tenant bound to the pack. Start from the latest version's values, or the new version
   drops the limits `V100` seeded. The terms of a share product are judged by the version in force on
   the day the terms start.
3. **Submit** it (the maker), then **approve** it as a second platform person.

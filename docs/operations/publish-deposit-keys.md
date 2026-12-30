# Publishing the deposit settings of a market (#587, #589, #592, #593, #599, #600)

The terms of a deposit or savings product are proposed and approved only where the tenant's bound
pack states the keys of [ADR 0068](../adr/0068-member-deposits-and-savings.md). **No seeded pack
version holds the first three**; until one that does is in force on the day the terms start, those
acts answer `409 regulatory.parameter_missing`. Publishing is a platform act by two people.

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below: a version replaces its
   predecessor whole, so anything left out is dropped.

   | Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` | Tanzania |
   | --- | --- | --- | --- |
   | `deposit_product_types_allowed` | all seven | `["MEMBER_DEPOSIT"]` | to be confirmed |
   | `member_to_member_transfer_allowed` | the society's supervisor to confirm | not needed | to be confirmed |
   | `interest_withholding_tax_percent` | the revenue authority or a tax adviser to confirm | the same | the same |
   | `savings_dormancy_months` | to be confirmed | not needed | `12`, published by `V135` |
   | `unclaimed_after_months` | to be confirmed | not needed | `60`, published by `V135` |
   | `unclaimed_after_months_renewing_term` | to be confirmed | not needed | `60`, published by `V135` |
   | `unclaimed_destination` | to be confirmed | not needed | `SOCIETY_RESERVE`, published by `V135` |
   | `unclaimed_notice_days` | to be confirmed | not needed | `90`, published by `V135` |
   | `unclaimed_needs_general_meeting` | to be confirmed | not needed | `true`, published by `V135` |
   | `deposit_refund_max_days` | `60` (LN 95 of 2010, reg 22), to be confirmed | `60` (LN 82 of 2020, reg 23), to be confirmed | to be confirmed |
   | `deposit_offset_notice_days` | to be confirmed | to be confirmed | to be confirmed |

   The seven are `MEMBER_DEPOSIT`, `ORDINARY`, `TARGET`, `CHILDREN`, `HOLIDAY`, `FIXED` and `CALL`.
   **Confirm each value with the law's current text or a lawyer before approving it.** What ADR 0068
   read suggests that a Kenyan society that does not take deposits may not offer withdrawable
   savings, and that a Tanzanian category A society may not offer fixed deposits.
   Without `member_to_member_transfer_allowed`, savings move between a member's own accounts only.
   Without `interest_withholding_tax_percent`, interest is earned each day and none is paid; the
   first day after it is published pays all that is due. If no tax applies, publish `0`.
   Without `unclaimed_after_months` no case of unclaimed savings is ever opened, and without
   `savings_dormancy_months` a product's own `dormancy_months` has no upper bound. State the five
   `unclaimed_…` keys together: a case needs all of them. `unclaimed_destination` is `AUTHORITY`
   (the money is paid to the State's authority) or `SOCIETY_RESERVE`. **The Tanzanian values cite
   regulation 62 of GN 496 of 2014; a lawyer confirms that it still applies before go-live.** If it
   does not, publish a version without the five keys: open cases stay, and no new one is opened.
   Without `deposit_refund_max_days` a member's exit shows no day by which their deposits are due.
   Without `deposit_offset_notice_days` no loan is paid from a member's deposits; if the law asks for
   no notice, publish `0`.
2. **Choose the effective date**: after the start of the pack's latest version and after the business
   date of every tenant bound to the pack.
3. **Submit** it (the maker), then **approve** it as a second platform person.

A society also needs, before it can propose terms: receipts switched on
([`payments-setup.md`](payments-setup.md)), both control accounts
([`bosa-control-account.md`](bosa-control-account.md)), an approved posting rule for each event of
the product, and an approved mapping set that covers them. The posting rules name amounts by fact:
"What a posting rule reads" in [the data model](../database/deposits-erd.md) lists them.

**Yearly interest on non-withdrawable deposits** needs the by-law `deposit_interest_basis` as well
(`YEAR_END_BALANCE` or `WEIGHTED_AVERAGE`), and `interest_withholding_tax_percent` before its first
payment. A society that pays it out of the surplus also states `deposit_interest_source`
`SURPLUS`, and its surplus appropriation has a `DEPOSIT_INTEREST` line on the account the mapping
set gives the role `DEPOSIT_INTEREST_RESERVE`. A society that books it as a cost of the year
declares and approves it **before** it closes the year's last period.

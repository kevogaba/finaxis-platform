# Publishing the deposit settings of a market (#587, #589, #592, #593)

The terms of a deposit or savings product are proposed and approved only where the tenant's bound
pack states the keys of [ADR 0068](../adr/0068-member-deposits-and-savings.md). **No seeded pack
version holds them**; until one that does is in force on the day the terms start, those acts answer
`409 regulatory.parameter_missing`. Publishing is a platform act by two people.

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below: a version replaces its
   predecessor whole, so anything left out is dropped.

   | Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` | Tanzania |
   | --- | --- | --- | --- |
   | `deposit_product_types_allowed` | all seven | `["MEMBER_DEPOSIT"]` | to be confirmed |
   | `member_to_member_transfer_allowed` | the society's supervisor to confirm | not needed | to be confirmed |
   | `interest_withholding_tax_percent` | the revenue authority or a tax adviser to confirm | the same | the same |

   The seven are `MEMBER_DEPOSIT`, `ORDINARY`, `TARGET`, `CHILDREN`, `HOLIDAY`, `FIXED` and `CALL`.
   **Confirm each value with the law's current text or a lawyer before approving it.** What ADR 0068
   read suggests that a Kenyan society that does not take deposits may not offer withdrawable
   savings, and that a Tanzanian category A society may not offer fixed deposits.
   Without `member_to_member_transfer_allowed`, savings move between a member's own accounts only.
   Without `interest_withholding_tax_percent`, interest is earned each day and none is paid; the
   first day after it is published pays all that is due. If no tax applies, publish `0`.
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

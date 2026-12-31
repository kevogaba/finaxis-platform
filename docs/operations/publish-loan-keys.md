# Publishing the loan settings of a market (#606)

A society's approval policy for loans is proposed and approved only where its bound pack states the
key below ([ADR 0069](../adr/0069-lending.md), "Keys"). **No seeded pack version holds it**; until
one that does is in force on the day the policy starts, those acts answer
`409 regulatory.parameter_missing`. Publishing is a platform act by two people. Each later issue of
epic #603 adds its own keys to this table.

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below: a version replaces its
   predecessor whole, so anything left out is dropped.

   | Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` | Tanzania |
   | --- | --- | --- | --- |
   | `loan_committee_required` | to be confirmed | to be confirmed | `true` (GN 675 of 2019, reg 30), to be confirmed |

   `loan_committee_required` says whether the credit committee decides on every loan. `true` refuses
   a policy that leaves any amount without a `COMMITTEE` stage; `false` leaves it to the society.
   **Confirm each value with the law's current text or a lawyer before approving it**: the Kenyan
   clauses were read in a summary, not in the text itself.
2. **Choose the effective date**: after the start of the pack's latest version and after the business
   date of every tenant bound to the pack.
3. **Submit** it (the maker), then **approve** it as a second platform person.

The insider register and the core capital figures need no pack key.

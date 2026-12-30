# Publishing the loan settings of a market (#606, #605, #608)

A society's approval policy for loans is proposed and approved only where its bound pack states
`loan_committee_required`, the terms of a loan product only where it states the keys after it, and an
application is submitted and decided only where it states the last five
([ADR 0069](../adr/0069-lending.md), "Keys"). **No seeded pack version holds any of them**; until one
that does is in force on the day the policy or the terms start, those acts answer
`409 regulatory.parameter_missing`. Publishing is a platform act by two people. Each later issue of
epic #603 adds its own keys to this table.

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below: a version replaces its
   predecessor whole, so anything left out is dropped.

   | Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` | Tanzania |
   | --- | --- | --- | --- |
   | `loan_committee_required` | to be confirmed | to be confirmed | `true` (GN 675 of 2019, reg 30), to be confirmed |
   | `loan_max_term_months` | to be confirmed | to be confirmed | `60` (GN 675, reg 28(2)(q)), to be confirmed |
   | `loan_prepayment_charge_allowed` | to be confirmed | to be confirmed | `false` (GN 675, reg 37), to be confirmed |
   | `loan_security_rule` | `PARTIAL` or `FULL` (LN 95 of 2010, reg 32, asks for security), to be confirmed | the same (LN 82 of 2020, reg 32), to be confirmed | `FULL` (GN 675, reg 30), to be confirmed |
   | `loan_product_needs_authority` | to be confirmed | to be confirmed | to be confirmed |
   | `delinquent_interest_capped` | `true` (LN 95, reg 31), to be confirmed | `true` (LN 82, reg 31(4)), to be confirmed | to be confirmed |
   | `loan_delinquent_after_days` | to be confirmed | to be confirmed | to be confirmed |
   | `loan_application_required_fields` | to be confirmed | to be confirmed | to be confirmed |
   | `loan_decision_days` | `14` (LN 95, reg 38), to be confirmed | `14` (LN 82, reg 38), to be confirmed | `7` (GN 675, reg 32), to be confirmed |
   | `loan_refused_while_in_default` | to be confirmed | to be confirmed | `true` (GN 675, reg 39(3)), to be confirmed |
   | `single_borrower_secured_percent` | to be confirmed | to be confirmed | `10` (GN 675, reg 33(1)), to be confirmed |
   | `single_borrower_other_percent` | to be confirmed | to be confirmed | `5` (GN 675, reg 33(2)), to be confirmed |

   `loan_committee_required` says whether the credit committee decides on every loan. `true` refuses
   a policy that leaves any amount without a `COMMITTEE` stage; `false` leaves it to the society.
   `loan_max_term_months` is the longest a loan may run. `loan_prepayment_charge_allowed` says
   whether a product may charge for paying a loan early. `loan_security_rule` is `NONE`, `PARTIAL`
   (a product asks for some security) or `FULL` (its security covers the whole loan).
   `loan_product_needs_authority` asks for the reference of the Authority's approval on every
   version. `delinquent_interest_capped` stops the interest of a delinquent loan once it reaches
   what was owed when it became delinquent, and `loan_delinquent_after_days` says when that is.
   `loan_application_required_fields` lists what an application states before it is submitted, of
   `PURPOSE`, `ECONOMIC_SECTOR`, `MARITAL_STATUS`, `DEPENDANTS`, `INCOME`, `DEDUCTIONS`, `EXPENSES`,
   `ASSETS` and `OTHER_LOANS`, and `loan_decision_days` says how long a decision may take.
   `loan_refused_while_in_default` refuses a loan to a member who is behind with another. The two
   `single_borrower_` keys are the most that all the loans of one member may be, in percent of the
   society's core capital: the first when the product asks deposits to cover the whole loan, the
   second otherwise. An appraisal needs all three, and an approved core capital figure.
   **Confirm each value with the law's current text or a lawyer before approving it**: the Kenyan
   clauses were read in a summary, not in the text itself.
2. **Choose the effective date**: after the start of the pack's latest version and after the business
   date of every tenant bound to the pack.
3. **Submit** it (the maker), then **approve** it as a second platform person.

The insider register and the core capital figures need no pack key.

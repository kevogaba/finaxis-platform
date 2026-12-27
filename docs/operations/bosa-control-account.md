# Adding the BOSA deposits control account (#587)

A society's books hold non-withdrawable member deposits (BOSA) and withdrawable savings (FOSA) in
two control accounts ([ADR 0068](../adr/0068-member-deposits-and-savings.md) N2). The starting chart
has had both since `V126`. **A society that adopted its chart earlier, or built it by hand, has at
most one, and adds the other itself before its first BOSA product.** Nothing changes its chart for
it. Until it is done, proposing a BOSA product's terms answers
`422 deposits.control_account_wrong`.

## Steps

1. **Create the account**: `POST /api/v1/accounting/gl-accounts`, held by `gl_account.create`. It is
   a `LIABILITY`, `POSTABLE`, in the society's own currency, with `is_control_account` `true`,
   `control_subledger_kind` `MEMBER_DEPOSITS` and `manual_posting_allowed` `false`. Put it beside
   the existing members' deposits account, under the same parent. The starting charts use `200902`
   in Tanzania and `2.1.1.1.02` in Kenya.
2. **Classify it** where the pack asks for it (`GET /api/v1/accounting/classifications/requirements`):
   the same reporting lines as the existing account
   (`PUT /api/v1/accounting/gl-accounts/{id}/classifications`).
3. **Submit it, and have a second person approve it.**
4. **Rename the existing account if its name says it holds all deposits.** From now on it holds
   withdrawable savings and term deposits only (its class is `SAVINGS_DEPOSITS`).
5. **Map both roles** in the account mapping set the deposit products use: `MEMBER_DEPOSITS` to the
   new account and `SAVINGS_DEPOSITS` to the existing one, then have the set approved.

## Money already in the old account

There should be none. No manual journal reaches a control account, and an opening balance on one is
refused (`accounting.opening_subledger_detail_unavailable`) until the module that keeps the members'
accounts can say whose it is. If the trial balance shows a balance on it all the same, stop and tell
the platform operator: moving it is an accounting decision.

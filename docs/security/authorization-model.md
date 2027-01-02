# Authorization model

Keycloak authenticates users. Finaxis authorizes them. Runtime checks evaluate permission
**codes**, never role names. Roles are administration bundles that grant permission codes to
memberships in an organisation and, optionally, a selected branch.

Read this with [active organisation context](active-organisation-context.md),
[login prechecks](login-prechecks.md),
[accounting authorization](accounting-authorization.md), and
[ADR 0005](../adr/0005-organisation-lifecycle-no-hard-delete.md).

## Permission catalogue and roles

The global catalogue in `permission` holds **140 permission codes**: 54 foundation codes seeded by
`V2__platform_reference_data.sql`, 28 accounting codes (26 seeded by
`V5__accounting_permission_catalogue.sql`, `fiscal_period.lock` added by
`V41__accounting_fiscal_period_lock_permission.sql` (#364) and `accounting_draft.cancel` by
`V45__accounting_stranded_draft_cancellation.sql` (#390)), `branch.update`, added to the `branch`
module by `V19__branch_update_permission.sql` (#203), and `user.update` (platform scope) and
`membership.update` (tenant scope), added by `V32__user_and_membership_update_permissions.sql`
(#161, ADR 0033), and `role.archive` (tenant scope), added by `V33__role_archive.sql` (#297, ADR
0035), and `audit.export` (tenant scope), added by `V34__audit_export_permission.sql` (#167, ADR
0039), and `user.assign_self` (tenant scope), added by `V39__user_assign_self_permission.sql` (#342,
ADR 0044), the accounting codes of `V53`, `V54`, `V56`, `V69`-`V71`, `V73` and `V74`, the
`regulatory` and `lifecycle` codes of `V59`-`V65` and `V79` and the seventeen `member` codes (`V76`,
#532, `V77`, #534, `V80`, #536, `V82`, #538, `V84`, #540, `V86`, #542, and `V87`, #543, see
below). One of the 145, `branch.activate`, is
**DEPRECATED** (see "Branch approval"), so 144 are `ACTIVE`. Each has a
stable `permission_code`, `module_code`, `risk_level`, `system_permission`, status, and a `kind` and
`grant_scope` (see "Catalogue metadata"). Module codes are `tenant`, `branch`, `iam`, `audit`,
`settings`, `accounting`, `regulatory`, `lifecycle` and `member`; risk levels are `LOW`, `MEDIUM`,
`HIGH`, and `CRITICAL`.

`V59__regulatory_pack_schema.sql` (#503, ADR 0060) opens the E0 block `42000000-…` with three
`PLATFORM`-scope codes under the new module code `regulatory`: `regulatory_pack.view` (`LOW`), and
`regulatory_pack.propose` and `regulatory_pack.approve` (`HIGH`), held by `PLATFORM_SUPER_ADMIN`
only. #509's services check them; the routes come with #513.

`V60__configuration_change_log.sql` (#504, ADR 0060) adds `config_change.view` (`42000000-…-004`,
`VIEW`, `TENANT` scope, `MEDIUM`, module `audit`), the read of the configuration change log with old
and new values (sensitive values masked). It is held by `PLATFORM_SUPER_ADMIN`, every seeded
`TENANT_ADMIN` outside the `PLATFORM` organisation and the bootstrap `local-admin` only;
`TENANT_AUDITOR` does not hold it.

`V61__tenant_data_keys.sql` (#505, ADR 0060 Q9) adds `tenant_data_key.view` (`42000000-…-005`,
`VIEW`, `PLATFORM` scope, `LOW`, module `regulatory`) and `tenant_data_key.rotate` (`MUTATION`,
`PLATFORM` scope, `CRITICAL`, requires the view, `…006`). Both are held by `PLATFORM_SUPER_ADMIN`
only; `rotate` covers the DEK rotation, destroying a retired version and the KEK re-wrap.

`V79__background_job_permissions.sql` (ADR 0063, decision 13) adds `background_job.view`
(`40000000-…-070`, `VIEW`, `PLATFORM` scope, `LOW`, module `lifecycle`) and `background_job.rerun`
(`MUTATION`, `PLATFORM` scope, `HIGH`, requires the view, `…071`): the failed background jobs of
every tenant, and running them again. Both are held by `PLATFORM_SUPER_ADMIN` only.

`V62__business_calendar.sql` (#507, ADR 0060 D13, Q7, Q8) adds four codes in module `lifecycle`:

| Id | Code | Kind | Scope | Risk | Requires view | Holders |
| --- | --- | --- | --- | --- | --- | --- |
| `…007` | `market_holiday.manage` | `MUTATION` | `PLATFORM` | `MEDIUM` | `business_calendar.view` | `PLATFORM_SUPER_ADMIN` only |
| `…008` | `business_calendar.view` | `VIEW` | `TENANT` | `LOW` | | Every seeded `TENANT_ADMIN`, the bootstrap `local-admin`, `PLATFORM_SUPER_ADMIN` |
| `…009` | `business_calendar.propose` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | The same tenant administrators |
| `…010` | `business_calendar.approve` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | The same tenant administrators |

No non-admin seeded bundle holds any of them; a tenant composes its own roles. The
`market_holiday.manage` mutation requires `business_calendar.view` in the platform organisation
(the `V22` pairing; the view is a tenant code, held there by `PLATFORM_SUPER_ADMIN`). The tenant
administrators' three codes are derived from `grant_scope` for a new tenant.

- **Closures (Q8).** A closure's proposer never approves, rejects or cancels it, and only the
  proposer withdraws it. An approver may cancel an approved closure before its date. The
  second-person refusals are `DENIED` audit rows (`recordIndependently`). A decision names only
  a closure id, so an unknown or invisible closure is one unnamed 403, and a 404 is answered only
  to a tenant-wide holder (ADR 0030 point 6).
- **Holidays (Q7).** Single-step platform writes with no second person: a holiday is created,
  renamed or cancelled by a `market_holiday.manage` holder alone.

`V63__authority_limits.sql` (#508, ADR 0060 D10, Q11, Q12) adds three codes in module `iam`, all
`TENANT` scope, held by `PLATFORM_SUPER_ADMIN` and every seeded `TENANT_ADMIN` and the bootstrap
`local-admin` only:

| Id | Code | Kind | Risk | Requires view | Holders |
| --- | --- | --- | --- | --- | --- |
| `…011` | `authority_limit.view` | `VIEW` | `LOW` | | The administrators above |
| `…012` | `authority_limit.propose` | `MUTATION` | `HIGH` | `authority_limit.view` | The same administrators |
| `…013` | `authority_limit.approve` | `MUTATION` | `HIGH` | `authority_limit.view` | The same administrators |

`ACCOUNTING_APPROVER` does not hold them, though it approves the journals the limits govern (Q12).
The `authority_limit.propose` code also withdraws one's own proposal, and `authority_limit.approve`
approves or rejects another person's. The catalogue is now 110 codes, 109 `ACTIVE`, and the E0
block is `…001`-`…013`.

**The self rule (Q12).** A limit on oneself, or on a role the caller holds at any scope, also needs
`user.assign_self` tenant-wide, checked on the propose route and at approval, after the route's own
permission. A refusal is the named 403 of `user.assign_self` and a `DENIED` row with reason
`iam.authority_limit_self_requires_assign_self`. Only the administrators hold `user.assign_self`,
so a non-administrator cannot limit themselves or a role they hold. Reject and withdraw take no
self rule.

`V76__member_register.sql` (#532, ADR 0062) opens the block `43000000-…` with three `TENANT`-scope
codes in module `member`, held by `PLATFORM_SUPER_ADMIN`, every seeded `TENANT_ADMIN` and the
bootstrap `local-admin` only: `member.view` (`…001`, `VIEW`, `LOW`), `member.capture` (`…002`,
`MUTATION`, `MEDIUM`) and `member.approve` (`…003`, `MUTATION`, `HIGH`), the two mutations requiring
`member.view`. `member.approve` is checked and audited by the application routes (#543): return,
reject, approve, admit and withdrawal by another person or by an author who no longer captures;
return, reject, approve and admit at the home branch and never by the captor or a submitter. The
catalogue is now
129 codes, 128 `ACTIVE`.

`V77__member_bylaws.sql` (#534) adds three more `TENANT`-scope codes in module `member`, held by the
same administrators only: `bylaw.view` (`…004`, `VIEW`, `LOW`), `bylaw.propose` (`…005`,
`MUTATION`, `HIGH`) and `bylaw.approve` (`…006`, `MUTATION`, `HIGH`), the two mutations requiring
`bylaw.view`. The proposer never approves or rejects a version and only the proposer withdraws it
(a `403` recorded `DENIED`). The catalogue is now 132 codes, 131 `ACTIVE`.

`V80__notification_templates.sql` (#536) adds two `TENANT`-scope codes in module `member`, held by
the same administrators only: `notification_template.view` (`…007`, `VIEW`, `LOW`) and
`notification_template.manage` (`…008`, `MUTATION`, `HIGH`, requiring the view). One person edits a
template; the change is audited and recorded in the configuration change log. The catalogue is now
136 codes, 135 `ACTIVE`.

`V91__default_template_permission.sql` adds `notification_default_template.manage` (`…019`,
`MUTATION`, `HIGH`, `PLATFORM` scope, requiring `notification_template.view`), held by
`PLATFORM_SUPER_ADMIN` only. It gates
`PUT /api/v1/platform/notification-templates/{event_code}/{channel}/{language}`; the list beside it
needs `notification_template.view` in the platform organisation. The catalogue is now 147
codes, 146 `ACTIVE`.

`V92__maker_checker_switch_requests.sql` adds `maker_checker_switch.disable`
(`40000000-…-072`, `MUTATION`, `TENANT`, `HIGH`, requiring `settings.view`), held by the
administrator roles only (ADR 0066). It gates requesting, approving, rejecting and withdrawing the
turn-off of a maker-checker switch; the requester never approves or rejects, and must still hold it
at approval. The catalogue is now 148 codes, 147 `ACTIVE`.

`V82__member_identity_verification.sql` (#538) adds `member_identity.verify` (`…009`, `MUTATION`,
`TENANT`, `MEDIUM`, requiring `member.view`), held by the same administrators only. The verification
`POST` checks it at the home branch and refuses the member's captor and submitters.

`V84__member_employers.sql` (#540) adds three `TENANT`-scope codes in module `member`, held by the
same administrators only: `employer.view` (`…010`, `VIEW`, `LOW`), `employer.manage` (`…011`,
`MUTATION`, `MEDIUM`) and `employer.approve` (`…012`, `MUTATION`, `HIGH`), the two mutations
requiring `employer.view`. The view held at any one branch reads the whole register, since an
employer carries no branch. The proposer of a registration or change never approves or rejects it
(a `403` recorded `DENIED`), and only the proposer withdraws it (under `employer.manage`, refused
the same way for anyone else). The catalogue is now 140 codes, 139 `ACTIVE`.

`V86__member_consent_and_data_subject_requests.sql` (#542) adds four `TENANT`-scope codes in module
`member`, held by the same administrators only: `member_consent.record` (`…013`, `MUTATION`,
`MEDIUM`, requiring `member.view`), `data_subject_request.view` (`…014`, `VIEW`, `LOW`), the data
protection officer's permission, and `data_subject_request.manage` (`…015`) and `.approve`
(`…016`), both `MUTATION`, `HIGH`, requiring the view. The request permissions are checked
tenant-wide. Whoever recorded an erasure request never approves it (a `403` recorded `DENIED`).
The catalogue was then 144 codes, 143 `ACTIVE`.

`V87__member_documents.sql` (#543) adds `member_document.view` (`…017`, `VIEW`, `TENANT`,
`MEDIUM`, module `member`), held by the same administrators only. Opening a member's document other
than the photo or signature needs it at the home branch, on top of `member.view`. The catalogue was
then 145 codes, 144 `ACTIVE`.

`V88__member_revision.sql` (#545) adds `member_change.approve` (`…018`, `MUTATION`, `TENANT`,
`HIGH`, module `member`, requiring `member.view`), held by the same administrators only. It refuses
a proposed change to an admitted member, at the home branch and, for a move, at the new one; its
proposer never does (a `403` recorded `DENIED`). The catalogue is now 146 codes, 145 `ACTIVE`.

Approving a change (#545c, no migration) needs the same code, at the home branch and, for a move,
at the new one, and the same second person. It does not also need `member_identity.verify`: the
numbers the approver types are recorded as their verification under `member_change.approve`.

`V101__share_products.sql` (#553, ADR 0064) opens the block `44000000-…` with three `TENANT`-scope
codes in module `shares`, held by the same administrators only: `share_product.view` (`…001`,
`VIEW`, `LOW`), `share_product.propose` (`…002`, `MUTATION`, `MEDIUM`) and `share_product.approve`
(`…003`, `MUTATION`, `HIGH`), the two mutations requiring `share_product.view`. The proposer never
rejects a version and only the proposer withdraws it (a `403` recorded `DENIED`). The proposer
approves their own only where the tenant switched `require_maker_checker_for_share_products` off,
and that is audited `HIGH` as a self-approval (ADR 0064 S19). The catalogue is now 156 codes, 155
`ACTIVE`.

`V102__share_accounts.sql` (#554) adds `share_account.view` (`…004`, `VIEW`, `LOW`),
`share_movement.post` (`…005`) and `share_movement.reverse` (`…006`), both `MUTATION`, `HIGH` and
requiring the view, held by the same administrators only. All three are target-aware: a holder at a
branch sees and acts on that branch's accounts alone, and an account another branch holds is one
unnamed `403`, as an unknown id is (`404` only for a tenant-wide holder). Taking a payment and
reversing one also post, so the actor's session is on the account's branch, and a reversal needs
`journal.reverse` too. Whoever posted a payment never reverses it (`accounting.journal_self_reversal`),
whatever the tenant's switch says. The catalogue is now 159 codes, 158 `ACTIVE`.

`V103__share_transfers.sql` (#556) adds `share_transfer.request` (`…007`, `MUTATION`, `MEDIUM`) and
`share_transfer.approve` (`…008`, `MUTATION`, `HIGH`), both requiring `share_account.view` and held
by the same administrators only. They are target-aware at the branch of the account the shares
leave. An approval posts, so the session is on that branch, and accounts of two branches also need
`journal.post_inter_branch`. The person who asked approves only while the tenant's switch is off.
The catalogue is now 161 codes, 160 `ACTIVE`.

`V105__share_offsets.sql` (#558) adds `share_offset.request` (`…009`) and `share_offset.approve`
(`…010`), both `MUTATION` and `HIGH`, requiring `share_account.view` and held by the same
administrators only. They are target-aware at the branch of the share account. A lending module asks
and approves for a person who holds them; rejecting needs the approval permission and withdrawing
the request one. The person who asked approves only while the tenant's switch is off. The catalogue
is now 163 codes, 162 `ACTIVE`.

`V106__dividend_declarations.sql` (#559) adds `dividend.view` (`…011`, `VIEW`, `LOW`) and
`dividend.prepare` (`…012`, `MUTATION`, `MEDIUM`, requires the view), held by the same administrators
only and checked tenant-wide: a dividend belongs to the society, not to a branch. Preparing covers
declaring, setting the rates, computing and cancelling a draft. The catalogue is now 165 codes, 164
`ACTIVE`.

`V108__dividend_approval.sql` (#562) adds `dividend.approve` (`…013`, `MUTATION`, `HIGH`, requires
`dividend.view`), held by the same administrators only and checked tenant-wide. It returns, approves
and reverses a dividend; the reversal also needs `journal.reverse`. Submitting and withdrawing stay
with `dividend.prepare`. A person who declared or submitted a dividend approves it only while the
tenant's switch is off. The catalogue is now 166 codes, 165 `ACTIVE`.

`V113__settlement_accounts.sql` (#568, ADR 0067) opens the block `45000000-…` with four
`TENANT`-scope codes in module `payments`, held by the same administrators only and checked
tenant-wide: `settlement_account.view` (`…001`, `VIEW`, `LOW`), `settlement_account.propose`
(`…002`, `MUTATION`, `MEDIUM`), `settlement_account.approve` (`…003`, `MUTATION`, `HIGH`) and
`file_profile.manage` (`…004`, `MUTATION`, `MEDIUM`), the mutations requiring the view. The proposer
approves their own account only while the tenant's switch is off, never rejects it, and alone
withdraws it; closing one needs `settlement_account.approve`. The catalogue is now 170 codes, 169
`ACTIVE`.

`V114__tills_and_cash_transfers.sql` (#570, ADR 0067) adds six more, held by the same administrators
only and checked at the till's branch (tenant-wide or there): `till.view` (`…005`, `VIEW`, `LOW`),
`till.manage` (`…006`, `MUTATION`, `MEDIUM`), `till_session.operate` (`…007`, `MUTATION`, `MEDIUM`),
`till_session.supervise` (`…008`, `MUTATION`, `HIGH`), `cash_transfer.request` (`…009`, `MUTATION`,
`MEDIUM`) and `cash_transfer.approve` (`…010`, `MUTATION`, `HIGH`), the mutations requiring the view.
A teller's role needs `till_session.operate` and `cash_transfer.request` at their branch. Only the
person who holds a till acts on its session, and only another reopens it. The catalogue is now 176
codes, 175 `ACTIVE`.

`V115__statements.sql` (#571, ADR 0067) adds two more, held by the same administrators only and
checked tenant-wide: `statement.view` (`…011`, `VIEW`, `MEDIUM`, because a line names who paid) and
`statement.import` (`…012`, `MUTATION`, `MEDIUM`, requiring the view). An import needs no second
person, because a statement moves nothing by itself. The catalogue is now 178 codes, 177 `ACTIVE`.

`V116__payouts.sql` (#572, ADR 0067) adds five more, held by the same administrators only:
`payout.view` (`…013`, `VIEW`, `LOW`), `payout.prepare` (`…014`, `MUTATION`, `MEDIUM`),
`payout.approve` (`…015`, `MUTATION`, `HIGH`), `member_payout_account.propose` (`…016`, `MUTATION`,
`MEDIUM`) and `member_payout_account.approve` (`…017`, `MUTATION`, `HIGH`), the last two also
requiring `member.view`. A payout is checked at its own branch and a payout account at the member's
home branch (tenant-wide or there); a batch may pay every branch, so all its acts are tenant-wide.
The proposer of an account or a batch approves it only while the tenant's switch is off, never
rejects it, and alone withdraws it. Only `member_payout_account.approve` opens a proposal in full.
**Failing or cancelling a payout reverses journals**, so accounting also asks for `journal.reverse`,
for a person other than the one whose posting it is, and for `journal.post_inter_branch` when the
payout and its settlement account are in different branches. The catalogue is now 183 codes, 182
`ACTIVE`.

`V117__receipts.sql` (#573, ADR 0067) adds four more, held by the same administrators only:
`receipt.view` (`…018`, `VIEW`, `LOW`), `receipt.record` (`…019`, `MUTATION`, `MEDIUM`, also requiring
`member.view`), `receipt.request_reversal` (`…020`, `MUTATION`, `MEDIUM`) and
`receipt.approve_reversal` (`…021`, `MUTATION`, `HIGH`). Each is checked at the branch that holds the
money, tenant-wide or there, and money held for a member is paid back under `payout.prepare`. The
person who asked for a reversal approves it only while the tenant's switch is off, and **whoever
recorded the receipt never does, whatever the switch says**: undoing it reverses journals, for which
accounting also asks `journal.reverse` and a person other than the one whose posting it is. The
catalogue is now 187 codes, 186 `ACTIVE`.

`V118__checkoff_schedules.sql` (#575, ADR 0067) adds two, held by the same administrators only:
`checkoff.view` (`…022`, `VIEW`, `LOW`) and `checkoff.prepare` (`…023`, `MUTATION`, `MEDIUM`), both
checked tenant-wide. A schedule needs no second person, because it moves no money. Its file names
members with their payroll numbers, so downloading it takes `checkoff.prepare` and is audited. The
catalogue is now 189 codes, 188 `ACTIVE`.

`V119__suspense.sql` (#577, ADR 0067) adds two, held by the same administrators only:
`suspense.resolve` (`…024`, `MUTATION`, `MEDIUM`) and `suspense.approve` (`…025`, `MUTATION`,
`HIGH`), both requiring `receipt.view` and checked at the branch of the money, tenant-wide or there.
The person who asked approves only while the tenant's switch is off, and never rejects. Money given
to a loan or an account of another branch also needs `journal.post_inter_branch`. The catalogue is
now 191 codes, 190 `ACTIVE`.

`V120__teller_approval.sql` (#578, ADR 0067) adds one, held by the same administrators only:
`teller_transaction.approve` (`…026`, `MUTATION`, `HIGH`), requiring `till.view` and checked at the
till's branch. It allows one act of cash above a teller's own limit, and the approver's own limit
has to cover it. A teller's role needs `till_session.operate`, `receipt.record` and `payout.view` at
their branch. The catalogue is now 192 codes, 191 `ACTIVE`.

`V121__reconciliation_exceptions.sql` (#579, ADR 0067) adds one, held by the same administrators
only: `reconciliation_exception.resolve` (`…027`, `MUTATION`, `HIGH`), requiring `statement.view`.
Holding it is not enough: whoever recorded, approved or imported what the exception is about, or
posted to the account since it was last reconciled, is refused while
`require_maker_checker_for_payment_exceptions` is on. The catalogue is now 193 codes, 192 `ACTIVE`.

`V126__deposit_products.sql` (#587, ADR 0068) opens the block `46000000-…` with six `TENANT`-scope
codes in module `deposits`, held by the same administrators only and checked tenant-wide, three for
each family so that one person may run BOSA and another FOSA: `bosa_product.view` (`…001`, `VIEW`,
`LOW`), `bosa_product.propose` (`…002`, `MUTATION`, `MEDIUM`), `bosa_product.approve` (`…003`,
`MUTATION`, `HIGH`), and `savings_product.view`, `.propose` and `.approve` (`…004` to `…006`, the
same), each mutation requiring its own family's view. The proposer approves their own terms only
while the tenant's switch is off, never rejects them, and alone withdraws them. The catalogue is now
202 codes, 201 `ACTIVE`.

`V127__deposit_accounts.sql` (#588) adds seven `TENANT`-scope codes for the accounts, held by the same
administrators only and checked at the account's branch: `bosa_deposit.view` (`…007`, `VIEW`, `LOW`),
`.maintain` (`…008`, `MUTATION`, `MEDIUM`) and `.approve` (`…009`, `MUTATION`, `HIGH`), the same three
`savings.*` (`…010` to `…012`), and `savings.transfer` (`…013`, `MUTATION`, `HIGH`), which moves
money between savings accounts or from one into BOSA deposits (#589), checked at the branch the money
leaves. Each mutation requires its own family's view. Opening an account needs no second
person; freezing and releasing one do, while `require_maker_checker_for_deposit_accounts` is on. The
catalogue is now 209 codes, 208 `ACTIVE`.

`V131__bosa_interest_declarations.sql` (#593) adds `bosa_interest.prepare` (`…014`, `MUTATION`,
`MEDIUM`) and `.approve` (`…015`, `MUTATION`, `HIGH`), requiring `bosa_deposit.view`, and
`V132__savings_withdrawals.sql` (#595) adds `savings.withdraw` (`…016`, `MUTATION`, `HIGH`),
requiring `savings.view` and checked at the account's branch, all held by the administrators only.
Paying the cash is the teller's own act (`till_session.operate`), within their `TELLER_PAYOUT`
limit; with none, a second person approves each one. The catalogue is now 212 codes, 211 `ACTIVE`.

`V135__unclaimed_savings.sql` (#599) adds `unclaimed_asset.manage` (`…017`, `MUTATION`, `MEDIUM`) and
`.approve` (`…018`, `MUTATION`, `HIGH`), requiring `savings.view`, checked at the account's branch and
held by the administrators only. The person who proposed the end of a case approves it only while
`require_maker_checker_for_unclaimed_assets` is off. The catalogue is now 214 codes, 213 `ACTIVE`.

`V136__deposit_refunds_and_offsets.sql` (#600) adds `bosa_deposit.offset` (`…019`) and
`savings.offset` (`…020`), both `MUTATION` and `HIGH`, requiring the family's view, checked at the
account's branch and held by the administrators only. A module that lends asks and approves in their
holder's name; the person who asked approves only while
`require_maker_checker_for_deposit_offsets` is off. Paying a returned refund again takes the
family's `approve` code. The catalogue is now 216 codes, 215 `ACTIVE`.

`V138__loan_approval_policies.sql` (#606) opens the lending block `47000000-…`, all `TENANT` scope
and held by the administrators only: `loan_policy`, `loan_insider` and `core_capital`, each with
`.view`, `.propose` (`MEDIUM`) and `.approve` (`HIGH`), all checked tenant-wide, and the codes that
the stages of a policy ask for, `loan.view`, `loan_finances.view`, `loan.appraise`,
`loan.recommend`, `loan.approve`, `loan.committee_approve`, `loan.board_approve` and
`loan.disburse`, which the stages of an application (#608), the reads of a loan (#609)
and its payout (#610) check. A society gives the committee and board codes to roles of its own.
`docs/database/lending-erd.md` ("Permissions") lists each with its risk and views. The catalogue is now 233 codes, 232 `ACTIVE`.

`V139__loan_products.sql` (#605) adds `loan_product.view` (`LOW`, `47000000-…-018`), `.propose`
(`MEDIUM`, `…019`) and `.approve` (`HIGH`, `…020`), `TENANT` scope, checked tenant-wide and held by
the administrators only. The catalogue is now 236 codes, 235 `ACTIVE`.

`V140__loan_applications.sql` (#608) adds `loan_application.capture` (`MEDIUM`,
`47000000-…-021`), requiring `loan.view` and `member.view`, `TENANT` scope, checked tenant-wide or
at the application's branch and held by the administrators only. The same issue uses `loan.view`
and `loan_finances.view` for the first time, both target-aware; whoever wrote a draft down reads its
finances and files without the second. The catalogue is now 237 codes, 236 `ACTIVE`.

`V143__loan_repayments.sql` (#611) adds `loan.offset` (`HIGH`, `47000000-…-022`), requiring
`loan.view`, `TENANT` scope, checked at the loan's branch and held by the administrators only. Whoever
asks to pay a loan from a member's deposits or shares, or approves it, also needs the code of the
account that pays. The catalogue is now 238 codes, 237 `ACTIVE`.

`V145__loan_waivers.sql` (#614) adds `loan_waiver.request` (`MEDIUM`, `47000000-…-023`) and
`loan_waiver.approve` (`HIGH`, `…024`), requiring `loan.view`, `TENANT` scope, checked at the loan's
branch and held by the administrators only. An approver also needs a `LOAN_WAIVE` authority limit
that covers the amount; without one they approve nothing. The catalogue is now 240 codes, 239
`ACTIVE`.

`V149__credit_risk_vocabulary.sql` (#623) opens the credit risk block `48000000-…` with
`credit_risk.view` (`LOW`, `…001`), `TENANT` scope, held by the administrators only. The catalogue is
now 241 codes, 240 `ACTIVE`.

`V150__guarantees.sql` (#625) adds `guarantee.view` and `guarantee.capture` (`MEDIUM`,
`48000000-…-002`, `…003`) and `guarantee.approve` (`HIGH`, `…004`), `TENANT` scope, checked at the
branch of the loan and held by the administrators only. Capture also requires `loan.view` and
`member.view`. Whoever proposed a change of guarantor may approve it unless the tenant turned
`require_maker_checker_for_guarantee_substitutions` on; whoever has an interest in the loan never
may, whatever the switch says. The catalogue is now 244 codes, 243 `ACTIVE`.

The accounting codes, why they are grouped the way they are, and what the two accounting role
bundles guarantee are documented separately in
[accounting authorization](accounting-authorization.md).

The catalogue is the authorization vocabulary and is owned by the platform — organisations cannot
invent permission codes, only compose them into roles. `FoundationSeedDataTests` asserts the exact
set, so adding a code is a deliberate, reviewed change.

Two of the roles below are seeded by migration; the other seven are created by **application code**
at organisation-provisioning time (`JooqOrganisationBranchProvisioningStore`) and appear in no
migration.

Organisation approval creates these organisation-local system roles from the catalogue (in code,
not in a migration):

- `TENANT_ADMIN`: **every `ACTIVE` permission whose `grant_scope` is `TENANT`**: the
  foundation, audit, settings and business-date codes and every accounting code, maker and checker
  alike, including the four break-glass codes `fiscal_period.reopen`, `fiscal_period.lock` (`V41`),
  `journal.post_prior_period` and `accounting_draft.cancel` (`V45`). It is **derived from the
  catalogue, not listed**: approval reads
  the `TENANT` codes from `permission` when it seeds the role, and the readiness check behind tenant
  reactivation reads them the same way, so a new `ACTIVE` tenant-scope code reaches the next
  tenant's administrator with no code edit. It holds none of the `PLATFORM`-scope codes (the
  `tenant.*` lifecycle codes, `user.activate`, `user.suspend`, `user.deactivate`,
  `tenant_setting.manage_platform`), which are evaluated only in the PLATFORM organisation and
  would be inert in a tenant, and not the `DEPRECATED` `branch.activate`. The per-resource actor
  guards (no self-approval of a user, branch, GL account, posting rule or journal) apply to an
  administrator like anyone else, and use of a break-glass code stays audited and lock-checked;
- `TENANT_AUDITOR`: read-only across the platform — `audit.view`, `business_date.view`,
  `tenant.view`, `branch.view`, `user.view`, `membership.view`, `branch_assignment.view`,
  `role.view`, `role_assignment.view`, `permission.view`, `settings.view`, the six accounting
  reads (`gl_account.view`, `fiscal_period.view`, `journal.view`, `posting_rule.view`,
  `reconciliation.view`, `accounting_report.view`), and the session codes
  `auth.select_organisation`, `auth.select_branch`, `iam.profile.read`;
- `IAM_ADMIN`: user, role, and audit administration permissions, plus `branch.view` (it assigns
  users to branches and must be able to list them);
- `BRANCH_MANAGER`: branch lifecycle, branch assignment (assign **and** `user.revoke_branch`),
  `user.view`, business-date view, and `accounting_report.view` permissions;
- `BRANCH_OPERATOR`: `business_date.view` and `branch.view`;
- `ACCOUNTING_OPERATOR`: the accounting maker bundle — prepares and submits, never approves;
- `ACCOUNTING_APPROVER`: the accounting checker bundle — approves and posts, never prepares.

`V2__platform_reference_data.sql` also creates the reserved platform organisation:

- id `00000000-0000-0000-0000-000000000000`;
- `tenant_code=PLATFORM`;
- system roles `PLATFORM_SUPER_ADMIN` and `PLATFORM_SUPPORT`.

`PLATFORM_SUPER_ADMIN` holds every `ACTIVE` code in `permission`: V2 granted every row by a
set-based `INSERT … SELECT … FROM permission`, each later catalogue migration repeated the grant for
its own codes, and `V23` re-asserts the whole set (the drift test `SeededRolesDriftTests` fails the
build when a catalogue code is not held). `PLATFORM_SUPPORT` is the read-only support role: since
`V23` it holds `audit.view`, `business_date.view`, **`auth.select_organisation` and
`iam.profile.read`** (without which it could never select the PLATFORM organisation and the two
reads were unusable) and the platform reads `tenant.view`, `branch.view`, `user.view`,
`membership.view`, `branch_assignment.view`, `role.view`, `role_assignment.view` and
`permission.view`. It holds no accounting code. These are still modelled as roles in the reserved
organisation, not as special runtime role-name checks.

`audit.view` held in the PLATFORM organisation is also the permission for the platform audit
endpoints (the platform log and any tenant's log); see
[audit logging](audit-logging.md#rest-read-endpoints-and-the-platform-permission-model).

## Seeded administrator roles (V23)

The owner's rule is that an administrator role has access to **everything in its scope**. Scope is
`permission.grant_scope` (below): the seeded tenant administrator holds every `ACTIVE` `TENANT`
code, the platform administrator every `ACTIVE` code.

- **New tenants.** `OrganisationBootstrapDefaults` lists only the non-administrator bundles;
  `TENANT_ADMIN` is the catalogue's `ACTIVE` `TENANT` codes, read when the role is seeded.
  `hasDefaultRolesAndPermissions` (the readiness check behind approval and `reactivate`) derives the
  same bundle, so the grant and the check cannot disagree.
- **Existing tenants.** `V23__seeded_admin_roles_hold_every_permission_of_their_scope.sql` brings
  every existing seeded `TENANT_ADMIN`, and the bootstrap tenant's `local-admin`, to the same set,
  and removes the ten inert `tenant.*` rows from `TENANT_ADMIN`. Without it a suspended tenant
  approved before the release could not be reactivated (the readiness check would find the derived
  bundle missing on its role). A seeded role is a `system_role` row with a seeded code; a
  tenant-customised role (`system_role = FALSE`) is never touched, and the API cannot edit a seeded
  role (`RoleManagementService.requireMutable`), so there is no tenant edit to preserve. Direct
  `membership_permission` `DENY` overrides survive.
- **The cache.** Effective permissions are cached and the migration writes the tables directly; the
  application clears the cache on every start (`EffectivePermissionCacheStartupClearer`), so the
  change takes effect on the first request of a new instance.
- **Going forward.** A migration that adds an `ACTIVE` permission must grant it to the
  administrators it belongs to. `SeededRolesDriftTests` checks the migrated database, but it
  sees only `PLATFORM_SUPER_ADMIN` and the bootstrap `local-admin`, so the migration must copy
  `V23`'s step 1a and step 2 statements for every tenant's `TENANT_ADMIN`; a tenant that misses a
  code fails closed (reactivation answers 409).
- **Authority increase.** Every tenant administrator gains the manual-journal maker and checker
  codes, `journal.reverse`, `reconciliation.resolve` and the two break-glass codes. The invariant
  is now "no **non-admin** default bundle holds a break-glass code"
  ([accounting authorization](accounting-authorization.md#break-glass-permissions)). The bootstrap
  `local.admin` and `local.checker` become full administrators of `FINAXIS-LOCAL`; see
  [production hardening](production-hardening.md).
- **Other bundles.** `IAM_ADMIN` + `branch.view`; `BRANCH_MANAGER` + `user.revoke_branch` and
  `user.view`; `BRANCH_OPERATOR` + `branch.view`; `PLATFORM_SUPPORT` as above;
  `TENANT_AUDITOR` unchanged (`accounting_report.export` stays withheld until an accounting export
  route exists, and `audit.export` is withheld by decision: see "Audit export"). Every seeded
  bundle holds a mutation only with the views `permission_view_requirement` pairs with it (ADR
  0030).

## Catalogue metadata

`V22__permission_catalogue_metadata.sql` ([ADR
0030](../adr/0030-mutation-permission-implies-view-permission.md), decisions 7 and 8) gives every
catalogue code three pieces of metadata. They are reference data, changed only by a forward
migration, and are published by `GET /api/v1/tenant/permissions` (and `/{permission_id}`) as `kind`,
`grant_scope` and `required_view_permissions`.

**`kind`** says what a code is:

- `VIEW` (23): a read, which requires nothing. The twelve foundation reads (`tenant.view`,
  `branch.view`, `user.view`, `membership.view`, `branch_assignment.view`, `role.view`,
  `role_assignment.view`, `permission.view`, `settings.view`, `business_date.view`, `audit.view`
  and `iam.profile.read`) and the six accounting views.
- `CONTEXT` (3): `auth.select_organisation`, `auth.select_branch` and
  `tenant_setting.manage_platform`. They gate the caller's own session context, or a platform-only
  setting that is read and written with the same code in the PLATFORM organisation (so no role
  could also hold the tenant `settings.view`). They require nothing and are not views.
- `MUTATION` (77): everything else. Each requires the view of the resource it writes and returns.

The two `regulatory_pack` mutations (`V59`) require `regulatory_pack.view`, the one view they imply.
`tenant_data_key.rotate` (`V61`) requires `tenant_data_key.view`, the one view it implies.

**`grant_scope`** says where a code is evaluated:

- `PLATFORM` (20): only ever evaluated in the PLATFORM organisation, so a tenant role holding it
  gains nothing. They are the ten `tenant.*` lifecycle codes other than `tenant.view` (`create`,
  `update_draft`, `submit_for_approval`, `approve`, `reject`, `activate`, `suspend`, `reactivate`,
  `deprovision`, `bootstrap_retry`), `user.activate`, `user.suspend`, `user.deactivate`,
  `user.update`, `tenant_setting.manage_platform`, and the three `regulatory_pack.*` codes
  `regulatory_pack.view`, `regulatory_pack.propose` and `regulatory_pack.approve` (`V59`), and the
  two `tenant_data_key` codes `tenant_data_key.view` and `tenant_data_key.rotate` (`V61`).
- `TENANT` (83): evaluated in a tenant organisation. Some of them are **also** evaluated in the
  PLATFORM organisation (at least `tenant.view`, `branch.view`, `user.view`, `membership.view`,
  `branch_assignment.view`, `role.view`, `role_assignment.view`, `permission.view`, `audit.view`,
  `business_date.view`, `branch.create`, `branch.approve`, `branch.activate` and `user.approve`),
  so `TENANT` means "may be granted in a tenant", not "only there".

Two values cannot say which `TENANT` codes are also evaluated in PLATFORM. A future non-super
platform administrator therefore cannot be derived as "the `PLATFORM` codes" alone: it would hold
the `tenant.*` and `user.*` mutations without `tenant.view` and `user.view`, which ADR 0030
forbids. Deriving it needs its own decision, and probably its own metadata.

The platform administrator holds every code. The seeded tenant administrator is derived from this
column ("an admin holds every code of its scope", see "Seeded administrator roles"); `V22` itself
touched no role, and `V23` applied the rule.

**`permission_view_requirement`** pairs a `MUTATION` with each view it requires: 69 rows for the 67
mutations, because `user.invite` and `accounting_draft.cancel` each need two. A role or a caller
that holds the mutation must also hold these views (ADR 0030). The runtime enforces it for every
mutation ("Mutation-time check" below); role composition enforces it for custom roles (see "Role
composition"); the catalogue test enforces it for the seeded roles.

| Mutation | Required views |
| --- | --- |
| `tenant.create`, `update_draft`, `submit_for_approval`, `approve`, `reject`, `activate`, `suspend`, `reactivate`, `deprovision`, `bootstrap_retry` | `tenant.view` |
| `branch.create`, `update`, `approve`, `activate` (deprecated), `suspend`, `reactivate`, `close` | `branch.view` |
| `user.invite` | `membership.view` **and** `user.view` |
| `user.approve`, `membership.suspend`, `membership.reactivate`, `membership.revoke`, `membership.update` | `membership.view` |
| `user.activate`, `user.suspend`, `user.deactivate`, `user.update`, `user.assign_self` | `user.view` |
| `user.assign_branch`, `user.revoke_branch` | `branch_assignment.view` |
| `user.assign_role`, `user.revoke_role` | `role_assignment.view` |
| `role.create`, `update`, `activate`, `deactivate`, `archive`, `assign_permission`, `remove_permission` | `role.view` |
| `audit.export` | `audit.view` |
| `settings.update` | `settings.view` |
| `business_date.advance`, `reopen`, `cob.start`, `cob.complete` | `business_date.view` |
| `gl_account.create`, `update`, `submit`, `approve`, `deactivate` | `gl_account.view` |
| `fiscal_period.open`, `close`, `reopen`, `lock` | `fiscal_period.view` |
| `journal.create_manual`, `submit`, `approve`, `reverse`, `post_prior_period` | `journal.view` |
| `posting_rule.create`, `update`, `submit`, `approve` | `posting_rule.view` |
| `reconciliation.run`, `resolve` | `reconciliation.view` |
| `accounting_report.export` | `accounting_report.view` |
| `accounting_draft.cancel` | `gl_account.view` **and** `journal.view` |

Two choices keep the seeded bundles compliant: `user.assign_branch`, `user.revoke_branch` and the
role-composition codes need only their own resource's view (not also `branch.view`,
`membership.view` or `permission.view`), and `journal.create_manual`, `posting_rule.create` and
`posting_rule.update` need only their own view (not also `gl_account.view`).

**Rules a new permission migration must follow.** `kind` and `grant_scope` are `NOT NULL`, so a
migration that inserts a permission without them fails to apply. It must also insert the
`permission_view_requirement` rows of a `MUTATION` in the same file. A kind cannot be a `CHECK`
across two tables and no trigger is allowed (ADR 0024), so `PermissionCatalogueMetadataTests` is the
enforcement: it fails for a `MUTATION` with no requirement, a `VIEW` or `CONTEXT` code with one, a
required code that is not a `VIEW`, and an `ACTIVE` mutation that requires a view that is not
`ACTIVE` (runtime honours only `ACTIVE` codes). A `DEPRECATED` mutation such as `branch.activate`
may still name an `ACTIVE` view. The same test is also **strict** about seeded roles: it fails if
the platform roles, the bootstrap `local-admin` role or any default bundle built in code hold a
mutation without its views (today none does). Role composition (below) refuses to build such a
role, and a custom role that already holds one is not repaired by a migration: its holder is
refused at mutation time with a named 403 until the role gains the view ("Mutation-time check").

## Role composition

A role is composed only by `POST /tenant/roles/{role_id}/permissions` (`assign-permission`) and
`DELETE /tenant/roles/{role_id}/permissions/{role_permission_id}` (`remove-permission`); the role
create and update routes carry no permission codes and seeded roles are immutable. Those two
operations enforce [ADR 0030](../adr/0030-mutation-permission-implies-view-permission.md) point 2,
reading the pairings from `permission_view_requirement` and counting only `ACTIVE` codes, as
runtime resolution does:

- **Assign** a mutation whose required views the role does not hold answers **400
  `validation_failed`** before anything is written. The `detail` lists **every** missing view and
  the code that needs it, for example `Missing view permissions: membership.view (required by
  user.invite); user.view (required by user.invite).` A view held but not `ACTIVE` counts as
  missing. Assigning a view, or a code that needs no view, never fails. Re-assigning a mutation
  the role already holds is an idempotent no-op; assigning one that is not `ACTIVE` (it grants
  nothing) is written without the check. Neither is refused. Making such a mutation `ACTIVE`
  later (a migration or hand SQL) can leave a role holding it without its views, so run both
  gap reports after any change that makes a mutation `ACTIVE`.
- **Remove** a view that another **held** `ACTIVE` mutation needs answers
  **400 `validation_failed`** naming the dependants (`Permission branch.view is required by
  held permissions: branch.close, branch.suspend.`). Removing a mutation or a context code never
  fails.
- Only the code being assigned is checked, never the rest of the role, so a legacy violating role
  is repaired one code at a time (add the missing view, then the next).
- **Both operations lock the role row first** (`SELECT ... FOR NO KEY UPDATE` through
  `IamAdministrationPersistence.lockRole`) and read the held set afterwards. Two concurrent
  compositions of one role therefore run one after the other and the second validates against what
  the first committed; without the lock one request removing `branch.view` and one adding
  `branch.suspend` could each pass against its own snapshot and commit a violating role. The lock
  does not block the foreign-key inserts of role assignments.

**Reporting, not backfilling.** There is no migration that repairs existing roles. Role list
(`GET /tenant/roles`) and role detail (`GET /tenant/roles/{role_id}`) carry
**`missing_view_permissions`**: the sorted flat list of view codes the role's held `ACTIVE`
mutations need and the role lacks (`[]` when it complies). It is computed for the roles on the page
only, by one query per page, so pagination and totals are unaffected. Activating a legacy violating
role stays allowed; the report is the signal.

**Memberships and platform roles: the operator query.** A membership's effective set is its
`ACTIVE` role grants plus its direct `ALLOW` overrides minus its direct `DENY` overrides, so a
direct `ALLOW` of a mutation without its view, or a `DENY` of a view a held mutation needs, violates
the rule though every role the membership holds complies, and no API field reports it. Platform
roles have no listing API at all. Both are covered by the documented, tested operator SQL in
[the permission view-gap report](../operations/permission-view-gap-report.md)
(`docs/operations/sql/permission-view-gap-roles.sql` and `permission-view-gap-memberships.sql`).

## Mutation-time check: a mutation implies its view

[ADR 0030](../adr/0030-mutation-permission-implies-view-permission.md), decision 4. A route that
mutates names its mutation code; the catalogue (`permission_view_requirement`, see "Catalogue
metadata") says which view codes that mutation implies. **Every check the application makes
through the `PermissionGuard` adapters requires the mutation code and every view code paired with
it, at the same scope**: the tenant, the target branch, or the PLATFORM organisation.

- **Central.** `LifecyclePermissionGuardAdapter` and `AccountingPermissionGuardAdapter` call
  `AuthorizationService.requirePermissionWithViews` (and the target-branch and break-glass
  variants), which reads the pairing through the `PermissionViewRequirementQueries` port. No call
  site types a view, and none can forget it. Accounting has no inbound web adapter yet, but it
  adopts the check now, so the first accounting route inherits it. A view or context code has no
  pairing and is checked alone, exactly as before. The system actor stays exempt, except at the
  break-glass check, which never exempts it.
- **Same scope, same memo.** At a target branch the mutation code and each view are asked of the
  branch's effective set (a tenant-wide grant or a grant on that branch) through the same
  per-request `RequestPermissionCache` entry the gated branch read-back decides from, so the
  pre-check and the read-back are one procedure over one piece of data and the read-back cannot
  disagree with the pre-check or be refused for want of a grant. The pairing is read once per
  request. It can fail only if the organisation stops being `ACTIVE` between the two (a concurrent
  committed suspension): the request rolls back with a named 403 and a retry fails cleanly at the
  pre-check.
- **A named 403.** The refusal is `MissingPermissionException`, a `ForbiddenOperationException`:
  `403 application/problem+json`, `code` still `forbidden`, and a `detail` that names the first
  missing code, the mutation code first and then each view in code order: `Missing permission:
  branch.view.` Every refusal the guard adapters make now names the code it needs, reads included.
  Codes are public vocabulary (the catalogue, OpenAPI and `GET /auth/me` already list them) and the
  check precedes any existence lookup on the routes listed under "Order", so naming adds no
  oracle. A resource-level
  `AccessDeniedException` that carries a resource reference, and `@PreAuthorize` denials, stay
  generic. The view is **not** added to a route's `@PreAuthorize`: that would be an unnamed
  duplicate of the application check and the wrong scope for a branch-scoped caller.
- **Order.** Body validation (400), `@PreAuthorize` (403), then in the service the mutation and
  view check (403, named), the platform-organisation 404 or 409, resource existence (404), the
  ADR 0028 window (409), state (409), the mutation, the gated read-back. The platform tenant
  routes (`PlatformTenantController`) follow it in `OrganisationProvisioningService`: the
  controller checks nothing, each command carries the acting `actorId`, and the response is the
  gated tenant detail (platform `tenant.view`), which carries the initial-administrator bootstrap
  status, so no web adapter reads the bootstrap store. A refused request writes
  nothing: no state change, transition log, audit success row, outbox row or idempotency row (the
  refusal precedes every write and the idempotent transaction rolls back). Replay is unchanged: an
  idempotent replay returns the stored response of the caller's own completed write after
  `@PreAuthorize` only. Role-permission remove, branch-assignment revoke and role-assignment
  revoke follow the same order since ADR 0030 rollout step 6c: role-permission remove names the
  role it works on, so its mutation and view check is the first thing the service does, before the
  role or the grant is read (a caller without `role.view` is refused with `Missing permission:
  role.view.`, not by an unnamed read and not with a 404). The two revoke routes name only an
  assignment id, so see "Assignment revoke: the authorised combined lookup" below. Tenant settings
  resolve the setting key (400) and the organisation state (409) before the permission check. The
  refusal of a target-aware read stays unnamed everywhere.
- **Memberships and invitations authorise in the service.** `UserProvisioningService` makes
  the check itself, inside the mutation transaction and first: `user.invite` (with
  `membership.view` and `user.view`) for `inviteUser`, `user.approve` with `membership.view` for
  `approveUser` (in the tenant, or in the platform organisation for the platform checker, which
  then refuses the platform organisation as a tenant with a 404), and `membership.suspend`,
  `membership.reactivate` and `membership.revoke`, each with `membership.view`. The web adapters
  carry only the coarse `@PreAuthorize` gate (its 403 stays generic and unnamed, like every
  `@PreAuthorize` denial: its message holds the request's resource ids, not a permission code to
  name) and read the result back through the
  gated membership query at the scope the mutation was checked at: `membership.view` in the tenant
  for the tenant routes, `membership.view` in the platform organisation for the platform checker
  route, bound to the path tenant (another tenant's id is a 404). Two system entry points,
  `inviteAsSystem` and `approveAsSystem`, serve only the initial-administrator bootstrap, whose
  actors hold no tenant permission yet; they keep the maker-checker exclusions.
- **Assignment revoke: the authorised combined lookup.** Branch-assignment revoke and
  role-assignment revoke take only `assignment_id`, and the target-scoped check needs the target
  branch (or the scope type) that only the assignment row holds. The service therefore resolves it
  through an internal lookup that is never returned to the caller. First it asks
  `PermissionGuard.mutationBranchVisibility` for the branches where the caller holds the mutation
  and every view paired with it (a tenant-wide grant means all of them), read from grants alone and
  memoised per request; a code held nowhere is a named 403. Then it reads the row. A tenant-wide
  caller gets 404 for an unknown id. Any other caller gets the **same 403** (`Missing permission:
  <mutation code>.`: same status and body, apart from the per-request `request_id` and the
  `instance` path the caller itself requested) for an unknown id, for an assignment on a branch it
  may not act on and, for a role assignment, for a tenant-scope row, so the lookup is not an
  existence oracle and no unrestricted existence read is restored. A caller with no grant at all
  gets the named 403 of the first code it lacks, whatever id it asks for. The refusal names the
  **mutation** code whenever the row's branch lies outside the intersection of the mutation's and
  the views' branches, even to a caller who holds the mutation (for example `user.revoke_branch` at
  A and `branch_assignment.view` only at B: its own row at A is refused with `Missing permission:
  user.revoke_branch.`, as an unknown id is, and reveals nothing). A view is named only when it is
  held nowhere at all. Because the lookup resolves the same visibility the gated read-back asks for,
  the read-back cannot be refused by a grant revoked in between (the branch assignment assign route
  primes the same memo for the same reason).
- **Platform user lifecycle authorises in the service.** `UserProvisioningService.suspendUser`,
  `reactivateUser` and `deactivateUser` check `user.suspend`, `user.activate` or `user.deactivate`
  with `user.view` in the platform organisation, inside the mutation transaction and before the
  user is looked up, so an unknown id answers a caller without them with the named 403, never a
  404. The controller keeps only the coarse `@PreAuthorize` gate and reads the result back through
  the gated `IamQueryService.getGlobalUser` (`user.view` in the platform organisation; it needs no
  platform membership, as these routes act on any user account), so the response status is the
  stored one.
- **Tenant branch routes authorise in the service.** `BranchProvisioningService` checks
  `branch.create` for create draft (tenant-wide: no branch exists yet) and, at the target branch,
  `branch.create` for submit, `branch.approve`, `branch.suspend`, `branch.reactivate` and
  `branch.close`, before anything else, so `BranchController` carries only the coarse
  `@PreAuthorize` gate and the gated read-back: it no longer repeats the same check (same code,
  same scope) before delegating.
- **The build enforces it** (ADR 0030, decision 6). `PermissionFreeReadRuleTests` (rules in
  `ReadGateRules`) fails the build when: a method named `get...AfterAuthorizedMutation` exists; a
  web adapter calls or references a query-service method (a `..application.query..` or
  `..application.reporting..` `*Service`, or a `*QueryService`) that is not marked `@GatedRead`
  (the marker, in `common.application`, sits on `FoundationQueryService`, `IamQueryService`,
  `LifecycleIamReadService` and its adapter, `AuditQueryService`, the accounting
  `LedgerReportingService` and `FinancialStatementService` reads, and the business-date reads); a
  GET handler (`@GetMapping`, or a GET `@RequestMapping`) calls any application-package service or
  bean through an unmarked method that is not on the commented allowlist
  (`UserProfileService.profile` and `AuthSelectionService.available*`; the per-key
  `TenantSettingsService` reads are marked, and authorise per key before reading the stored row);
  a marked lifecycle or IAM query method does not take the caller; a marked method does not ask a
  `*PermissionGuard` (or a marked delegate) before its first store call, in line order; an
  implementation of a marked method drops the marker (erased parameter types are compared; Kotlin
  `by` delegation fails closed, since it forces explicit overrides); a web adapter depends on a
  platform type outside the web layer that is neither a `*Service` that depends on a
  `*PermissionGuard` or declares a marked method, nor a plain value, nor on the commented
  allowlist of six (a store, a reader class, a `@Component`, a `@Bean`-built engine, a resolver or
  a port of any name, in a domain package too, is refused), names `SystemActor`, builds or copies
  a `TenantCaller`/`PlatformCaller` itself, or depends on the bootstrap service; or any class but
  the initial-administrator bootstrap calls or references `inviteAsSystem`/`approveAsSystem`
  (`inviteAsSystem` also requires `SystemActor.ID` as the inviter; `approveAsSystem` cannot, its
  approver is the platform user who approved the tenant). Each rule is proved against a violating
  fixture class. What it does not cover: the marker check is structural (a guard comes first, not
  that it runs on every path, which the named-403 integration tests cover), a bean registered
  without a stereotype or a `@Bean` method is not seen, and a non-GET handler's reads outside a
  query service rely on the mutation service's own check. A new read must carry the marker and
  authorise its caller, or no controller can call it. Finding: `UserProfileService.profile` makes
  no application-layer check; `GET /api/v1/auth/me` is gated only by `@PreAuthorize` and serves
  the authenticated principal's own profile and, in `permission_scopes`, its own grants by scope.
- **A direct `DENY` of a view** removes it from the resolved set, so the operator who holds a
  mutation and a `DENY` of its view cannot mutate either, by design.
- **Hand SQL on the catalogue fails open.** The pairing is reference data changed only by forward
  migration. An `ACTIVE` mutation with no `permission_view_requirement` row, because someone
  deleted or reclassified it by hand, is checked alone: the rule is silently off for that code.
  `PermissionCatalogueMetadataTests` guards the migrated database (every mutation paired with an
  `ACTIVE` view), so run it, and the operator view-gap queries, after any hand SQL on the
  catalogue. The accepted cost of keeping the rule in data (ADR 0030).

**Lock-out implications.** A custom role (or a direct override, or a platform checker role) that
holds a mutation code without its view cannot mutate: the check refuses it. What the
caller gets is a clean `403` naming the missing view and no change, never a mutation that rolls
back after the fact. Repair the role by adding the view (`assign-permission`), after listing the
violators with the operator report shipped with the role-composition change. The seeded roles
already comply (`V22`, `V23` and the drift tests), `PLATFORM_SUPER_ADMIN` holds every code, and
the bootstrap `local-admin` holds every tenant code.

## Role administration

`RoleManagementService` exposes application commands to:

- create, update, activate, deactivate and archive tenant roles;
- assign and remove catalogue permissions on roles;
- assign and revoke roles for users at `TENANT` or `BRANCH` scope.

Implemented guards include:

- role code must be unique per organisation;
- system roles cannot be modified, deactivated or archived;
- role status is a finite state machine (`ACTIVATE`, `DEACTIVATE`, `ARCHIVE`, `ARCHIVE_DISABLED`,
  one `role_transition_log` row each), and `ARCHIVED` is terminal (see "Role archive");
- role lookup is always by selected organisation and role id;
- permission assignment requires a known catalogue permission code;
- role assignment requires an active organisation and a non-revoked membership;
- branch-scoped role assignment requires an active branch assignment for that branch;
- tenant-scoped role assignment must not carry a branch id.

### Role archive

`POST /api/v1/tenant/roles/{role_id}/archive` (permission `role.archive`, a `HIGH` tenant-scope
mutation that requires `role.view`; ADR 0035, #297) archives a role, a terminal state. It is held
by `PLATFORM_SUPER_ADMIN`, every tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin`
(`V33`), and by no other role. Rules:

- Allowed from `ACTIVE` or `DISABLED`. No edge leaves `ARCHIVED`.
- Refused with `409` naming the count while the role has any `ACTIVE` assignment, and for a system
  role. Assignments are never revoked on the caller's behalf.
- An archived role is not edited (permissions, name, description), not assigned and not invited
  to, is hidden from the default role list and listed by `status=ARCHIVED`, and **keeps its
  code**: `uq_role_organisation_code` ignores status, so the code cannot be reused.
- **Invariant: no `ACTIVE` assignment points at an `ARCHIVED` role.** It holds because the archive,
  `assignRoleToUser` and the invitation's role check all take the role's row lock (`FOR NO KEY
  UPDATE`) before they read the status or count assignments; the foreign key alone does not
  serialise them. A new path that creates a `user_role_assignment` must take it too.
- The audit row is the FSM row (ADR 0031): action `role.archive` for both source states, with the
  source state in `from`.

Role and role-assignment mutations write audit events. Role permission changes and user-role
assignment changes evict affected effective-permission cache entries and publish administration
events for assignment/revocation.

## Tenant global search

`GET /api/v1/tenant/search?q=` (#167, [ADR 0039](../adr/0039-global-search-and-audit-export.md))
introduces **no permission code and no migration**. It is a fan-out over four existing gated
queries, each asking its own guard before its first store call, so the search holds no copy of any
rule:

| Type          | Code              | Scope rule (unchanged)                                                    |
|---------------|-------------------|---------------------------------------------------------------------------|
| `users`       | `user.view`       | tenant-wide                                                               |
| `branches`    | `branch.view`     | target-aware: tenant-wide grant or the ACTIVE branches carrying a grant   |
| `roles`       | `role.view`       | tenant-wide; the default list hides `ARCHIVED` roles (ADR 0035)           |
| `memberships` | `membership.view` | tenant-wide                                                               |

- **Omitted, not empty.** The search service (`GlobalSearchQueryService`, `@GatedRead`, taking the
  caller) treats a `ForbiddenOperationException` from a type's query as "omit this type": the base
  class, because a branch-scoped caller who holds `branch.view` nowhere gets the unnamed one from
  `BranchVisibility.Branches.requireListRestriction`, not a `MissingPermissionException`. The catch
  wraps the delegate call only; any other exception propagates. A refusal that is swallowed writes
  no `api.access_denied` row, because that row is written where the `403` is answered.
- **All refused: the named 403.** When none of the four may be viewed, the first refusal in the
  fixed order users, branches, roles, memberships is rethrown, which is always `Missing permission:
  user.view.`, and is audited as any refusal is.
- **`q` first.** A malformed `q` is a `400` before any type is asked, so it is a `400` even for a
  caller who may view nothing: the bounds carry no tenant data. The text is escaped (`\`, `%`, `_`)
  before it reaches the per-resource `ILIKE`, which is why the search matches `%` literally while
  those filters still treat it as a wildcard.
- **No new gate.** The route has no `@PreAuthorize` and no `ReadGateRules` allowlist entry: the
  controller's one GET handler calls a `@GatedRead` method. `iam` depends on `lifecycle::query` for
  branches; the reverse dependency does not exist.

## Audit export

`GET /api/v1/tenant/audit-events/export` (#167, [ADR
0039](../adr/0039-global-search-and-audit-export.md)) is gated by one new code, `audit.export`,
added by `V34__audit_export_permission.sql`: a `HIGH` `MUTATION` of `TENANT` scope that requires
`audit.view`, id `40000000-0000-0000-0000-000000000068`. Reusing `audit.view` was rejected because
every read-only viewer could then bulk-extract the log.

- **Who holds it.** `PLATFORM_SUPER_ADMIN`, every tenant's seeded `TENANT_ADMIN` and the bootstrap
  `local-admin`, by `V23`'s rule (the migration copies its steps 1a and 2, and a new tenant's
  administrator derives it from the catalogue with no code edit). **Nobody else:** `TENANT_AUDITOR`
  keeps `audit.view` and cannot export until a tenant administrator grants `audit.export` to a
  custom role or a membership; no non-admin default bundle names it
  (`SeededRolesDriftTests`, `AuditExportPermissionMigrationTests`).
- **Enforcement.** `AuditPermissionGuardAdapter` now calls `requirePermissionWithViews`, so the
  check asks `audit.export` and then `audit.view` and a refusal is `403` `forbidden`, `Missing
  permission: <first missing code>.`. For `audit.view` itself, a view that pairs with nothing, the
  check is the one code it always was, so the search, the by-id read and the platform reads are
  unchanged. The export method of `AuditQueryService` is `@GatedRead` and asks the guard before its
  first store call.
- **No coarse gate.** The route has no `@PreAuthorize`, so the named `403` is the service's, and the
  OpenAPI `403` text, which is derived from `@PreAuthorize` on other routes, is written by hand and
  names `audit.export` and `audit.view`.
- **Order.** Permission (`403`) first; then the filter and window (`400`, `occurred_from` required,
  at most 31 days); then the bounded count (`400 audit.export_too_large` above 10,000 rows). A
  caller who may not export gets the `403` even for a request that is also invalid, and nothing
  is counted or read for it. The refusal writes the usual `api.access_denied` row and no
  `audit.export` row.
- **Audit.** One `audit.export` row per request that passed the check, about the request and never
  its contents; `q` and `actor_subject` are stored as `[redacted]` in it. See
  [audit logging](../architecture/audit-logging.md#audit-export-167).

## Effective permissions

Effective permissions are resolved for one active membership and optional selected branch:

1. If the membership is not `ACTIVE`, the result is empty.
2. Active tenant-scoped role grants apply for the membership.
3. Active branch-scoped role grants apply only when that exact branch is selected.
4. Direct membership permission effects are applied.
5. Direct `DENY` effects remove codes from the final allowed set.
6. The built-in codes `auth.select_organisation`, `auth.select_branch` and `iam.profile.read` are
   added, whatever the roles and overrides say, so every active member can sign in.

A direct `DENY` of a built-in code therefore has no effect, and neither has taking one out of a
role. The code's status in the permission catalogue does not matter either: setting a built-in code
to `DISABLED` or `DEPRECATED` does not take it from an active member. **To keep a person out of an
organisation, suspend or revoke their membership**
([ADR 0065](../adr/0065-built-in-sign-in-permissions.md)). The codes are `BuiltInPermissions.CODES`.

The schema supports direct membership overrides in `membership_permission` with `ALLOW` and
`DENY`. The resolver returns permission codes only.

### Where a grant applies: `permission_scopes` on `/auth/me`

The resolved set is codes only and is narrowed to the selected branch, so a client cannot tell
from it which branch a branch-scope grant belongs to. `GET /api/v1/auth/me` therefore also returns
`permission_scopes: [{code, scope, branch_ids?}]` (issue #175), built by
`UserProfileService` from `PermissionResolutionQueries.grantsByScope` and the direct overrides:

- A tenant-scope role grant reports `TENANT`; a branch-scope grant reports `BRANCH` with the
  branches it applies to, counted only while the branch is `ACTIVE` (the #242 rule, in the same
  joins as `branchIdsGranting`). A code held both ways is reported once, as `TENANT`.
- A direct `ALLOW` is tenant-wide and reports `TENANT`; a direct `DENY` removes the code from the
  list, as it does from the resolved set. A membership that is not `ACTIVE` reports none.
- The three built-in codes always report `TENANT` for an `ACTIVE` membership, and a `DENY` does not
  remove them.
- It spans every `ACTIVE` branch rather than only the selected one, so it is **read fresh** and
  never stored under the resolver's `(membershipId, branchId)` cache key: a revocation or a
  branch suspension shows on the next request, with no eviction.
- It adds no authority and no check: it discloses only the caller's own grants. `/auth/me` stays
  the endpoint with no application-layer permission check (gated by `iam.profile.read`), and
  nothing authorises from this list.

### Target-aware reads of branch resources

The set above is resolved for the *selected* branch, which is the right scope for what a caller
does. Reads of branch resources are instead authorised **at the branch they concern** (ADR 0030,
decision 5): `branch.view` for `GET /branches` and `GET /branches/{id}`, `branch_assignment.view`
for the assignment reads, and `role_assignment.view` for role-assignment rows with
`scope_type = BRANCH` (`TENANT`-scope rows need the tenant-wide view). The rule is **a tenant-wide
grant OR a grant on that branch**.

`PermissionGuard.branchVisibility(actor, organisation, viewCode)` answers it as a
`BranchVisibility`:

- `AllBranches` when the code is in the tenant-wide effective set (a tenant-scope role or a direct
  `ALLOW`);
- otherwise `Branches(ids)`, the **ACTIVE** branches carrying an ACTIVE branch-scope role
  assignment to an ACTIVE role granting an ACTIVE catalogue code
  (`PermissionResolutionQueries.branchIdsGranting`), empty when there is none;
- empty as well for an inactive organisation or membership and for a direct `DENY` of the code,
  exactly as the effective set is.

**A branch-scope grant counts only while its branch is `ACTIVE`** (issue #242). A branch in any
other state (`DRAFT`, `PENDING_APPROVAL`, `SUSPENDED`, `CLOSED`, `ARCHIVED`) is visible only
through a tenant-wide grant, so an administrator still finds, inspects and reactivates a suspended
branch, while a holder of a role scoped to it no longer sees it: it is absent from `GET /branches`
and the assignment lists, and `GET /branches/{id}`, an explicit `branch_id` filter and the
assignment reads by id on it are `403`, exactly as for a branch the caller holds nothing on (never
`404`). It is visible again once reactivated. No branch state needs a scoped exception. A
branch-scope role needs an ACTIVE branch assignment, which can only be created on an `ACTIVE`
branch, and a branch never returns to `DRAFT` or `PENDING_APPROVAL`, so no scoped grant can exist
on a `DRAFT` or `PENDING_APPROVAL` branch (its maker reaches it through the tenant-wide
`branch.create` it needed to create it). A scoped grant **can** exist on a `SUSPENDED` or `CLOSED`
branch: one made while the branch was `ACTIVE` outlives its suspension or closure (branch
suspension revokes no assignment), and a tenant-wide holder can still assign a branch-scope role
there afterwards, since the role-assignment route checks the user's branch assignment and not the
branch status. That is exactly the grant this rule makes inert. The rule lives in one place, the
`branchIdsGranting` query, and the **target-branch check** (`requireBranchPermission`, the check
every branch mutation and `GET /branches/{id}` make) is that same visibility asked about one branch.
Because a mutation implies its view at the same branch (ADR 0030, decision 4), a branch-scoped
holder may neither read nor act on a branch that is not `ACTIVE` (reactivate, close, update, revoke
an assignment on it); a tenant-wide holder is unaffected. A branch-scoped holder that suspends or
closes its `ACTIVE` branch still reads it back, because the read-back decides from the answer the
pre-check memoised.
The per-selected-branch effective set (`rolePermissionCodes`, cached in Redis) does not apply the
rule: a selected branch must already be `ACTIVE` on every request.

A by-id read is `404` for an unknown id to an `AllBranches` holder, and `403` to a branch-scoped
holder for an unknown id and for another branch alike, so there is no existence oracle. A list
restricts the store query to the visible ids (`restrictToBranchIds`), so pages and totals stay
exact; an explicit `branch_id` outside the set is `403`, and no grant is `403`. With no explicit
`branch_id`, the branch-assignment list defaults to the selected branch when the caller may view
it (the same rule for a tenant-wide and a branch-scoped holder), else to every viewable branch.
`visibility` is memoised per request in `RequestPermissionCache`, so the pre-check and the
read-back of one request cannot disagree. `PermissionGuard.mutationBranchVisibility` is the same
projection for a mutation code and every view paired with it, intersected: the branches where a
target-branch mutation check passes (used by the assignment revoke lookup below). These read
endpoints carry **no** `@PreAuthorize` coarse gate, since it would evaluate the selected branch's
authority set and refuse a caller pinned to A whose only grant is scoped to B; the application
layer is their only authorisation and a route is never open (authentication is still required,
and a caller with no grant gets `403`). Mutation routes keep their coarse gates. See
[Active Organisation Context](active-organisation-context.md).

```mermaid
flowchart LR
    U[User account] --> M[Organisation membership]
    M --> B[Branch assignment]
    M --> RA[User role assignment]
    B --> RA
    RA --> R[Role]
    R --> RP[Role permission]
    RP --> P[Permission code]
    M --> MP[Direct allow or deny]
    MP --> P
```

## Branch update

`PATCH /branches/{branch_id}` requires **`branch.update`** (risk `HIGH`, module `branch`), not
`branch.create`. An edit to a `DRAFT` branch is the maker's own correction, but the same route also
edits an `ACTIVE` branch, which has already been approved, and with `branch.create` a custom
maker-only role could change a live branch with no checker anywhere in the path. A separate code
lets an owner withhold live edits from makers and grant them on purpose. The one person who may
create or submit a draft and the one who approves it are still different people (`branch.approve`
still cannot be exercised by the creator); `branch.update` adds no approval, it
only separates who may amend. As with the lifecycle routes it is evaluated at the **target
branch**, not the selected one (#154), by `BranchProvisioningService.update` rather than only at
the controller, and a missing or foreign branch is `404` only after that check passes, so a caller
without `branch.update` gets `403` for a real branch and an unknown id alike.

`V19__branch_update_permission.sql` seeds the code and **copies the grant**: every role (and every
direct membership override, `ALLOW` or `DENY` alike) that held `branch.create` on the day it ran
also holds `branch.update`, so nobody who could `PATCH` before loses the ability, and a role
without `branch.create` receives nothing. After that the two codes are independent. To take `PATCH`
away from a role, revoke `branch.update`; revoking `branch.create` no longer does. For organisations
approved from then on, `TENANT_ADMIN` and `BRANCH_MANAGER` (the roles that already carry
`branch.create`) are seeded with `branch.update`; `TENANT_AUDITOR`, `IAM_ADMIN` and
`BRANCH_OPERATOR` are not. The platform-operator routes never offered `PATCH`.

## Branch approval

Approving a `PENDING_APPROVAL` branch requires **`branch.approve`** (risk `HIGH`, module
`branch`): `POST /branches/{branch_id}/activate`, the platform checker route
`POST /platform/tenants/{tenant_id}/branches/{branch_id}/activate`, and the checker's half of
`/return`. It is checked at the controller (coarse gate) and again in
`BranchProvisioningService` against the target branch, or against the platform organisation on
the platform route. Reactivating a `SUSPENDED` branch keeps `branch.reactivate`, suspending
`branch.suspend`, closing `branch.close`, and a maker's withdrawal `branch.create`. The ADR 0028
platform-checker window and the creator/submitter rules are unchanged, and so are the audit
actions (`branch.activate`, `branch.activate_as_platform_checker`), which name what happened,
not a permission.

Until #208 the code seeded for this, `branch.approve`, was checked nowhere and `branch.activate`
did the work. The rule is that approval needs an explicit permission and a replaced permission
is deprecated, so `V21__branch_approve_permission.sql` marks **`branch.activate` `DEPRECATED`**.
Runtime resolution honours only `ACTIVE` permissions, so a deprecated code that is still held
confers nothing, and no route checks it (`BranchApprovePermissionMigrationTests` scans the
source to keep it so). The migration **rebuilds approval authority from `branch.activate`**.
Because nothing ever checked `branch.approve`, every `branch.approve` role grant and membership
override that already existed (`ALLOW` or `DENY`) conferred nothing; while `branch.activate` is
`ACTIVE`, those with no `branch.activate` counterpart are **discarded**, and then every role
(system roles of existing tenants included) and every direct membership override, `ALLOW` or
`DENY` alike, that held `branch.activate` is given the same on `branch.approve`. Afterwards a
role holds `branch.approve` if and only if it held `branch.activate`, and a membership override
on one matches the other, so every principal's effective approval ability is the same before and
after: nobody who could approve loses it, and nobody who could not gains it (a custom role that
an admin built around the dead `branch.approve`, or a lone `branch.approve` `DENY`, no longer
matters; such an admin must re-grant approval knowingly with `role.assign_permission`). A
`DISABLED` source disables `branch.approve` and discards nothing. A `DEPRECATED` source with
`branch.approve` `ACTIVE` **raises whatever the rows say**: the previous runtime authorized
nobody through a deprecated code, matching rows cannot prove V21 completed earlier, and accepting
them would open approval to every `branch.approve` holder at once. The message tells the operator
to disable `branch.approve` by hand if approval must stay shut, or to re-activate `branch.activate`
and run again, and never to re-run V21 by hand where it already completed. While it rebuilds, V21
takes `LOCK TABLE role_permission, membership_permission IN SHARE ROW EXCLUSIVE MODE`: other
transactions' grant writes wait until it commits (reads continue), so a revoke or an override
change made by an old instance cannot slip between the snapshot and the copy. To take approval
away from a role, revoke `branch.approve`; revoking `branch.activate` no longer does anything. The
`branch.activate` rows are not deleted. The V21 header carries an informational query listing the
rows that are discarded. The effective-permission cache is namespaced by schema version and cleared
at start by the mechanism introduced with V19. During a **rolling deploy** the instances of the
previous release still check `branch.activate`, which V21 deprecates, so they refuse approvals
(403) until they are replaced: it fails safe, and nothing is needed beyond completing the rollout.

New organisations are seeded with `branch.approve` and **not** `branch.activate`
(`TENANT_ADMIN` and `BRANCH_MANAGER`, `OrganisationBootstrapDefaults`). The readiness check
that gates tenant reactivation counts the role's `ACTIVE` codes that are in the current
bundle and ignores any other, so an existing tenant whose roles still hold the deprecated
`branch.activate` beside `branch.approve` stays ready (`TenantRoleReadinessTests`).

## Branch return and withdrawal

`POST /branches/{branch_id}/return` (and the platform route) is one transition, `PENDING_APPROVAL`
to `DRAFT`, that asks for a different permission depending on who the caller is relative to the
branch, with no new permission code (ADR 0029, 3b):

| Caller | Intent | Permission | Scope |
| --- | --- | --- | --- |
| The branch's creator, or the actor of its latest `SUBMIT` | withdraw | `branch.create` | tenant: the target branch; platform: the platform organisation |
| Anyone else | return as a checker | `branch.approve` | tenant: the target branch; platform: the platform organisation |

The caller is classified first, from `created_by` and the latest submitter **read inside the path
organisation**, so a branch of another tenant or an unknown id classifies as a return and reads the
same. Classifying only chooses which permission is asked; the permission is then checked in the
application service (`BranchProvisioningService.returnForChanges`), before any existence signal. A
creator who also holds `branch.approve` is still a maker and needs `branch.create`; a maker who
has lost `branch.create` cannot withdraw, but a non-maker holding `branch.approve` can still
return. The controller's coarse gate is `branch.create` **or** `branch.approve` because it cannot
know the class. A platform actor who returns as a checker is held to the ADR 0028 window and is
audited with `checkerScope = PLATFORM`; a platform withdrawal is not windowed and carries no
marker.

## Branch discard

`POST /branches/{branch_id}/discard` (ADR 0036, #222) moves a `DRAFT` branch to `CLOSED` and needs
**`branch.create`** with its view `branch.view`: discarding is the undoing of creating, the same
maker-side act as submit and withdraw, so no new permission code and no migration. It is checked in
the application service (`BranchProvisioningService.discard`) against the **target branch**, before
any existence signal, so a caller without it gets the same named `403` for a real draft, another
tenant's branch and an unknown id; a caller who holds it gets `404` for the last two. The paired
view is added centrally (ADR 0030), and the endpoint carries only the mutation code in its coarse
`@PreAuthorize`, as its siblings do.

A grant scoped to a branch counts only while that branch is `ACTIVE` (#242), so it confers nothing
on a draft: a draft is discarded by a **tenant-wide** `branch.create` holder. There is no platform
route, so no platform-checker rule applies. The head office is refused for everyone
(`409 lifecycle.head_office_branch_protected`), since tenant approval activates it.

## Pending-approval counts and close-of-business readiness

Three read routes use only existing permission codes, with no migration
([ADR 0038](../adr/0038-cob-readiness-and-approval-counts.md)). Each is a `@GatedRead` method that
asks the permission guard before its first store call, so the central rule of ADR 0030 decision 4
applies: the code **and every view the catalogue pairs with it**, at the same scope, and a refusal
is the named 403.

| Route | Authority | Implies | Scope | Absent authority |
| --- | --- | --- | --- | --- |
| `GET /tenant/approvals/pending-count`, `memberships` | `user.approve` | `membership.view` | tenant | key omitted |
| `GET /tenant/approvals/pending-count`, `branches` | `branch.approve` | `branch.view` | tenant-wide only | key omitted |
| `GET /accounting/approvals` and its `/pending-count`, each type | the type's approve code | its views | tenant | type omitted |
| `GET /platform/approvals/pending-count`, `tenants` | `tenant.approve` | `tenant.view` | platform organisation | named 403 |
| `GET /tenant/business-date/cob/readiness` | `cob.start` | `business_date.view` | tenant | named 403 |

- **A key is omitted, not zeroed**, when the caller lacks that resource's authority, so the answer
  discloses nothing about a resource the caller cannot act on. A caller who holds neither tenant
  code is refused by name (`user.approve`, or the view it implies, first).
- **Branches are counted for tenant-wide holders only.** A branch-scope grant counts only while its
  branch is `ACTIVE` (#242) and a pending branch has none, so only a tenant-wide `branch.approve`
  holder can approve one. The check is `PermissionGuard.mutationBranchVisibility`, the answer the
  approve route's combined lookups use, and a scoped holder sees no `branches` key.
- **Items the caller made are excluded** (ADR 0028): memberships it invited, branches it created,
  tenants it requested or last submitted. The count is therefore an **upper bound** on what the
  caller can approve: it does not replay the amender refusals
  (`lifecycle.approver_is_branch_modifier`, `lifecycle.approver_is_tenant_modifier`), the platform
  checker's bootstrap-only window or the organisation state. A tenant that switched the
  maker-checker control off (ADR 0032) counts the caller's own items, which are approvable.
  The platform checker is always held to the rule, so the platform count always excludes its own.
- **The readiness route is advice.** `cob.start` is the permission that starts the close, so it is
  the one that asks whether to; the route changes nothing and `cob/start` does not consult it.
- A tenant administrator calling the platform route is refused: it resolves the platform context
  and checks `tenant.approve` in the platform organisation, which tenant roles do not hold (V23).

## Tenant return for changes

`POST /platform/tenants/{tenant_id}/return` sends a `PENDING_APPROVAL` tenant back to `DRAFT`
(ADR 0029, 3c). It asks for the existing **`tenant.reject`**, the permission for the checker's
non-approving decision, in the platform organisation, and no new code or migration. The permission
is checked in the application service (`OrganisationProvisioningService.returnForChanges`) before
any existence signal, so a caller without it gets `403` for a real tenant, the platform
organisation and an unknown id alike; the controller's coarse gate is `tenant.reject`.

It is **checker only**: the actor may be neither the requester nor the actor of the current
submission (`requested_by` and `submitted_by` on the initial-administrator record, the rule
`approveProvisioning` and `rejectProvisioning` apply, 403 `lifecycle.approver_is_tenant_maker`) and
may not be the system actor, so there is no maker-side withdraw of a tenant. An amender may return
a tenant (see [Tenant checker rule](#tenant-checker-rule)). The rule is read from the record at
decision time, so it holds across the return, amend, resubmit loop, and so does the
`lifecycle.approver_is_initial_administrator` refusal. The returner is not a maker and may approve
a later resubmission, as may the earlier submitter, who is not the submitter of the current
request (an accepted consequence of reading the rule from the record at approval).

`tenant.reject` is checked together with `tenant.view` in the platform organisation (the mutation
check, "Mutation-time check"), so a checker role holding `tenant.reject` alone is refused with
`Missing permission: tenant.view.` before anything changes. The `status_reason` it sets is
exposed on the platform tenant routes (`tenant.view`) and on the tenant's own `GET /tenant`, as an
always-present nullable field.

## Tenant checker rule

A pending tenant is decided only on the platform routes `/platform/tenants/{tenant_id}/approve`,
`/reject` and `/return` (no tenant-context route decides a tenant), and since #221 the tenant
mirrors the branch rule of ADR 0028 decision 5 on all of them
(`TenantCheckerRule.require`, called from `OrganisationProvisioningService`). After the
permission, the platform-organisation refusal and the organisation lock, and before any state check:

- the **maker**, the requester of the draft or the submitter of the current submission, can
  neither approve, reject nor return it: 403 `lifecycle.approver_is_tenant_maker` (the generic
  `forbidden` until #221; `reject` had no maker rule at all, so a maker holding `tenant.reject`
  could terminally reject their own submission);
- anyone who **amended** the draft, that is has a successful `organisation.amend_draft` audit
  event on the tenant, can neither approve nor reject it: 403
  `lifecycle.approver_is_tenant_modifier`. "Ever", not the latest amender, for the branch's
  reason: a tenant is amendable only in `DRAFT` and decided only in `PENDING_APPROVAL`, so every
  amendment precedes the version being decided, and a "latest amender" rule could be laundered by
  a later no-op `PATCH`. The checker who only returned the tenant amended nothing and may decide
  its resubmission. An amender may still **return** it, exactly as a branch amender may return a
  branch: returning approves nothing.

Both compare user ids, and both are judged after the organisation row lock, so a decision racing a
return, amend and resubmit reads who amended and submitted what it then decides
(`TenantApprovalReturnRaceIntegrationTests`). Each refusal is recorded as a `DENIED`, `HIGH` audit
row (action `organisation.approve`, `organisation.reject` or `organisation.return_for_changes`,
reason the code) through `AuditService.recordIndependently`, so the request's rollback cannot take
it. The rule reads `organisation.amend_draft` rows of the audit trail, so, as for
`branch.update`, any future audit retention or purge job must keep those events of every tenant
that is not `ACTIVE` or terminal, or the rule fails open (see
[Retention](../architecture/audit-logging.md#retention-255)). The cost is the branch rule's: an
amender whose edit was later overwritten still cannot decide, so the platform may need a third
person.

## Bootstrap failure code

`bootstrap_failure_code` on `GET /tenant` (read at `tenant.view`) and on the platform tenant routes
is a **closed code**, not a message: `IDENTITY_PROVIDER_FAILED`, `CONFLICT`, `NOT_FOUND`,
`INVALID_STATE`, `DATABASE_ERROR` or `UNEXPECTED`, or `null`
(`InitialAdministratorBootstrapFailureCode`). The recorder maps the failing exception by type and
stores only the code; `V24` rewrote every earlier free-text value to `UNEXPECTED` and added
`chk_bootstrap_failure_code`, so no path can store text. The reason is that this field is read by
every tenant member who can view the tenant, and an exception message can carry SQL,
identity-provider output or an email address. Where the failure text goes: the recorder's `ERROR`
line carries the organisation id, the code, the exception and root-cause class names and the stack
frames of the exception and its causes, never `getMessage()` of any of them (the throwable is not
passed to the logger, as its message and its causes' would print an email, SQL or identity-provider
output). The bootstrap, Keycloak-provisioning and application-invite job handlers rethrow a
`SanitisedJobFailureException` to JobRunr for the failures they catch (every `Exception` in the
first two, four listed types in the invite handler): message = the closed code, or the simple class
name for the invite; no cause, except a message-free `InterruptedException` when the original chain held
one, because JobRunr detects a stopped server or deleted job by it. So JobRunr's log lines and the
failed state it stores in `jobrunr_jobs` hold no message of the original, and retries are unchanged.
The bootstrap and invite handlers always, and the Keycloak handler for a failure it does not record,
log a message-free `WARN` with the class names and frames. The synchronous `bootstrap/retry` route
still raises the original to `ApiExceptionHandler`, which maps it and logs only its class and
message-free frames; Sentry's MVC resolver runs after Spring's own, so it never sees an exception
that handler resolves. The welcome-email handler (`SendWelcomeEmailJobRequestHandler`) follows the
same rule: a permanent failure throws `JobRunrException` with `doNotRetry` and the simple class
name as its message, with no cause; a retryable failure throws a message-free exception named by the
failure's class, with no cause, so JobRunr still retries it; each logs a message-free `WARN` with the
exception and root-cause classes and frames first; any other exception from it (the recipient
lookup, the audit write, an unclassified gateway error) is logged the same way and rethrown as the
message-free retryable exception. A failed Keycloak or invite job stores the closed
code and the exception class name (`<CODE>:<ExceptionClass>`) in `identity_dispatch_log.last_error`,
never the message. **Still stored or not covered:** the rows of `identity_dispatch_log.last_error` written before that
change, which keep the raw message of a failed Keycloak or invite job (database only, no API returns
it, not rewritten); the job request's input (the administrator's email and username) in
`jobrunr_jobs`; an exception type the invite handler does not catch reaches JobRunr as
raised. A failed `tenant.bootstrap_retry` also writes an audit row with the code and the exception
class name, never the message; the failed `user.keycloak_provisioning` audit row carries the class
name but no code.

## Maker-checker and the platform checker

Approvals are maker-checker: the actor that created a thing cannot approve it, whatever its
permissions. `UserProvisioningService.approveUser` refuses the actor that invited the membership (for
a revoked member invited again, the actor of the latest invitation: the re-invite resets
`created_by`, so the first life's maker is a candidate checker again, ADR 0037) (403
`lifecycle.approver_is_membership_maker`) **and the invited user themselves** (403
`lifecycle.approver_is_membership_beneficiary`; the checker is neither the maker nor the
beneficiary), each with an independent `DENIED`/`HIGH` audit row, and
`BranchProvisioningService.activate` refuses the actor that created the branch (403
`lifecycle.approver_is_branch_maker`) and the actor who
**amended** it (anyone with a successful `branch.update` audit event on it, 403
`lifecycle.approver_is_branch_modifier`), because a returned draft is amendable by anyone holding
`branch.update` and one person must not amend, resubmit and approve another's draft. The checker who
merely returned a draft is not an amender and may approve its resubmission. An amender whose edit
was later overwritten is still refused, so a tiny tenant may need a third person or the platform
checker. Both compare user ids, so switching organisation context does not get round them. Each
branch refusal, on the tenant and the platform route, is recorded as a `DENIED`, `HIGH`
`branch.activate` audit row (reason the response code, `forbidden` for the maker until #156 gives
it its own) through `AuditService.recordIndependently`, so the request's rollback cannot take it
(#251, as for the tenant). A pending tenant follows the same rule on its platform decision
routes: its requester, its submitter and anyone who amended it cannot approve or reject it (see
[Tenant checker rule](#tenant-checker-rule)).

A freshly approved tenant has one user, the bootstrap `TENANT_ADMIN`, who is the maker of everything
it creates and so cannot finish onboarding a second person or a first branch. The resolution is
[ADR 0028](../adr/0028-platform-checker-for-first-tenant-approvals.md): a **platform-context** actor
may be the audited checker of a tenant's pending membership or branch. The checker is neither the
maker nor the beneficiary: the platform actor cannot approve what it created, a membership of its
own account, a branch it submitted itself, or a branch it amended. The tenant's own rule is
unchanged, and the permission is checked in the **platform organisation**, never in the tenant, so
no tenant membership is needed. Two separate bounds apply (409 `lifecycle.platform_checker_closed`
otherwise): a pending membership can be checked by the platform only while the tenant has no
`ACTIVE` membership beyond its bootstrap administrator, and a pending branch only while it has no
`ACTIVE` branch beyond the bootstrap head office (the ones the system actor created). Only `ACTIVE`
rows count, so suspending or revoking them reopens the route. The count is taken under the
tenant's organisation row lock, which the tenant's own membership approval and branch activation
take first as well, so a platform checker is serialised with another platform checker or with the
tenant's own approver: serialised after an approval that made an item `ACTIVE`, it counts it and
is refused; serialised before a tenant approval, it passes and the tenant's approval commits after
it, so both commit. The gain is that lock, commit and audit order agree. An approval still waiting
on the Keycloak job (202) leaves the window open until the job activates it, and a tenant-route
reactivation of a suspended membership or branch takes no lock, so a platform checker racing one
can still pass (#223, #250, ADR 0028 point 8).
A tenant draft that names the
approving platform user's own account as its initial administrator cannot be approved by that user
(403 `lifecycle.approver_is_initial_administrator`).

| Route | Permission and its view | Scope |
| --- | --- | --- |
| `POST /platform/tenants/{tenant_id}/memberships/{membership_id}/activate` | `user.approve` + `membership.view` | PLATFORM |
| `POST /platform/tenants/{tenant_id}/branches/{branch_id}/activate` | `branch.approve` + `branch.view` | PLATFORM |
| `POST /platform/tenants/{tenant_id}/branches/{branch_id}/submit` | `branch.create` + `branch.view` | PLATFORM |
| `POST /platform/tenants/{tenant_id}/branches/{branch_id}/return` | `branch.approve` (checker) or `branch.create` (maker), + `branch.view` | PLATFORM |
| `POST /platform/tenants/{tenant_id}/branches` | `branch.create` + `branch.view` | PLATFORM |

Order of checks on every one of them: platform context, then the platform permission with its
view (a custom platform checker role must hold both; `PLATFORM_SUPER_ADMIN` holds every code),
then the path tenant's ownership of the id (404 otherwise; the platform organisation is never a
valid `{tenant_id}`, see [below](#the-platform-organisation-is-never-a-tenant)), then the tenant
state and the maker/beneficiary rules. The tenant must be `ACTIVE` to approve or activate, and
`ACTIVE` or `PROVISIONING` to create or submit a branch.
`PLATFORM_SUPPORT` holds none of the permissions.

Every use is attributed to the platform actor in the tenant's audit log: the transition row, the
`user.approve` row with metadata `checkerScope = PLATFORM`, and for a branch an extra
`branch.submit_as_platform_checker` (submission), `branch.activate_as_platform_checker` (activation)
or `branch.return_for_changes_as_platform_checker` (a branch it returned) row, each with the same
metadata. Filter on any of them to review them.

## Self-access guard (#341)

Nobody suspends or revokes their own membership, or suspends or deactivates their own account
([ADR 0043](../adr/0043-self-access-change-guard.md)). `SelfAccessGuard` runs in
`UserProvisioningService` after the permission check (and, for a membership, the lookup) and
before any write:

| Route | Refused when | Code (403) |
|---|---|---|
| `POST /api/v1/tenant/memberships/{membership_id}/suspend`, `/revoke` | the membership's user is the caller | `lifecycle.self_membership_change` |
| `POST /api/v1/platform/users/{user_id}/suspend`, `/deactivate` | the account is the caller's | `lifecycle.self_account_change` |

A refusal is one `DENIED`, `HIGH` audit row under the transition's own action, written through
`AuditService.recordIndependently` so the rollback can't take it, and `DeniedAccessAuditor` adds no
`api.access_denied` row for a `lifecycle.self_` code. Still allowed: reactivating, editing one's own
membership, and revoking one's own role or branch assignment (another holder of
`user.assign_role` or `user.assign_branch` can restore it). Assigning a role or a branch to oneself
is a separate question, #342.

## Self-assignment (#342)

Nobody assigns a role or a branch to themselves except the tenant's own super user
([ADR 0044](../adr/0044-self-assignment-guard.md)). When the user being assigned is the caller,
`RoleManagementService.assignRoleToUser` and `BranchProvisioningService.assignUser` also require
`user.assign_self` at tenant scope, right after the route's own permission (on the branch route,
which also answers 404 for an unknown branch) and before any other lookup.

- `user.assign_self` (`MUTATION`, `TENANT`, `HIGH`, requires `user.view`, `V39`) is held only by
  the seeded administrator roles: every tenant's `TENANT_ADMIN` (derived from the catalogue, so a
  new tenant's administrator holds it), the bootstrap `local-admin` and `PLATFORM_SUPER_ADMIN`. No
  non-admin bundle names it, and `POST /api/v1/tenant/roles/{role_id}/permissions` refuses it for
  any role (422 `invalid_operation`), so it reaches a user only with a seeded administrator role
  (assigning `TENANT_ADMIN` to someone else hands it over, by design), never through a custom one.
- Adding a permission to, or re-enabling, a role the caller holds (an `ACTIVE` assignment at any
  scope) adds to their own access too, so `POST /api/v1/tenant/roles/{role_id}/permissions` and
  `POST .../activate` (on a `DISABLED` role) also require `user.assign_self` tenant-wide then, read
  under the role lock every new assignment also takes. Composing or re-enabling a role the caller
  does not hold, removing a permission from one they do, and deactivating it, are unchanged.
- A caller without it gets the standard named 403 (`Missing permission: user.assign_self.`),
  recorded as one `api.access_denied` row. Held only at a branch, or in another tenant, it does
  not count.
- The authority limit routes apply the same rule to a limit on oneself or on a role one holds
  (`authority_limit.propose` and `.approve`, ADR 0060 Q12; see the catalogue section above).
- An allowed self-assignment writes the usual `user.assign_role` or `branch.assign_user` row, with
  the administrator as both actor and subject.

## Regulatory pack versions (#509)

Regulatory packs are platform reference data, so their permissions are checked in the `PLATFORM`
organisation and never in a tenant. The module owns the port it checks through,
`regulatory.RegulatoryPermissionGuard`, as `accounting` does for its own. `iam` implements it in
`RegulatoryPermissionGuardAdapter` through `requirePermissionWithViews` at
`PlatformOrganisation.ID`, so a mutation code is checked together with the view it implies (ADR
0030). The check is central in the adapter; the services name only the mutation code.

| Act | Permission (and the view it implies) |
| --- | --- |
| propose, amend, submit, withdraw | `regulatory_pack.propose` (`regulatory_pack.view`) |
| return, reject, approve | `regulatory_pack.approve` (`regulatory_pack.view`) |

- The permission is checked first, before any lookup. A caller without the code gets the named 403
  (`Missing permission: <code>.`) for an unknown id as for a real one.
- A system actor passes the port, because the authorization check returns early for the system
  sentinel. The service then refuses it: `regulatory.pack_version_system_actor`, audited `DENIED`.
  A person makes and checks a pack version.
- Separation of duties is by identity, not by grant. Amend, submit and withdraw are the author's
  alone. Return, reject and approve are refused to the version's author, then to its submitter
  (`regulatory.pack_version_checker_is_author`, `regulatory.pack_version_checker_is_submitter`),
  each audited `DENIED`. So a holder of both codes cannot approve a version it proposed, and a
  second person must check it. The refusals are in the table in `docs/database/regulatory-erd.md`.
- A retired pack refuses propose, amend, submit and approve (`regulatory.pack_retired`). Return,
  reject and withdraw stay open, so a pending version has a legal exit and a draft can be withdrawn.
- The three codes are held by `PLATFORM_SUPER_ADMIN` only (`V59`); no other bundle carries them.


## Regulatory bindings (#512)

`V65` (ADR 0060 W2, Q5, Q12) adds three permissions in the E0 block `42000000-…`:

- `regulatory_policy.view` (`VIEW`, `TENANT` scope, `LOW`, id `…014`). Every seeded `TENANT_ADMIN`
  and the bootstrap `local-admin` hold it; no other seeded role does.
- `regulatory_binding.request` (`MUTATION`, `PLATFORM` scope, `HIGH`, id `…015`) and
  `regulatory_binding.approve` (`MUTATION`, `PLATFORM` scope, `HIGH`, id `…016`), each requiring
  `regulatory_pack.view`. Only `PLATFORM_SUPER_ADMIN` holds them.

The tenant draft's pack is checked by the tenant's own permissions (`tenant.update_draft`,
`tenant.approve`, `tenant.reject`), and a pack change or initial binding of a bound tenant by
`regulatory_binding.request` and `regulatory_binding.approve`, both checked through
`RegulatoryPermissionGuard` at platform scope with their views (ADR 0030). A decider may not be the
binding's requester, and a system actor is refused in every binding act (see "Regulatory bindings"
in `docs/architecture/audit-logging.md`).

## Regulatory REST routes (#513)

The routes of #513 check the permissions below (no migration; the codes are `V59`, `V65` and the
catalogue). Each mutation's `@PreAuthorize` names only its mutation code. The services check the
view
it implies through the catalogue (ADR 0030), and the separation of duties on top of it. A platform
route needs the platform organisation context; the tenant profile needs a tenant context.

| Route | Permission | Also checked |
| --- | --- | --- |
| `GET /api/v1/platform/regulatory-packs`, `.../{pack_id}`, `.../{pack_id}/versions`, `.../versions/{version_id}`, `.../versions/{version_id}/diff` | `regulatory_pack.view` (platform) | the version must belong to the pack (404) |
| `POST .../{pack_id}/versions` (propose) | `regulatory_pack.propose` | the view |
| `PATCH .../versions/{version_id}` (amend), `.../submit`, `.../withdraw` | `regulatory_pack.propose` | the view; the author only (403) |
| `POST .../versions/{version_id}/return`, `.../reject`, `.../approve` | `regulatory_pack.approve` | the view; not the author or the submitter (403) |
| `GET /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` and `.../{binding_id}` | `regulatory_pack.view` (platform) | an unknown tenant is 404 `regulatory.binding_tenant_not_found`, after the grant check |
| `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_binding.request` | the view |
| `POST .../regulatory-bindings/{binding_id}/approve`, `.../reject` | `regulatory_binding.approve` | the view; not the requester (403) |
| `GET /api/v1/tenant/regulatory-profile` | `regulatory_policy.view` (tenant-wide) | the caller's own tenant only; a platform-context token is 403 `tenant_context_required` |

- A caller without the code gets the named `403` (`Missing permission: <code>.`), for an unknown id
  as
  for a real one, before any lookup or write.
- A system actor is refused by every pack-version and binding act
  (`regulatory.pack_version_system_actor`,
  `regulatory.binding_system_actor`, each audited `DENIED`). Read routes are not audited.
- The profile takes its organisation from the caller's active context only. No route accepts a
  tenant
  id on the tenant side, so one tenant cannot name another's profile.

## The platform organisation is never a tenant

The reserved `PLATFORM` organisation (`00000000-0000-0000-0000-000000000000`, seeded by `V2`) is the
identity every platform principal authenticates against. It is never a tenant to be acted on, and
the rule has two answers depending on what the route does with it:

| Route | Answer for the platform organisation |
| --- | --- |
| A route **under** a tenant, with the platform organisation as `{tenant_id}`: platform branch and user routes (`/platform/tenants/{tenant_id}/branches/**`, `/memberships/**`) | `404`, after the permission check: it is not a valid parent for these |
| A **lifecycle action on the tenant itself**: `PATCH`, `submit`, `approve`, `reject`, `return`, `suspend`, `reactivate`, `deprovision` and `bootstrap/retry` on `/platform/tenants/{tenant_id}` | `409` `lifecycle.platform_organisation_protected`: "The platform organisation cannot be suspended, deprovisioned or otherwise changed through the tenant lifecycle." |

The second is a refusal rather than a `404` because the organisation exists and a caller holding the
permission is entitled to know why the action is unavailable. Suspending it makes the application
refuse every platform principal, and deprovisioning it also revokes every platform membership;
recovery would be only by direct SQL. The check order is the platform permission (`403`), then this
refusal, then any lock or read, so an unauthorised caller learns nothing about the organisation.

Three layers hold the line, each correct without the others (#205):

1. `OrganisationProvisioningService` refuses it on every method that takes a tenant id and mutates
   or transitions it, through one shared guard. Each refusal is first recorded as a `DENIED` audit
   row (actor, attempted action such as `organisation.suspend`, entity = the platform organisation,
   severity `HIGH`, reason `lifecycle.platform_organisation_protected`) through
   `AuditService.recordIndependently`, a new transaction, so the row survives the rollback the
   `409` causes. A caller refused earlier, on the permission check, leaves none.
2. The organisation transition graph (`FoundationLifecycleDefinitions.organisationGraph`) carries a
   guard on every edge, so a future caller of `FoundationLifecycleService` is refused too (the same
   `409`, with the generic `conflict` code and the same message). Platform branches and memberships
   are not covered and keep their own lifecycles.
3. `V20`'s `chk_organisation_platform_always_active` CHECK refuses any `UPDATE` that would leave the
   row in a status but `ACTIVE`, for a statement that bypasses the application altogether. A raw
   violation would surface as `DataIntegrityViolationException`, which the web layer renders as a
   generic `500`: the `409` above comes from layers 1 and 2, which fire first.

None of the three prevents a `DELETE` of the row. No code deletes an organisation, and the foreign
keys refuse it while any dependant exists, which the platform roles seeded by `V2` always are. A
delete-guard trigger on `organisation` is therefore not added: it fails condition one of
[ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md), because the property is a
single-row one that the non-cascading foreign keys already refuse.

## Caching and invalidation

`RequestPermissionCache` is request-scoped. It memoizes permission resolution only for the current
request and selected `(membershipId, branchId)`.

`EffectivePermissionResolver` also uses the application cache named `iam.effective-permissions`.
The cache key includes the membership id, the membership's generation and the selected branch id,
so branch switches do not reuse another branch's permissions.

**Eviction works across instances.** The generation is a random value kept in the same cache under
the membership id. `PermissionCacheInvalidator` evicts a membership by removing it: every entry of
that membership becomes unreachable at once, whichever instance wrote it and whichever branch it is
for. The next resolve starts a new generation; the unreachable entries expire by their TTL.

**Eviction waits for the transaction to complete.** A change of role grants or role assignments,
and a membership invited again or activated (a re-invited member keeps the membership id, ADR
0037), evicts through `evictMembershipAfterCompletion`. Evicting before the commit would let a
request on another connection read the old grants and cache them again. A rollback evicts too,
because the transaction may have cached grants that were then undone.
It can also clear the entire effective-permission cache (with `invalidate()`, which deletes in one
synchronous pass). On Redis both act on the running instance's own schema-version namespace (below)
through the Spring cache API.

**The Redis cache writes immediately and its entries expire.** Spring Data Redis writes
asynchronously by default, so `put` could return before the entry landed and a revoke that evicted
the cache could be undone by the write of an earlier resolve still in flight, leaving the revoked
set readable (a probe measured about a third of such writes landing after an immediate
`invalidate()`). `EffectivePermissionCacheConfiguration` therefore makes the writes immediate, which
orders every write before the call that follows it. A resolve that read the database before a
revoke and writes after the eviction is harmless: it read the generation before the database, so it
writes under the removed one, which nothing reads.

Entries expire after `spring.cache.redis.time-to-live` (5 minutes by default; a deployment can set
it with `SPRING_CACHE_REDIS_TIME_TO_LIVE`). The TTL is a backstop, not the invalidation. A revoked
permission can still be served for up to that long only when the eviction itself does not happen:
Redis refuses it (logged as a `WARN`, never rethrown, because the change has committed), or the
instance dies between the commit and the eviction.

**The Redis keys are namespaced by the applied schema version.** The cache lives in Redis, so it
outlives a deployment (its entries expire only after the TTL above), and a Flyway migration that
changes who holds a permission writes the tables directly and cannot evict anything. A key is
therefore
`iam.effective-permissions:v<N>::<membership_id>:<branch_id|none>`, where `N` is the highest Flyway
version applied when the instance started (read after migrations ran, by
`EffectivePermissionCacheConfiguration`; `none` if Flyway reports nothing). An instance on a newer
schema never reads what an older release wrote, and an older instance never reads what a newer one
wrote. A cache manager that is not Redis (Caffeine, a concurrent map, no-op in tests) is not
configured by this and is unaffected.

**The cache is also cleared on every application start.**
`EffectivePermissionCacheStartupClearer` clears this instance's namespace and then deletes the keys
of every schema version (`iam.effective-permissions:*`, the pre-versioning
`iam.effective-permissions::` included), once all singletons exist, which is after Flyway has run
and before the web server accepts traffic. It logs one info line. If Redis is unreachable at that
moment the clear is logged as a warning and the boot continues, because an unreachable cache cannot serve stale entries
either; entries of the same schema version written before an out-of-band change could then
survive a Redis that returns later until their TTL runs out, the next start or a role or
assignment change, so an operator seeing that warning should restart once Redis is back.

What this protects, and what it does not:

- **A permission migration (`V19` is the first; every later one inherits it) is effective on the
  first request of a new instance with no operator action.** The namespace is what makes a
  **rolling deploy** safe: an instance of the previous release can miss the cache, resolve a
  permission set before the migration commits and write it after the new instance's start-up
  clear, but it writes into its own (older) namespace, which the new instance never reads. During
  the rollout old instances keep serving their own namespace, so they still answer the
  pre-migration way (for `V19`, a `branch.create` holder still passes their old gate) until they
  are replaced; their entries are removed by the next start-up sweep.
- **A role or assignment change handled by a new instance evicts its own namespace only.** An old
  instance still running during a rolling deploy can serve a revoked grant from its namespace
  until it is replaced or the entry's TTL runs out. The same holds, in both directions, for the one
  rollout that introduces generations, whose old instances use keys without one.
- **SQL run outside Flyway while instances stay up is not covered.** The schema version does not
  change and nothing evicts, so a manual `INSERT`/`UPDATE` of `role_permission`,
  `membership_permission` or `permission` needs the cache flushed: restart the instances (the
  start-up clear), or delete the keys, for example
  `redis-cli --scan --pattern 'iam.effective-permissions:*' | xargs -r redis-cli unlink`. Prefer a
  Flyway migration, which the namespace and the start-up clear cover.

**Break-glass checks read neither cache.** `AuthorizationService.requireBreakGlassPermission`
answers from `PermissionResolutionQueries.lockedBreakGlassGrant`, a locking read of the rows that
grant the one code being checked, and never from `RequestPermissionCache` or the
`iam.effective-permissions` cache. A cached answer is by construction a pre-revocation answer, and
that is not adequate for a control whose whole purpose is that a tenant administrator can take it
back: a revocation must either wait for the in-flight transaction or abort it, which only a lock
delivers. The eviction above is still performed and still correct — it is what keeps the *ordinary*
checks from serving a revoked grant for the rest of the cache entry's life — but nothing about
break-glass depends on it any more. See
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md), which also explains why
the ordinary checks deliberately keep the cache.

## Spring Security integration

After JWT authentication and active-organisation resolution, `AppPrincipalAuthenticationToken`
wraps the application principal. Its authorities are `SimpleGrantedAuthority` values built from
the principal's permission codes.

Controllers may use Spring Security authority checks such as:

```kotlin
@PreAuthorize("hasAuthority('iam.profile.read')")
```

Method security that needs organisation or branch matching uses the named authorizer:

```kotlin
@PreAuthorize("@authz.hasPermission(#organisationId, 'branch.create')")
@PreAuthorize("@authz.hasPermission(#organisationId, #branchId, 'branch.create')")
```

Application services can use `AuthorizationService` for explicit permission and resource checks.
Those checks still compare permission codes and reject cross-organisation access.

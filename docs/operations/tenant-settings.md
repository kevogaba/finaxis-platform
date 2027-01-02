# Tenant settings

Tenant settings are setup-level organisation configuration. `Organisation` remains the tenant
boundary; this feature adds a catalog-backed command/query layer over the existing
effective-dated `organisation_setting` table.

This document describes the application service surface implemented by `TenantSettingsService`.
`TenantSettingsController` exposes it over REST at `/api/v1/tenant/settings` — see the
[foundation API contract](../api/foundation-api.md#tenant-settings). Authorization is enforced
per setting key inside `TenantSettingsService.authorize()` rather than by a controller-level
permission gate, which is one of the two documented exceptions to the blanket endpoint-permission
rule.

Read this with [organisation provisioning](tenant-provisioning.md),
[audit logging](../architecture/audit-logging.md), and
[ADR 0007](../adr/0007-append-only-audit-log-and-redaction-policy.md).

## Catalog

`TenantSettingCatalog` is the authoritative list of allowed keys. Mutation commands reject
unknown keys instead of accepting arbitrary key/value pairs.

| Key | Type | Sensitive | Platform-only | Default |
|---|---|---:|---:|---|
| `default_timezone` | `TIMEZONE` | no | no | none |
| `base_currency` | `CURRENCY` | no | no | read-only mirror (see below) |
| `require_maker_checker_for_user_invites` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_branch_creation` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_period_close` | `BOOLEAN` | no | no | `false` |
| `business_date_auto_advance_enabled` | `BOOLEAN` | no | no | `false` |
| `audit_retention_days` | `INT` | no | yes | none |
| `member_number_prefix` | `STRING` | no | no | none |
| `member_number_padding` | `INT` | no | no | `6` |
| `member_number_includes_branch_code` | `BOOLEAN` | no | no | `false` |
| `member_exit_signed_request_required` | `BOOLEAN` | no | no | `false` |
| `require_maker_checker_for_member_status` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_member_import` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_member_import_verification` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_settlement_accounts` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_bylaws` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_employers` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_identity_verification` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_member_applications` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_member_changes` | `BOOLEAN` | no | no | `true` |
| `require_maker_checker_for_kyc_reviews` | `BOOLEAN` | no | no | `true` |
| `member_exited_retention_years` | `INT` | no | no | none |
| `member_consent_wording_processing` | `STRING` | no | no | none |
| `member_consent_wording_marketing` | `STRING` | no | no | none |
| `member_consent_wording_credit_bureau` | `STRING` | no | no | none |
| `member_contact_change_notice_enabled` | `BOOLEAN` | no | no | `true` |
| `member_fee_mapping_set_id` | `STRING` | no | no | none |
| `require_maker_checker_for_cash_transfers` | `BOOLEAN` | no | no | `true` |
| `payments_mapping_set_id` | `STRING` | no | no | none |
| `cash_denominations` | `STRING` | no | no | none |
| `payments_through_receipts` | `BOOLEAN` | no | no | `false` |

`require_maker_checker_for_user_invites` and `require_maker_checker_for_branch_creation` are the
tenant's **maker-checker switches** ([ADR 0032](../adr/0032-per-tenant-maker-checker-switches.md)).
Maker-checker is required unless the tenant stores the literal `false`: unset, `true` and any other
value keep it on, so the default is `true` and no existing tenant changes behaviour. They are
turned off like every switch of [ADR 0066](../adr/0066-a-tenant-switch-for-every-maker-checker-decision.md)
(see "Maker-checker switches" below): a second person, never a plain `PUT`.

- **Off lifts segregation, not the approval.** With `require_maker_checker_for_user_invites` off,
  the inviter and the invited user may approve a membership; with
  `require_maker_checker_for_branch_creation` off, the creator and anyone who amended the branch
  may approve it. `user.approve` / `branch.approve` are still required and the FSM is unchanged.
- **Tenant approvers only.** The platform checker is always held to the rule (ADR 0028), whatever
  the tenant stored. Tenant provisioning approval and accounting maker-checker are not governed.
- **Audited.** An approval that relied on a lifted check is a self-approval: the `user.approve` row
  is `HIGH` with `selfApproved = true`, a branch approval adds one `branch.self_approve` row
  (`HIGH`); changing either setting is itself a `HIGH` `settings.update` row. Find them with
  `severity=HIGH` or by those action names.

`require_maker_checker_for_period_close` is the third switch, and **the opposite polarity**
([ADR 0048](../adr/0048-period-close-request-and-approval.md), #379): it adds a control rather than
relaxing one, so it is on only while the tenant stores the literal `true`, and unset or any other
value leave it off.

- **On, a fiscal period closes only by approving a close request.** The direct close is refused
  with 409 `accounting.fiscal_period_close_requires_approval`; a person asks for the close
  (`FiscalPeriodCloseRequestService.request`), and a different person holding `fiscal_period.close`
  approves it, which runs the close.
- **Off, both paths exist.** A request still needs a second person to approve or reject it, and
  while one is pending the direct close is refused with 409
  `accounting.fiscal_period_close_request_pending`.
- **Turned off by two people.** While it is on, `PUT` `false` and `DELETE` are refused
  (`409 lifecycle.maker_checker_switch_needs_approval`): only an approved switch request turns it
  off, and asking while it is not on is `409 lifecycle.maker_checker_switch_already_off`.
  Turning it on is immediate.
- **Serialised with closes.** A close reads the switch under the organisation row's shared lock,
  which a change to any maker-checker switch conflicts with, so a change waits for a close in
  flight, and a close never acts on a value a committed change replaced. Changing it is a `HIGH`
  `settings.update` row, as for the other two.
- A tenant with one administrator that switches it on cannot close a month alone until it is
  switched off again.

Validation and canonicalization are catalog-owned:

- `TIMEZONE`: must be an IANA zone id from `ZoneId.getAvailableZoneIds()`, spelled exactly. This
  is `TimeZoneRule`, the one rule the organisation's and a branch's `timezone` also follow (#276),
  so the setting can hold any zone a branch can be created with. A raw offset (`+03:00`, `UTC+3`)
  is refused everywhere; `Etc/GMT-3` names the same fixed offset (see "The default time zone").
- `CURRENCY`: must be a currency the ledger can post in, resolved by
  `MoneyPolicy.requireSettlementCurrency`. That is an ISO 4217 code the JDK knows **and**
  one that has a minor unit, so `XXX` and the metals (`XAU`, `XAG`, `XPD`, `XPT`) are
  refused: no amount can be settled in them. A failure reports `accounting.currency_invalid`.
  A posting refuses an unknown code under that same code, but refuses `XXX` and the metals as
  `accounting.amount_precision_exceeded` instead - they are known codes with no minor unit, so it
  is the amount rather than the currency that fails. Refusing them here is what stops a tenant
  reaching that state.
- `BOOLEAN`: accepts only `true` or `false`, case-insensitively, and stores lowercase.
- `INT`: must parse as a non-negative integer and stores the canonical decimal string. A key may
  bound it further: `audit_retention_days` is 2555 to 36500.

**Member numbers** (#532, ADR 0062 P7). A new number is the prefix, then the home branch's code and
a hyphen when `member_number_includes_branch_code` is `true`, then the counter value padded with
zeros to `member_number_padding` digits (1 to 12). The prefix is 1 to 6 capital letters, digits,
`/` or `-` (anything else is refused with `422 invalid_operation`). A number has at most 12 digits
and the whole text at most 40 characters. A change applies to later admissions only; existing
numbers never change.

`member_exited_retention_years` (#542, 7 to 100) is how long a former member's records are kept.
Until it is stated, no former member is listed as expired or can be erased.

`member_exit_signed_request_required` (#547) makes the completion of a voluntary exit need the
member's signed request attached. Off unless stored `true`. An exit read lists the request as
missing evidence, and completion is refused without it.

`member_contact_change_notice_enabled` (#545) sends an SMS to the number a member held before when
an approved change replaces or removes their phone number. It is on unless stored `false`, and is
read when the change is approved.

`member_fee_mapping_set_id` (#544) is the id of the approved account mapping set the
`MEMBER_ENTRANCE_FEE` posting rule resolves its roles with
([entrance fee posting](entrance-fee-posting.md)). Unset, only a rule with fixed accounts posts.
The rule and the set are maker-checker; choosing the set is not.

`payments_mapping_set_id` (#570, ADR 0067 M2) is the id of the approved account mapping set that
says where the society keeps the cash of its tills (`CASH`). Unset, no cash can be received into a
till.

`cash_denominations` (#570) is the notes and coins a till is counted in, separated by commas, such
as `1000,500,200,100,50,40,20,10,5,1`. Unset, any value the currency can hold is counted.

`payments_through_receipts` (#583, ADR 0067 M16) makes every payment of a member come through a
receipt. **It is one-way: once `true` it is never turned off** (`409
lifecycle.payments_through_receipts_is_final`). Turning it on is refused (`409
payments.cut_over_not_ready`, naming the events) until the rules of the entrance fee and of the
share contributions debit the receipts clearing account. From then on `POST
/api/v1/share-contributions` is refused, and an admission takes its fee from money held for the
member.

Blank values are rejected before type validation. Currency values are stored uppercase.

Two keys are internal and deliberately outside the catalogue. `settings.operational` is the marker
the platform writes when a tenant is approved, and it is not a tenant setting: `ListTenantSettings`
leaves it out, and `GetTenantSetting` refuses it as an unknown key, exactly as a `PUT` does. After
approval a list therefore totals the catalogue's keys and the declared maker-checker switches, and
no more.

## Maker-checker switches (ADR 0066)

Every maker-checker decision built from [ADR 0066](../adr/0066-a-tenant-switch-for-every-maker-checker-decision.md)
on has its own `BOOLEAN` setting `require_maker_checker_for_<decision>`, default `true`, group
`Approvals`, declared by its flow. Declared today:

| Key | Second person for |
|---|---|
| `require_maker_checker_for_guarantor_forms` | Confirming a signed guarantor form (#548a) |
| `require_maker_checker_for_member_status` | Approving or rejecting a suspension, its lifting or a reactivation (#547a); off, whoever asked may, if they hold `member_status.approve` |
| `require_maker_checker_for_member_import` | Approving or rejecting a legacy member import (#549b); off, the uploader may, if they hold `member.import_approve` |
| `require_maker_checker_for_member_exit_cancellation` | Cancelling an exit on or after its effective date (#547b) |
| `require_maker_checker_for_member_exit_completion` | Completing a member's exit (#547c) |
| `require_maker_checker_for_member_import_verification` | Verifying the identity numbers of members one's own import brought in, by a check or a member change (#549c, #550); off, the uploader or approver may, if they hold `member_identity.verify` |
| `require_maker_checker_for_deposit_products` | Approving the terms of a deposit or savings product (#587) |
| `require_maker_checker_for_deposit_accounts` | Freezing or releasing a deposit or savings account (#588) |
| `require_maker_checker_for_deposit_holds` | Placing or releasing a legal hold on a deposit or savings account (#590) |
| `require_maker_checker_for_loan_policies` | Approving who decides on which loans (#606) |
| `require_maker_checker_for_loan_insiders` | Approving an entry of the insider register, or its end (#606) |
| `require_maker_checker_for_core_capital` | Approving a core capital figure (#606) |
| `require_maker_checker_for_loan_products` | Approving the terms of a loan product (#605) |
| `require_maker_checker_for_loan_waivers` | Approving that a member need not pay a penalty, a charge or interest (#614) |
| `require_maker_checker_for_guarantee_substitutions` | Approving that one guarantor of a loan takes the place of another (#625); **off unless stored `true`** |
| `require_maker_checker_for_share_products` | Approving a share product's terms (#553) |
| `require_maker_checker_for_share_reversals` | Approving the reversal of a share movement (#554); off, the reversal is one step |
| `require_maker_checker_for_share_transfers` | Approving a share transfer (#556) |
| `require_maker_checker_for_share_offsets` | Approving an offset of shares against a loan (#558) |
| `require_maker_checker_for_dividends` | Approving a dividend, and reversing it (#562) |
| `require_maker_checker_for_bylaws` | Approving or rejecting a by-law version (#550); off, the proposer may, if they hold `bylaw.approve` |
| `require_maker_checker_for_employers` | Approving or rejecting an employer registration, change, deactivation or reactivation (#550); off, the proposer may, if they hold `employer.approve` |
| `require_maker_checker_for_identity_verification` | Verifying an applicant's identity numbers and completing those checks (#550); off, whoever captured or submitted may, if they hold `member_identity.verify`. It does not govern imported members, whose checks the import-verification switch alone governs |
| `require_maker_checker_for_member_applications` | Returning, rejecting, approving and admitting an application (#550); off, whoever captured or submitted may, if they hold `member.approve` |
| `require_maker_checker_for_member_changes` | Approving or rejecting a change to an admitted member (#550); off, the proposer may, if they hold `member_change.approve`, and every retyped number, file and completeness check still applies. A change that adds a number a document proves also needs the identity-verification switch off. **SASRA 12.a asks for two people on every master-data change: a SASRA-regulated society should not turn this off** |
| `require_maker_checker_for_kyc_reviews` | Approving or sending back a KYC review (#550); off, the submitter may, if they hold `member_change.approve`, on the same conditions |

Erasing a person's data has no switch: it always needs a second person (owner decision 57).

The user-invite, branch-creation and period-close switches above work the same way (#550):

- A plain write never turns a switch from on to off: `PUT` `false` and, for period close, `DELETE`
  of a stored `true` are `409 lifecycle.maker_checker_switch_needs_approval`. A tenant draft
  cannot name a declared switch, nor store `false` for user invitations or branch creation; it may
  store either value of the period-close switch, which is off by default.
- Turning one on, by `PUT` `true` (or `DELETE` for a switch on by default), needs `settings.update`
  and applies at once.
- They go off only through `/api/v1/tenant/maker-checker-switch-requests`: one holder of
  `maker_checker_switch.disable` asks, a second approves.
- Off, the proposer may approve their own request if they hold the approve permission, audited
  `HIGH` as a self-approval.

`require_maker_checker_for_share_products` is the first of the shares switches ([ADR
0064](../adr/0064-member-share-capital-and-dividends.md) S19). Off, the person who proposed a
product's terms may approve them if they hold `share_product.approve`; the `share_product.approve`
row (`HIGH`) then carries `selfApproved = true` and the version is stored as self-approved. A
proposer never rejects their own terms, whatever the switch says: they withdraw them.

`require_maker_checker_for_share_reversals`: on, a reversal is a request that another holder of
`share_movement.reverse` approves. Off, a holder reverses a share payment in one step, recorded as
approved by the person who asked (`selfApproved`, `HIGH`), and may approve their own pending
request. Whatever it says, the person who posted the payment cannot be the one whose approval
reverses it: the ledger refuses that. **It was off by default until 2026-12-26**: a tenant that
relied on the one step asks for the switch to be turned off.

`require_maker_checker_for_share_transfers`: off, the person who asked for a transfer may approve it
if they hold `share_transfer.approve`, marked `selfApproved` and audited `HIGH`. Either way the
approval names the committee's minute (ADR 0064 S20).

`require_maker_checker_for_share_offsets`: off, the person who asked to pay a loan with a member's
shares may approve it if they hold `share_offset.approve`, marked `selfApproved` and audited `HIGH`
(ADR 0064 S19).

`require_maker_checker_for_dividends`: off, the person who declared or submitted a dividend may
approve it if they hold `dividend.approve`, marked `selfApproved` and audited `HIGH`. Whatever it
says, the person who approved a dividend never reverses it, because accounting refuses a reversal by
whoever posted (ADR 0064 S19).

`require_maker_checker_for_deposit_products`: off, the person who proposed the terms of a deposit or
savings product may approve them if they hold the family's approve permission, marked `selfApproved`
and audited `HIGH` (ADR 0068 N13). One switch covers both families.

`require_maker_checker_for_deposit_accounts`: off, the person who asked for an account to be frozen
or released may approve it if they hold the family's approve permission, marked and audited the same
way. The request and its approval stay two steps. `require_maker_checker_for_deposit_holds` does the
same for a legal hold and its release.

`require_maker_checker_for_loan_policies`, `require_maker_checker_for_loan_insiders`,
`require_maker_checker_for_core_capital`, `require_maker_checker_for_loan_products` and
`require_maker_checker_for_loan_waivers`: off, the person who proposed may approve if they hold the
matching approve permission, marked `selfApproved` and audited `HIGH`. **They cover the set-up of
lending and what is waived: a decision on a loan and its payout always take another person, and no
setting changes that** (ADR 0069 N14).

`require_maker_checker_for_guarantee_substitutions` is **off by default** and can be turned on (ADR
0070 N11): off, the person who proposed the change may approve it if they hold `guarantee.approve`,
marked `selfApproved` and audited `HIGH`. Whatever it says, somebody with an interest in the loan
never approves it.

`require_maker_checker_for_settlement_accounts`: off, the person who proposed a settlement account
may approve it if they hold `settlement_account.approve`, marked `selfApproved` and audited `HIGH`
(ADR 0067 M18). A proposer never rejects their own proposal: they withdraw it.

`require_maker_checker_for_cash_transfers`: off, the person who asked for a cash transfer may approve
it if they hold `cash_transfer.approve`, marked `selfApproved` and audited `HIGH`. Another person
still receives it: whoever holds the till it leaves never takes it in.

## Platform route and retired rows

`/api/v1/platform/tenants/{tenant_id}/settings` is how a platform administrator, who is no member
of the tenant, reads and changes the platform-only keys (#273); see the foundation API. It reuses
the tenant route's validation, audit (`settings.update`, actor the platform administrator) and
outbox event, and the permission check comes first.

`V31` closes (`effective_to`, never a delete) every current `base_currency` row, a mirror nothing
reads, and the `business-date.timezone` row `V3` seeded for the bootstrap tenant, which nothing
reads either: the organisation's `base_currency_code` and `timezone` columns are the one source.
It also closes any current `false` of the two maker-checker switches. Until that release both
switches defaulted to `false` and were read by nothing, so a `false` may be only a saved default;
the release makes `false` mean "self-approval allowed", and a row nobody meant as an opt-out must
not become one. A tenant that wants the opt-out sets it again after the upgrade, which is audited
HIGH. `true` rows and unset switches are left alone. `V31` is idempotent and writes only
`effective_to` and `updated_at`. A hand-written row under any of those keys is retired the same
way if it is current when `V31` runs.

`V109` (ADR 0066, owner decision) closes every current `false` of
`require_maker_checker_for_user_invites` and `require_maker_checker_for_branch_creation`: none was
approved by a second person, so those tenants have the control again from the upgrade and ask to
turn it off if they still want it off. Period close is off by default and is left alone. To see
which tenants were affected, run after the upgrade:

```sql
SELECT organisation_id, setting_key, effective_to
FROM public.organisation_setting
WHERE setting_key IN ('require_maker_checker_for_user_invites',
                      'require_maker_checker_for_branch_creation')
  AND setting_value #>> '{}' = 'false' AND effective_to IS NOT NULL
ORDER BY effective_to DESC;
```

A tenant with only one person who can approve cannot turn a switch off, since both people must
hold `maker_checker_switch.disable`; it invites a second person first, approved by a platform
checker who is neither the inviter nor the invited user (ADR 0028).

Changing a maker-checker switch locks the organisation row, the lock a membership or branch
approval takes before it reads the switch, so an approval never acts on a value a committed change
has replaced.

## The default time zone

`default_timezone` is the time zone a **new branch** takes when its create request names none
(#276), on the tenant route (`POST /api/v1/branches`) and the platform route
(`POST /api/v1/platform/tenants/{tenant_id}/branches`) alike. The zone is chosen in this order:

1. the `timezone` the request names, checked by `TimeZoneRule`;
2. else the tenant's current `default_timezone`;
3. else the organisation's own `timezone`.

The resolved zone is stored on the branch, so changing the setting later changes no existing
branch. It governs nothing else: the organisation's `timezone` stays required on the tenant draft
and alone decides the business date, the head office still copies the organisation's zone at
approval, and a branch update that names no zone leaves the branch's zone alone.

**One rule for every zone.** The organisation (create and amend), a branch (create and update) and
the setting all accept an IANA region id spelled exactly as the JDK lists it, and nothing else. A
raw offset (`+03:00`, `UTC+3`, `GMT+3`) is refused with `422 invalid_operation` and the detail
`timezone must be an IANA time-zone id, for example Africa/Nairobi.` (the setting keeps its own
detail). `ZoneId.of` parses an offset, but PostgreSQL reads `AT TIME ZONE '+03:00'` with the POSIX
sign, three hours the wrong way, so an offset id dates a row differently in SQL than in Kotlin
(`V18`'s header). `Etc/GMT-3` names the same fixed UTC+3 offset with one meaning in both. Only new
writes are checked; for zones stored earlier, see the next section.

### Time zones stored before the rule

Until #276 the organisation (create and amend) and a branch update accepted anything `ZoneId.of`
parses, raw offsets included, and a branch **create** checked nothing at all. `default_timezone`
has always been held to the JDK's region list, so only `organisation.timezone` and
`branch.timezone` can hold a value the rule now refuses (#331).

**`V37` rewrote the ones with an exact equivalent.** Every organisation and branch zone that spells
a whole-hour offset, in any layout `ZoneId.of` reads, became the IANA id of that same fixed offset:

| Stored (examples) | Now |
|---|---|
| `Z`, `UT`, `+00:00`, `UTC+0`, `-0` | `UTC` |
| `+3`, `+03`, `+0300`, `+03:00`, `+03:00:00`, `UTC+3`, `GMT+03:00`, `UT+03` | `Etc/GMT-3` |
| `-05:00`, `GMT-5` | `Etc/GMT+5` |

The IANA `Etc` names invert the sign, and they run from `Etc/GMT-14` to `Etc/GMT+12`. Same offset,
so every local date the application computes, the business date included, is unchanged, and SQL
now reads the zone the right way. Only `timezone` was written, not `updated_at` or `row_version`.
`V37` never guesses a region: `+03:00` is not necessarily `Africa/Nairobi`, so change it to a
region yourself if you know one.

**What `V37` left is reported at every start.** A minute or second offset (`+05:30`; no `Etc` id
names it), an offset outside the `Etc` range (`+15:00`), and a misspelt or unknown id (only a
branch create could store one) are read as they are. While any remains, each start logs one
`WARN` from `StoredTimeZoneStartupWarning`, after migrations and before traffic:

```text
1 organisation(s) [<id>] and 2 branch(es) [<id>, <id>] store a time zone that is not an IANA
region id (TimeZoneRule, #331). ...
```

It applies the application's own rule, gives at most ten ids per table and never the stored
text. If the database cannot answer, it logs the exception's class name and the boot goes on. To
list every such row (PostgreSQL's zone list and the JDK's are both IANA but not identical, so treat
a hit as a row to look at, not a verdict):

```sql
SELECT 'organisation' AS kind, id, timezone FROM organisation
WHERE timezone NOT IN (SELECT name FROM pg_timezone_names)
UNION ALL
SELECT 'branch', id, timezone FROM branch
WHERE timezone NOT IN (SELECT name FROM pg_timezone_names);
```

**Fixing one.** Choose a region whose current offset matches the stored one (`Asia/Kolkata` for
`+05:30`) unless the stored zone was simply wrong. The organisation's zone decides the business
date, so a different offset moves "today" for that tenant.

- **A `DRAFT` or `ACTIVE` branch:** `PATCH /api/v1/branches/{id}` with a `timezone`, which needs
  `branch.update` and is audited.
- **A draft organisation:** amend the draft with a `timezone`.
- **Anything else** (an organisation past its draft, or a branch that is pending, suspended or
  closed): no route changes it, so an operator runs
  `UPDATE organisation SET timezone = '<region>' WHERE id = '<id>'` (or `branch`), one row, in a
  transaction. SQL writes no audit row, so record the change where your change control requires
  it.

The `WARN` stops at the next start once nothing is left.

## The base currency is a read-only mirror

`base_currency` shows the organisation's `base_currency_code`, the column the ledger reads for every
journal line. The setting is not a second copy that can be changed:

- `GetTenantSetting` and `ListTenantSettings` report the column's value. A row stored under the key
  is ignored.
- `PUT /{key}` and `DELETE /{key}` for `base_currency` answer `422 invalid_operation` with the
  detail `base_currency is derived from the organisation's base currency and cannot be changed
  here.` The refusal comes after the caller's permission check and before any value check, so
  nothing is stored, audited or published.
- The column is written only at draft creation and draft amendment, and an amendment is refused
  unless the organisation is a `DRAFT`. A journal can be posted only once the organisation has left
  `DRAFT`, so after a posting no route reaches the column and the base currency is frozen. See
  [accounting foundation](../architecture/accounting-foundation.md), "The functional currency is
  frozen once the tenant has posted".
- On draft creation, `initial_settings.base_currency` is accepted only when it equals
  `base_currency_code` after canonicalisation. A different currency is `422 invalid_operation`.
  An equal value is accepted and not stored: the organisation's column carries it.

## Setup values at draft creation and amendment

The setup values a tenant draft takes: `initial_settings` is set on create only, and
`business_date` can be set on create or amend:

- `initial_settings` is a create input. A draft amend with a non-empty `initial_settings` is
  `422 invalid_operation`; an empty `{}` is accepted and changes nothing. Later changes to a
  setting go through `PUT /{key}`.
- `business_date` sets the date the tenant opens on, on create or on an amend (#271). An absent key
  or an explicit `null` changes nothing. A draft that never names a date has none until approval
  derives it from the timezone the tenant then has, so a timezone amended on the draft needs no
  business date; a date named is kept as stated. Drafts created before #271 were seeded a derived
  date at create: amend them with `business_date` if their timezone changed.
- A refused amend writes nothing: the draft, its administrator, its settings and the audit log are
  as they were.

The amend's `admin` block is optional. An amend without it leaves the stored administrator draft
alone. See the [foundation API contract](../api/foundation-api.md#amend-tenant-draft).

## Effective dating

Settings are never overwritten destructively. `OrganisationSettingsStore` serializes writes for
one `(organisation_id, key)`, closes the currently-effective row by setting `effective_to`, and
inserts a new row with the catalog value type and sensitivity metadata.

`DeactivateTenantSetting` also closes the currently-effective row, but inserts no replacement.
The key then has no current stored value. A later `CreateOrUpdateTenantSetting` can make the
setting effective again.

## Permissions

Only active organisations can be changed.

Normal tenant settings require `settings.update` scoped to the target organisation. `base_currency`
is not writable through them (see above):

- `default_timezone` (see "The default time zone")
- `require_maker_checker_for_user_invites`
- `require_maker_checker_for_branch_creation`
- `require_maker_checker_for_period_close`
- `business_date_auto_advance_enabled`: storing `true` also needs `business_date.advance` (#277),
  since it hands that act to the platform; `false` and `DELETE` need only `settings.update`. The
  scheduled advance it switches on is described in
  [business date](business-date.md#scheduled-advance), and does nothing until the operator sets
  `finaxis.lifecycle.business-date.auto-advance.mode`.

Platform-only settings require `tenant_setting.manage_platform` scoped to the reserved platform
organisation, not to the tenant organisation:

- `audit_retention_days`: an integer from 2555 (seven years, the floor) to 36500 days, refused
  with `422` outside that range (#278). Unset keeps every audit row. Once the operator turns the
  retention job on (`finaxis.audit.retention.mode`), the tenant's routine successful rows older
  than this are deleted, never the amend rows the maker-checker rules read: see
  [audit logging](../architecture/audit-logging.md), "The retention job"

The permission check is dependency-inverted. `lifecycle` defines the `PermissionGuard` port, and
`iam` implements it with `LifecyclePermissionGuardAdapter`, avoiding a direct
`lifecycle -> iam` module dependency.

`GetTenantSetting` and `ListTenantSettings` require `settings.view` scoped to the target
organisation. A read of a platform-only key also requires `tenant_setting.manage_platform` scoped
to the platform organisation, so a single `GET /audit_retention_days` without it is `403`.

`ListTenantSettings` does not refuse a platform-only key to a caller without that permission. It
masks a set value as `***REDACTED***` and reports an unset value as `null`. A mask is applied only
to a value that is present, so an unset key never looks set.

## Sensitivity and redaction

No current catalog setting is sensitive, but the mechanism is implemented and tested. When a
catalog entry is sensitive, `TenantSettingsService` wraps before/after audit values in
`Redacted(...)`, and `AuditService` stores the masked value. Read responses also mask sensitive
current values as `***REDACTED***`.

`GetTenantSetting` and `ListTenantSettings` prefer catalog metadata, but can still read a
stored-only key by falling back to the row's persisted `value_type` and `is_sensitive` metadata.
That fallback keeps historical rows readable after a catalog change.

## Command and query surface

`TenantSettingsService` exposes application-service operations:

- `CreateOrUpdateTenantSetting`: validate the key and value, require the correct permission,
  close the current row, insert a new row and audit.
- `DeactivateTenantSetting`: require the same permission, close the current row and
  audit, with no replacement row.
- `GetTenantSetting`: return one current setting view, masking sensitive values.
- `ListTenantSettings`: return all catalog settings plus stored-only current settings, leaving out
  the internal `settings.operational` marker.

These are exposed by `TenantSettingsController` under `/api/v1/tenant/settings`:

| Method | Path | Authorization |
| --- | --- | --- |
| GET | `/` | per-key, inside the service |
| GET | `/{key}` | per-key, inside the service |
| PUT | `/{key}` | per-key, inside the service |
| DELETE | `/{key}` | per-key, inside the service |

Listing is paginated and tenant-filtered. The controller performs no authorization of its own —
`TenantSettingsService.authorize()` resolves the required permission from the setting key, so a
platform-only key is refused to a tenant administrator.

## Audit

Every create/update/deactivate records an audit event with action `settings.update` and resource
type `ORGANISATION_SETTING`. Sensitive before/after values are masked before persistence.

No event is published.

## Deliberately not tenant settings

Keycloak owns authentication and SSO entirely. There is no `keycloak_invite_enabled` setting and
no external-SSO setting in this application. This app is an OAuth2 resource server; it never
manages credentials or IdP configuration.

`max_failed_login_policy_reference` is not a setting. Lockout and failed-login policy belong in
Keycloak.

`application_invite_enabled` is not a setting. Invite transport is Keycloak-owned, not a tenant
toggle in this application.

Branch assignment is a structural invariant, not a toggle. Every operational tenant requires at
least one active branch, so there is no `enforce_branch_assignment_for_login` setting and no
`minimum_active_branches_required` setting.

Login and role gating are permission-code based. Missing permission returns 403; there is no
separate `enforce_role_assignment_for_login` flag.

Outbox retry is platform-level Namastack configuration, not tenant configuration. There is no
`outbox_max_retries` tenant setting.

The reconciliation tolerance is not a tenant setting **yet** (#362). It is
`finaxis.accounting.reconciliation-tolerance`, one deployment-wide value, zero by default and capped
at 1 in code, because a tenant setting is written by a single `settings.update` holder and a
tolerance is how far a control account may disagree with its sub-ledger and still pass: it needs an
approval a single-step setting does not have. The per-tenant version is an approved, versioned,
capped setting with a checker; until it is built, no tenant holder can set a tolerance at all, which
is the safe side. See [the proof sweep](accounting-proof-sweep.md).

# Member Module (E2) Readiness Report

The E2 gate of epic #530 (the SACCO member register, KYC and lifecycle), issue #550.

## Verdict

**Awaiting the owner's sign-off.** This report is evidence, not a decision: it records no GO.

Two things stand between it and a sign-off, whatever the owner decides about the rest:

1. `qualityGate` has not passed on `main` with this work. The last part of #550 is a stack of
   unmerged pull requests (criterion 10).
2. The go-live conditions below are open. None of them is closed by signing off the code.

## Completion criteria of #530

"Met in code" means a test proves the behaviour. It does not mean a production tenant can use it
today. Test class names are under `src/test/kotlin/com/finaxis/platform`.

| # | Criterion | Evidence | Result and limits |
| --- | --- | --- | --- |
| 1 | An applicant is captured, checked, verified, approved and admitted with a member number and the entrance fee posted | `MemberApplicationApiIntegrationTests`, `IdentityVerificationApiIntegrationTests`, `MemberAdmissionApiIntegrationTests`, `MemberEntranceFeeApiIntegrationTests`, `MemberNumberingIntegrationTests` | **Met in code.** A fee needs the tenant's own posting rule and `member_fee_mapping_set_id` ([how](../operations/entrance-fee-posting.md)). Production submits nothing until the pack's KYC values are published (C5) |
| 2 | A duplicate national ID, passport, tax number or phone is refused across live members without decrypting | `uq` on the 32-byte blind index (`V81`); `MemberIdentifierApiIntegrationTests` (`a live identifier is unique per type and released again, email excepted`, passport), `MemberApplicationApiIntegrationTests` (`two members with one identity number cannot both be submitted`), `MemberImportValidationIntegrationTests` | **Met.** Passport and national ID are tested. Phone and tax number rest on the same type-generic index and have no test of their own. Email is exempt by design |
| 3 | A Tanzanian application asks NIDA and TIN; a Kenyan one an ID or passport and a KRA PIN | `MemberApplicationApiIntegrationTests` (`an individual goes from draft to approved under Tanzanian rules`, `... Kenyan rules`, `a Tanzanian application is refused without a tax number`, `... when a passport is its only identity`), `ApplicationRequirementsTests` | **Met in code; blocked in production.** The test rules are supplied by the test: the pack keys are in no published pack version (C5). The numbers are checked by a person, not against NIDA or IPRS (C6) |
| 4 | Nominees total 100%; joint, group and corporate members need signatories | `MemberRelatedPartyApiIntegrationTests` (`submission asks for a next of kin and shares of exactly one hundred`), `MemberApplicationApiIntegrationTests` (`nominee shares that total 99_99 are refused at submission`), `MemberSignatoryApiIntegrationTests`, `MemberApplicationEdgeApiIntegrationTests` | **Met** |
| 5 | Every master-data change needs a checker and is logged with old and new values | `MemberChangeApiIntegrationTests`, the `MemberChangeApproval*` classes, `MemberImporterExclusion` in `MemberImportVerificationApiIntegrationTests` | **Met unless the tenant turned a switch off** (`require_maker_checker_for_member_changes`, and identity verification for a new verifiable number). Personal values are masked in `configuration_change`; the old and new values themselves are in the encrypted change |
| 6 | Expired KYC shows in `MemberStanding`; reminders go in the member's language | `KycReviewApiIntegrationTests` (`an overdue review expires KYC until a second person approves it`), `MemberStandingReaderTests`, `KycReviewDailyIntegrationTests`, `MemberMessagingIntegrationTests` (`a Kiswahili speaker is sent Kiswahili text ...`) | **Met in code.** No review opens until a pack publishes `kyc_refresh_months` (C5), no SMS reaches anyone (C1), and the Kiswahili wording is unreviewed (C3) |
| 7 | An exit waits its notice period and a clearance port; a deceased exit needs a death record | `MemberExitApiIntegrationTests` (`a voluntary exit waits the by-law notice ...`, `an exit takes its evidence and names what is missing`, `with nothing held an exit completes after the notice`), `MemberExitCompletionApiIntegrationTests` (`... once every product has cleared`, refusal `member.exit_evidence_missing`) | **Met.** **Only share capital (`shares`, `ShareExitClearance`) implements `MemberExitClearance`: no savings or loan balance is checked, because no such product exists yet** (C10) |
| 8 | Consent and data-subject requests are recorded and their due dates tracked | `MemberPrivacyApiIntegrationTests`, `MemberErasureApiIntegrationTests` | **Met in code.** `data_subject_response_days` is in no pack version, so an officer states each due date. Nothing sends marketing, and nothing yet would stop it (C7) |
| 9 | A legacy file imports with member numbers kept, through maker-checker | `MemberImportApiIntegrationTests`, `MemberImportApplyIntegrationTests`, `MemberImportValidationIntegrationTests`, `MemberImportVerificationApiIntegrationTests` | **Met.** The second person is switchable (`require_maker_checker_for_member_import`). Holding imported data without a recorded consent needs a lawyer's view (C8) |
| 10 | `qualityGate` passes on `main` | none | **Not met.** See the verdict |

## Criteria of #550

| Criterion | Result |
| --- | --- |
| Every epic completion criterion is ticked with evidence | Criteria 1-9 above, each with its limits. Criterion 10 is **not met** |
| `qualityGate` passes on `main` | **Not met** |
| The owner signs off the epic | **Not met**: awaiting the owner |

## Switch register

Every member decision's second person is a tenant setting, on unless two people turned it off
(ADR 0066, [settings](../operations/tenant-settings.md)). Off, the proposer may decide only with
the approve permission, audited `HIGH` as a self-approval.

`require_maker_checker_for_` followed by: `bylaws`, `employers`, `identity_verification`,
`member_applications`, `member_changes`, `kyc_reviews`, `member_status`,
`member_exit_cancellation`, `member_exit_completion`, `guarantor_forms`, `member_import`,
`member_import_verification`. The three older ones (`user_invites`, `branch_creation`,
`period_close`, the last off by default) take the same two-person turn-off.

**Erasing a person's data has no switch**: it always needs a second person (owner decision 57).

**SASRA 12.a warning (owner decision 56).** SASRA 12.a asks for two people on every change to a
member's master data. `require_maker_checker_for_member_changes` can be turned off by any tenant,
a SASRA-regulated one included; the setting's text warns, and nothing else stops it. **Revisit a
per-market lock before a SASRA society goes live.**

## Privacy check

`member.adapter.inbound.web.MemberPrivacySweepIntegrationTests` gives distinctive values to names,
date and place of birth, occupation, addresses, identity, tax and phone numbers, email, relatives
and nominees, payroll numbers, the payment reference, typed confirmations and every reason, and
drives them through application, refusals, admission, changes, KYC review, suspension, privacy
requests, erasure, exits and two imports, and through share reversals, transfers and offsets with
their typed reasons, with the job server running and the email provider failing with an error that
repeats the address. It then searches every table of `public` and
`platform_runtime` as text (and as the hex of its bytes), the meter names and tags, and the logs.

It found **one copy that erasure does not reach** (below) and no other leak:

- None of the values is in `audit_event`, `configuration_change`, `member_transition_log`,
  `api_idempotency_record`, `notification_dispatch`, `outbox_record`, `jobrunr_jobs`, the meters or
  the captured logs, **except the reasons typed for share reversals, transfers and offsets**: those
  routes answer with the reason, and `api_idempotency_record` keeps the answer to replay it until it
  expires (`finaxis.api.idempotency.retention`, 24 hours by default), erasure or not. The test pins
  exactly this.
- Date of birth, identity and tax numbers, phones, email, payroll numbers and relatives' contacts
  and numbers are in no table as text.
- The test fails when a value is planted in an audit row (as text and as bytes), a log line and a
  meter tag.

**Kept as text by design** (the test fails on any other table or value):

| Table | Holds |
| --- | --- |
| `member`, `member_person`, `member_address` | names, birthplace, occupation, address, the latest status reason |
| `member_related_party` | names of next of kin and nominees |
| `member_document` | the payment reference |
| `member_transition_reason`, `member_status_request`, `member_revision`, `member_exit`, `data_subject_request` | the reason of a decision; the expulsion's resolution reference |
| `share_movement`, `share_reversal`, `share_transfer`, `share_offset` | the reason of a reversal, transfer or offset, and of its decision |

The erasure eraser of each removes or overwrites its own (`MemberErasureApiIntegrationTests`; for
the share tables the sweep runs `JooqSharePersonalData` and searches them again).
Reasons are free text, so staff can type anything into them.

**Limits of the check.** Logs are searched at the test's configured levels: a `DEBUG` SQL or web log
would print values. Not searched: exported traces and error reports, Redis, the object store (files
are encrypted) and anything in front of the application, such as a proxy's logs. A late exit
cancellation that is rejected (`member_exit_dropped_cancellation`) is not driven; its export and
erasure are covered by `MemberExitApiIntegrationTests`. Of the share flows, opening balances and
dividends are not driven.

## Design re-read

ADR 0062 and `docs/database/member-erd.md` against the merged migrations, `V76`-`V98` and the
stack's `V109`-`V111` (`V99`-`V108`, merged while the stack waited, were not part of it). This was a
check of table names, migration numbers and the second-actor rules, **not a column-by-column
re-read**. Every member table is named in the ERD. Drift fixed here: the ERD's "at most one
migration each" (#547 took `V93`, `V95`, `V97`; #549 `V96`, `V98`; #550 `V92`, `V109`-`V111`) and
two missing switches in the settings list. One wrong number cannot be fixed: the header of the
applied `V97` says "V97 (#549)" where it means `V96`, and an applied migration is never edited.

## Go-live conditions (all open)

| # | Condition |
| --- | --- |
| C1 | **No production SMS provider** (#800): no member receives a text, and acknowledgements work by signed form only |
| C2 | **Uploaded documents are not scanned for malware** (#725) |
| C3 | **The Kiswahili wording has had no fluent review** (owner decision 42) |
| C4 | **Retention periods are unconfirmed** against law (seven years after exit, one for a rejected applicant; `member_exited_retention_years` has no default and the system never erases by itself) |
| C5 | **Most E2 KYC pack values are in no pack version** (`member_tax_identifier_required`, `individual_required_documents`, `entity_required_identifiers`, `kyc_refresh_months`, `data_subject_response_days`): platform people publish them ([how](../operations/publish-member-kyc-keys.md)). The exception is `entity_required_documents`: `V100` publishes it for the two Kenyan packs, with `ADMISSION_PERMISSION` only |
| C6 | **No NIDA or IPRS check** (#774): identity is verified by a person against a document |
| C7 | **Marketing consent is recorded and not enforced** (#799): no marketing send exists to ask it |
| C8 | **A lawyer's view on holding imported members' data** before their consent is collected (owner decision 51) |
| C9 | **By-law legal limits are published for Kenya only** (#814, #821): `V100` seeds `max_exit_notice_days` and `min_dormancy_months` for both Kenyan packs, from a date it works out when it runs (2027-01-02 at the earliest), and leaves with a `WARNING` a pack it cannot extend. The Tanzanian packs state neither. The Kenyan regulations were read as first made; later amendments are unchecked ([how](../operations/publish-bylaw-limits.md)) |
| C10 | **Only share capital implements `MemberExitClearance`** (#561: an exit waits while shares are held, or a share request or opening is pending): no savings or loan product exists, so no other balance is checked. **No product implements `MemberActivity` or `GuarantorCheck`**: no member becomes dormant, and guarantor eligibility judges only the member's standing |
| C11 | **No gate run on the merged `main`** (criterion 10) |
| C12 | The conditions of the [accounting](accounting-readiness-report.md) and [regulatory](regulatory-readiness-report.md) reports that are still open |

## Later

Remove the deprecated `member_number` field of the staff membership API after one release (#533,
ADR 0040). Not done here.

## Verified at

The pull request that adds this report records what was run on its head: scoped tests (the
`member`, `lifecycle`, `segregation`, `foundation` and architecture tests) and `staticAnalysis`,
**not** the full `qualityGate`.

## Owner sign-off

| Field | Value |
| --- | --- |
| Decision | *awaiting the owner* |
| Date | |
| Conditions accepted as open | |

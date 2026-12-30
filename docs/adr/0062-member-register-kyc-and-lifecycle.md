# ADR 0062: The SACCO Member Register, KYC And Lifecycle

## Status

**Accepted** (2026-12-23, #531, epic #530). Decisions D1-D15, workflows W1-W7 and the seven open
decisions (option A each) were signed off by the owner on 2026-12-17 in the epic and are recorded
here unchanged, except where a design point below amends one and says so. The design points P1-P15
come from checking the epic against the code and were reviewed by an Opus design advisor. The owner
approved them, with the recommended option of every owner decision, on 2026-12-23. #532 has built
the module, the register schema (`V76`), the state machine and the member number.

The column-level design is [the member schema](../database/member-erd.md), which every E2 migration
implements. ADR numbers and migration numbers are taken at merge: E1 (#516) holds ADR 0061 and
`V69`-`V75`.

Date: 2026-12-23

Builds on: ADR 0004 (event pipeline), ADR 0030 (gated reads, mutation implies view), ADR 0031
(audit rows), ADR 0040 (staff member number), ADR 0060 (regulatory packs and `RegulatoryPolicy`).

## Context

The platform has no SACCO member. Its "membership" is a staff user's access to a tenant. Shares,
deposits and loans (E3-E6) need a member record that lasts from application to exit, with one member
number (SASRA 4.1.1.a, TCDC Membership i-iv).

## Decisions from the epic

| # | Decision |
| --- | --- |
| D1 | A member is not a staff user. A new module, `member`, owns the member. A member may later link to a `user_account`, and never needs one. |
| D2 | One member number in the tenant's format, from a new `SACCO_MEMBER` counter, stored as text. Imports keep legacy numbers. The staff field is `staff_number` in the API. |
| D3 | One aggregate from application to exit. The number is allocated at admission, in that transaction, gapless. A rejected application takes none. |
| D4 | National ID, passport, tax number and phone are encrypted with the tenant data key, with a per-tenant HMAC of the normalised value beside each. A value is unique per type among live identifiers. |
| D5 | The pack defines KYC; by-laws set money and periods. |
| D6 | By-laws are tenant policy versions, effective-dated, maker-checker, read through `SocietyPolicy`. |
| D7 | Documents live in an S3-compatible object store behind a port, encrypted with the tenant key; the database holds metadata and a SHA-256. |
| D8 | Verification is a port with evidence: `MANUAL` always available; NIDA and IPRS later. Source, outcome and reference are stored, never the raw response. |
| D9 | Every master-data change needs maker-checker (SASRA 12.a), with old and new values in the change log, masked where sensitive. |
| D10 | Products call `MemberStanding`; they never query member tables. |
| D11 | An exit waits out the notice period and asks each product through `MemberExitClearance`. |
| D12 | E2 offers `GuarantorEligibility` and a member acknowledgement; E6 owns the guarantee. |
| D13 | Notifications use the member's language; SMS and email go through ports, one provider per market. |
| D14 | Consent is append-only. Erasure pseudonymises after the financial retention period; financial records stay. |
| D15 | Module `member` (BIAN: Party Reference Data Directory and Party Lifecycle Management, both adapted). Permission block `43000000-`. Document store and notification ports live in `common`. |

## Design points

Each states what the code does today and the choice this record is drawn to, with the options not
taken.

### P1. The blind-index key

`TenantDataCipher` encrypts and decrypts; it derives no MAC key. Each tenant gets a random index
key, stored sealed by the tenant's own data key (`index_key_enc`) and registered as a
`TenantCiphertextSource`, so a data-key rotation re-seals the same key and no index changes. It is
created on first use. `common::data-keys` exposes one `mac(org, context, value)` port; the
identifier type is part of the MAC input. Not taken: deriving from the data key (duplicates slip in
during a re-key); wrapping by the key-encryption key (its binding would let an index key and a data
key be swapped); one deployment secret (one leak exposes every tenant).

### P2. Documents (amends D7 and #535)

The cipher is byte-array only, and the HTTP layer buffers every mutation body. Each object gets a
random key, stored sealed by the tenant data key; the object is encrypted in one AES-256-GCM
operation and written with one PutObject. Documents are capped at 5 MiB. A rotation re-seals one
small value. Not taken: a streaming AEAD library with multipart upload (#535's "streamed, not
buffered whole" is withdrawn); server-side encryption (breaks D7 and ties us to one store). The
store is S3-compatible through the AWS SDK with configurable endpoint, region, path style and
checksum behaviour: SeaweedFS for development and tests (not MinIO), and any S3-compatible store in
production, each proven by a smoke run first. The stored hash is of the ciphertext.

As built (#535, owner-approved amendments): `stored_object.status` is `PENDING`, `STORED`,
`PURGING` or `PURGED`. A purge request marks the row `PURGING` and destroys the object's key in the
same transaction (`object_key_enc` is overwritten with a sealed empty string), so the bytes are
unreadable before the job deletes them. A document is not scanned for malware; that is a follow-up
(#725). The routes and their permissions belong to the member work that uses the store.

Uploads need changes to today's request handling, built in #535: a raw-body route with its own
size limit (the idempotency filter caps bodies at 1 MiB and hashes them as JSON). The object's
metadata row commits as `PENDING` before the upload and is marked `STORED` after it; a job purges
stale `PENDING` rows, so a rollback leaves no untracked object.

### P3. KYC pack keys

The only identity key is `member_identity_document`, a single value no pack holds. E2 adds, using
existing value types:

| Key | Type | Proposed Tanzania | Proposed Kenya | When a pack lacks it |
| --- | --- | --- | --- | --- |
| `member_identity_document` (now a list, any one of) | `ENUM` list | `NATIONAL_ID` | `NATIONAL_ID`, `PASSPORT` | Submission refused |
| `member_tax_identifier_required` | `BOOLEAN` | `true` | `true` | Submission refused |
| `identity_verification_source` | `ENUM` | `NIDA` | `IPRS` | `MANUAL` |
| `individual_required_documents` | `ENUM` list | `PHOTO`, `ID_SCAN`, `PROOF_OF_PAYMENT` | `PHOTO`, `SIGNATURE`, `ID_SCAN` | Submission refused |
| `entity_required_documents` | `ENUM` list | `REGISTRATION_CERTIFICATE`, `MANDATE`, `ADMISSION_PERMISSION` | same | Submission refused |
| `entity_required_identifiers` | `ENUM` list | `REGISTRATION_NUMBER`, `TAX_ID` | same | Submission refused |
| `kyc_refresh_months` | `INTEGER` | none proposed | none proposed | No due dates |
| `data_subject_response_days` | `INTEGER` | none proposed | none proposed | Officer sets the date |

No key is "required" by the catalogue for a licence class; submission fails closed instead. Values
are published as a new pack version through the platform lifecycle (ADR 0060: two platform people),
cited as `owner decision dd-MM-yyyy` for the identity and document keys, which amends ADR 0060 Q3's
list of identity parameters. Version 2 starts 2027-01-01, so the KYC version takes effect on
**2027-01-02 at the earliest**, and after every bound tenant's business date. Not taken: seeding by
migration as `V66` did (bypasses the second person); by-laws (breaks D5).

`ADMISSION_PERMISSION` (added 25-12-2026, owner decision, `V99`) is the permission that lets a group
or company join: the Registrar's in Tanzania (Act s.49(1)), the general meeting's in Kenya
(Cap. 490 s.16). It is one document type with one meaning, and the pack says whether a market asks
for it, so no code names a country. Submission refuses a group or company without it
(`member.document_required`). It is a condition of joining only: a member admitted before the pack
asked for it is not asked at a KYC review, and its expiry does not end KYC currency. A joint member
is not a body of persons in this sense and is not asked.

`PROOF_OF_PAYMENT` in `individual_required_documents` does not itself require anything: in either
market a proof of payment is asked for only when the by-law entrance fee is above zero
(`member.payment_proof_required`).

**The owner confirmed these values (O1). They come from the epic's market table, and none is
verified against a legal text.**

### P4. Identifiers are live from `SUBMITTED` (amends #543)

Return, rejection, withdrawal and exit clear them, so the unique index refuses a second
application whatever the timing. Uniqueness covers national ID, passport, tax and registration
numbers and **phone**; email is not unique. A joint member holds no phone or tax number of its own;
its signatories do. Relatives' numbers sit in `contact_enc`.

### P5. Admission before the fee can post (#544 waits on E1 #518)

`member` declares a `MemberAdmissionFee` port. With no provider, admission is refused when the
by-law entrance fee on the admission business date is above zero, **and when no by-law version is
in force**; it proceeds when the fee is zero. #544 is the provider: see "As built (#544)".

**Amended (owner decision 33).** The fee is not the one in force on the admission business date but
that of the by-law version the application was last submitted under, which the `SUBMIT` log row
records: what submission asked proof of is what is charged. By-laws must still be in force on the
admission date, and still admit the member type.

### P6. Notifications

`common` declares `MemberMessaging` (send by event code and recipient) and `RecipientDirectory`
(resolve a recipient to language, address and parameters at send time). `notifications` implements
the first and owns both tables; `member` implements the second. Transitions reach it through the
outbox (ADR 0063); reminders and acknowledgement codes call the port. A recipient is a kind
(`MEMBER`, `RELATED_PARTY`) and an id with no foreign key, plus an optional subject id. Job
arguments carry ids only. An SMS acknowledgement code is minted inside the send job: `member`
stores only its MAC and returns the code in memory; a retry mints a new one.

As decided for #536 (owner-approved; amends P6 and W7):

1. A dispatch's `template_id` and `language` are resolved at send time, so both are nullable and
   updatable, and required once the status is `SENT`. A dispatch may also end `SKIPPED`, and a
   template has an `active` flag: an inactive tenant override is ignored, so the platform default
   is sent again. A tenant cannot switch a message off (owner decision: keep this behaviour).
2. A dispatch is saved `PENDING` in the caller's transaction and queued through the outbox of
   [ADR 0063](0063-in-process-outbox-dispatch-and-failure-model.md): a typed event with ids only,
   an outbox handler and a JobRunr job. There is no private outbox and no sweep. This replaces the
   earlier decision (a `PENDING` row recovered by a sweep, owner-approved 2026-12-23).
3. A message goes by SMS, and also by email when an address is held. Verification codes go by SMS
   only.
4. A send is retried by ADR 0063's policy for external calls, about three days, after which the
   dispatch is `FAILED`. This replaces "11 attempts" (owner-approved 2026-12-23).
5. A send is retried when its outcome is unknown.
6. Production must state the SMS setting, with no default; `NONE` is allowed. With `NONE`, or with
   email disabled, a dispatch on that channel ends `SKIPPED` (`CHANNEL_OFF`) on its first attempt,
   with no retry.
7. One person edits a tenant's templates; each edit is recorded in the configuration change log.
8. A `FAILED` dispatch is sent again by running its failed job again with the audited routes of
   ADR 0063 (decision 13, `/api/v1/platform/failed-jobs`, job kind `SendMemberMessage`).

The default wording needs a fluent Kiswahili reader before it is merged; a rejection gives no
reason.

### P7. Member numbers

Three tenant settings (`member_number_prefix`, `member_number_padding`,
`member_number_includes_branch_code`), read at admission. `ReferenceSequences` gains a
forward-only `advanceTo`, which moves past only those legacy numbers that parse under the tenant's
current format; admission skips any number already taken.

### P8. Encrypted columns

`_enc` columns are `TEXT` envelopes, not `bytea` or `jsonb`. No separate `key_version` column: the
envelope carries it. The cipher context binds table, column **and row id**, so an envelope cannot
be moved between rows. Each new store is added to the cipher caller rule.

### P9. Staff number (#533)

API rename only, both names for one release; no migration.

### P10. BIAN mapping

The landscape map follows D15, replacing its planned "Customer Relationship Management".

### P11. Personal data stays out of permanent records

- **Audit:** one `member` audit-command class with an allow-list of metadata keys (ids, codes,
  counts, dates), no reason, before or after, enforced by an ArchUnit rule (ADR 0007, #366).
- **Change log:** `configuration_change` is append-only and read under `config_change.view`, so
  every personal column is masked there, names and addresses included. Old and new values live
  together in the encrypted, erasable `member_revision` payload, which still meets D9.
- **Idempotency store:** it keeps response bodies for 24 hours, so member mutations answer with
  id, status and `row_version` only.
- **URLs:** identifier search is a `POST` with a body, never a query string. That `POST` is a read,
  marked `@BodyCarriedRead` (#537): it keeps no idempotency record or response, and every rule for a
  read applies to it.
- **Identifier searches are audited** (owner decision, #537): each search by identifier writes one
  `member.identifier_search` row in a transaction of its own, with the actor, the identifier type and
  the hit count, never the value or its index. This is an explicit exception to "a body-carried
  read never changes state": it answers who looked a person up by national ID or phone number. Name
  and number searches write nothing. If the row cannot be written, the search fails.
- **Request fingerprint** (owner decision, #537): the stored idempotency request hash is an
  HMAC-SHA256 under the deployment secret `finaxis.api.idempotency.fingerprint-secret`, on every
  idempotent route, so a body holding a phone or ID number cannot be searched in the table. There is
  no default in production. A retry spanning the deployment, or a key change, is a `409`
  `idempotency_key_reused` until the record expires. The actor fingerprint is unchanged.
- **Identifier formats** (owner decision, #537): checked for general shape only; no pack key
  defines a country's format.
- **Accepted residual:** names, addresses, place of birth, occupation and related-party names are
  stored in plaintext; name search needs them, and D4 does not list them.

### P12. Pack and by-law access

`member` reads pack values only through `regulatory::policy` and names no market or pack code.
Only #544 posts to the ledger; the E0 sign-off condition applies before production use.

### P13. By-laws (amends D6's shape, not its rule)

A by-law version is proposed whole, then approved, rejected or withdrawn, and superseded by the
next, as `V53` and `V63` do; no draft, submit or parameter revision. Its values are unchangeable by
grant. `SocietyPolicy` and the tables live in `member`, in their own package behind a named
interface.

**The pack bounds a value (amended, owner decision 25-12-2026; first deferred).** A by-law may be
stricter than its market's law, never looser. The limits are pack keys, so a change of law is a new
pack version, not code: `max_exit_notice_days` and `min_dormancy_months`, with no pack value meaning
no limit.

- A proposal beyond the limit in force on its start date is refused
  (`422 member.bylaw_beyond_legal_limit`), and is checked again at approval.
- A version the law overtakes later **keeps the text the society adopted** and is flagged in
  `legal_limit_breaches` until the society amends it. Meanwhile `SocietyPolicy.forTenant` returns
  the legal limit in force on the date asked for, so an earlier date is never recalculated.
- `SocietyPolicy.version` returns the values as adopted: a version alone names no date.
- The entrance fee and the member types have no limit key. No text read caps the fee. Both markets
  let a company or a group join only with a permission (Tanzania's Registrar, Act s.49(1); a general
  meeting in Kenya, Cap. 490 s.16), which belongs to one applicant and is not a by-law value: it is
  the document `ADMISSION_PERMISSION` (P3).
- `V100` seeds both limits, and `ADMISSION_PERMISSION`, for the two Kenyan packs (ADR 0060 Q19).
  Tanzania leaves both limits to the by-laws.
- `share_buildup_months` (#560, ADR 0064 S8) is the third limit: the most months a by-law may give a
  member to pay the minimum shares in full. `V100` does not seed it: Kenya has none.

### P14. Module boundaries

`member` declares ports for permissions, business date, branch and tenant settings; `iam` and
`lifecycle` implement them, as for `accounting` and `regulatory`. `member` depends on neither.

### P15. Maker-checker and erasure

- Amend and submit are **author-only**, so a third person cannot edit and then approve. A stranded
  draft is withdrawn and recaptured.
- Employer changes hold `proposed_name` and `proposed_check_off_code` until approved. A
  deactivation or reactivation also needs a second person and waits in `proposed_status` (#540).
  Employer and by-law decisions have their own switches (ADR 0066, #550:
  `require_maker_checker_for_employers` and `..._bylaws`, on by default): off, the proposer may
  approve or reject if they hold the approve permission, audited `HIGH` as a self-approval.
  The proposer alone may withdraw what waits (`employer.withdraw`, another person refused and
  audited): the employer stays as it was, and a withdrawn registration is `WITHDRAWN`, which frees
  its code.
  A payroll
  number gets a blind index; per employer no two employments that are not removed may hold it on
  the same day, a future end date included, and it is reusable after they end (#540 then waits on
  #537). An employer carries no branch, so `employer.view` at any branch reads the register.
- `data_subject_request.view` is the data protection officer's permission; no new role.
- Erasure (built in #542; each later table adds its own eraser): `member.erased_at`; `NOT NULL`
  names overwritten with a constant, optional columns nulled, free text blanked; `value_enc`
  replaced by a sealed empty string and `blind_index` by random bytes; documents deleted from the
  store and marked `PURGED`. A verification reference is an opaque provider id, never the
  identifier. A never-admitted applicant has no ledger history, so no financial retention wait.

### P16. Related parties (#539, owner-decided 2026-12-24)

A nominee records a name, relationship, contact, share, date of birth, a guardian's name and
contact when under 18, and an identification number with its type (national ID, passport or birth
certificate) where available: wanted, not enforced. Contacts, dates of birth (as a member's own)
and identification numbers are encrypted; contacts and numbers are masked for everyone but the
draft's author. An individual needs at least one next of kin to submit; nominees are optional and,
when any exists, total exactly 100.00. A draft may be saved incomplete, never above 100.00.
Guardian names are plaintext, as other related-party names are (P11).

### As built (#538): three owner decisions on verification

1. **The verifier types the number** from the document. The server normalises it and compares blind
   indexes; a mismatch refuses `VERIFIED` (audited `DENIED`, never the value) and `NOT_VERIFIED`
   stays possible. No stored value is opened, and reads stay masked. Not taken: showing the officer
   the stored number to compare by eye (every verifier would read every identifier).
2. **The maker does not verify.** Whoever captured or submitted the application may not verify it
   (refused and audited `DENIED`), unless the tenant switched that off
   (`require_maker_checker_for_identity_verification`, ADR 0066, #550), when their check is
   audited `HIGH` as a self-approval. Return, reject, approve and admit have their own switch,
   `require_maker_checker_for_member_applications`. Both are on by default, and permissions,
   states and checks are unchanged.
3. **Only the matching document.** A national ID is checked against an ID card, a passport number
   against a passport, a tax number against a tax certificate and a registration number against a
   registration certificate; any other pair is refused (422 `member.document_not_matching`) before
   the number is compared, whatever the outcome, because a check cannot be corrected.

### Joint, group and corporate members (#541, owner decisions of 2026-12-24)

- A joint member is two or more admitted members as holders (its signatories) and a signed mandate,
  with no registration or tax number. A group or company needs both numbers; an unregistered group
  cannot join.
- A signatory who leaves is a warning; the member is blocked only when too few remain for the
  signing rule.
- Defaults taken: signatories are individual members, every one `ACTIVE` at submission; at
  admission only those who still sign are counted, and it is refused only when too few remain; the
  fewest is `ANY_ONE` 1, `ANY_TWO` 2, `ALL` 1, and 2 for a joint member; `ACTIVE`
  and `DORMANT` signatories count, `SUSPENDED`, `EXITING` and `EXITED` do not; company beneficial
  owners are not recorded; the by-laws list the types admitted, and with none in force only an
  individual is captured.
- Accepted: the signatories of a member show each one's status to anyone who may view that member,
  a signatory of a branch they cannot view included, so that the warning can be acted on. That
  signatory's name and member number stay hidden.
- A person's record also lists whom they sign for (`GET .../mandates`), so that staff see which
  groups and companies a suspended or leaving person signs for. It names only members of branches
  the reader may view.

### As built (#542): consent and data-subject requests

Owner decisions of 2026-12-24, amending D14, P15, the code sets and the catalogue below.

- A consent records who, when, how (`SIGNED_FORM`, `IN_PERSON`, `SMS`) and the wording's version;
  no record means no. A withdrawal is recorded, stops optional uses at once and opens a
  `CONSENT_WITHDRAWAL` case for the data protection officer; membership continues.
- A request is `OPEN`, `COMPLETED` or `REFUSED`; there is no `IN_PROGRESS`. `due_on` comes from
  `data_subject_response_days`, else the officer states it; a withdrawal's case may have none.
- Erasure is a request and a second person's approval, under a fourth permission,
  `data_subject_request.approve`, so the approval can be granted apart from the casework.
- A draft, rejected or withdrawn applicant is erased at once on request; an application in progress
  is withdrawn or rejected first; a former member waits `member_exited_retention_years` (7-100, no
  default); a current member is refused. The system lists expired records and erases none itself.
- The approver sees the member's name, number and status and retypes the number (the name for an
  applicant without one); a mismatch is refused and audited without the value. Erasure closes the
  member's other open requests.
- Accepted: an erased person's employment rows keep `employer_id`, `from_date` and `to_date`; only
  the payroll number and its index are nulled.
- An access export holds everything still held, ended and replaced records marked, with other
  people's contacts and identification numbers masked. One officer exports, only while the request
  is open, under its own rate limit.
- A request from someone who is not a member is handled outside the system for now.

### Member documents (#543a)

- `member_document` (`V87`) names one `stored_object` per row. The bytes are the request body of
  `POST .../documents/{document_type}` (no multipart), at most 5 MiB, under the member's
  `row_version`, so uploads run one after another.
- A photo or signature opens with `member.view`. Every other type also needs
  `member_document.view`, and each opening writes a `member.document_view` audit row before the
  bytes leave; a row that cannot be written fails the read.
- The list shows a payment reference only to the member's author and to holders of
  `member_document.view`; expiry dates are shown to every `member.view` holder.
- In a draft a replaced or removed file is destroyed. After submission nothing changes a file.

### Member standing (#546a)

- `MemberStandings` is the port products ask (D10). `of` reads one snapshot; `lockForAct`, for an
  act that depends on the answer, holds the member row, the signatories' rows and the business date.
  It asks no permission and decides nothing; an unknown member is no answer.
- A product is told `NOT_ADMITTED`, `ACTIVE`, `DORMANT`, `SUSPENDED`, `EXITING` or `EXITED`; an
  application's states stay inside the module. `NOT_ACTIVE` accompanies every status but `ACTIVE`,
  so a product that checks only it fails safe.
- KYC is computed as it is read, on the business date: not current from the day after a current
  identity number, identity scan, registration certificate or mandate expires (owner decision: with
  no review interval set, an expired ID still counts), and not current with no business date. A
  photo, a signature and a proof of payment do not count.
- `SIGNATORIES_INSUFFICIENT` is the owner's #541 rule: too few signatories can still sign.
- `GET /api/v1/members/{member_id}/standing` answers it under `member.view`, target-aware. The
  review interval and `kyc_due_on` come with `kyc_review`.

### As built (#543b): submission, review and approval

- Submission runs its checks as functions over member data (#545 and #546 reuse them), in a fixed
  order, and refuses with the first unmet one; `readiness` runs the same checks and reports all.
- The approver does not retype an identity number on a new application (decision 26): approval
  re-checks only that numbers are verified, nothing has expired and the home branch is active. It
  does not re-run consent, documents or related parties.
- Proof of payment with its reference is required, for every member type, whenever the entrance fee
  in force is above zero, whatever the pack lists (decision 25). The `SUBMIT` log row records the
  by-law version.
- Expired means the date is before the business date; any expired identifier or current document
  refuses, required or not. A person born on 29 February is an adult on 28 February of a common year.
- The latest reason is kept on `member.status_reason`; it stays on the row after resubmission and
  is shown only for a draft, rejected or withdrawn member. Each history entry keeps its own reason
  in `member_transition_reason` (`V90`, owner decision, superseding "latest only"): beside the
  append-only log and never in it or in `audit_event`, exported, and nulled by erasure.
  **Deploy note:** during the rolling deploy of `V90` approve no erasure until every instance of
  the previous release is gone (such an instance clears `member.status_reason` but not this
  table). Afterwards this must return no row:

  ```sql
  SELECT r.organisation_id, r.member_id, r.id
  FROM public.member_transition_reason r
  JOIN public.member m ON m.organisation_id = r.organisation_id AND m.id = r.member_id
  WHERE r.reason IS NOT NULL AND m.erased_at IS NOT NULL;
  ```
- `decided_by` is who last returned, rejected or approved since the latest submission. A queue of
  submitted, reviewed or approved applications is listed oldest submission first.

### As built (#543c): admission

- `admit` is one transaction that a caller may own (#544 posts the fee in it). Locks, in order: the
  member row, the business date, the signatories' member rows (shared), the `SACCO_MEMBER` counter.
- It checks the second person, the state, the branch, consent, the by-laws and the signatories
  again. It does **not** check identity verification or the expiry of numbers and documents again:
  approval did, and an expiry after it shows in the member's standing as `KYC_EXPIRED`.
- The `ADMIT` log row records the by-law version and, once a fee is posted, its journal.
- A fee above zero with no provider refused before a number was taken, until #544 added one.
- Requiring the admitting officer to work in the member's branch when a fee is charged
  (decision 38) is #544's, with the fee.

### As built (#545b): proposing a change to an admitted member

- One `member_revision` holds several sections (`sections`), each a full replacement; one pending
  change per member. `ACTIVE`, `DORMANT`, `SUSPENDED` and `EXITING` members can be changed.
  Proposing changes nothing on the member, and no identifier, payroll number or relative's contact
  is shown to a reader other than the proposer of the pending change.
- A move of home branch needs `member.capture` at both branches to propose and
  `member_change.approve` at both to reject.
- Files are attached only to a change that declared `DOCUMENTS`, by its proposer, as `PROPOSED`
  documents outside the member's list; withdrawal and rejection destroy them. Every type but proof
  of payment and death record is attachable, at most five per type, and a photo or signature
  replaces the proposed one.
- A route the plan did not list reads a proposed file, gated, rate-limited and audited as a
  member's document is.
- Approving and applying a change is #545c's, below.
- **Accepted residual risk.** A `member.capture` holder can propose a guessed value and learn
  whether it equals a masked one: by `changed_fields` on their own pending change, or by
  `member.change_empty`. The proposal's `member-change-proposal` rate limit (30 a minute per user)
  slows, but does not stop, this, and like every limit it is fail-open. It leaves a trace: an
  accepted proposal is audited and a `member.change_empty` refusal is a `DENIED` row (ids and
  section names). Every section passes its rules before any equality is answered, so one
  section's refusal says nothing about another's. A refusal that follows from a section's own
  comparison (an employer that takes no new employments refuses only an entry not already held)
  is not audited.
- Erasing a member also blanks their role in every change that names them as a signatory, which
  moves that change's `row_version`.
- An access export also holds the member's role on each side of other members' changes that name
  them as a signatory, whatever became of the change (`signatory_changes`); the rest of the change,
  its reason included, is the other member's. The values are sealed, so the export opens every
  change with signatories in the tenant, as an erasure does.

### As built (#545c): approving a change

- `POST .../changes/{change_id}/approve` is one transaction at the default isolation. Lock order:
  the member, the member rows of its current and proposed signatories (`FOR SHARE`, id order), the
  change, then the business date, employers and identifiers. Erasing a signatory locks their row
  before the changes that name them. It refuses when the
  member no longer holds the change's **old values** (per section; the member's version is not
  compared), then applies through the appliers a draft uses, and runs the submission rules on the
  result for the sections touched only. Any refusal writes nothing.
- The approver types again every national ID, passport, tax number, registration number and phone
  the change writes, including one whose expiry date alone changed (its row is new). A typed
  official number is a `MANUAL` verification by the approver.
- **The second person is the tenant's switch** (ADR 0066, #550,
  `require_maker_checker_for_member_changes`, on by default): off, the proposer may approve or
  reject with `member_change.approve`, audited `HIGH` as a self-approval; retyping, evidence,
  drift and completeness checks are unchanged. A self-approval that adds a number a document
  proves verifies it, so it also needs the identity-verification switch off
  (`member.verifier_is_maker` otherwise). SASRA 12.a asks for two people on every master-data
  change, so a SASRA-regulated society should leave the switch on.
- Files required in the same change: ID scan, registration certificate, mandate, and the member's
  signed form for a nominee, beneficiary or phone change. Nothing is purged on approval.
- **The proposer names what each file replaces** (owner decision), with `replaces` on the upload:
  current documents of the same member and type. Approval supersedes those, and the current photo
  or signature when a new one is attached, and **nothing else**; a superseded file is kept. So a
  new passport scan leaves national ID scans current, and an **expired scan left unnamed stays
  current and KYC stays expired**. The same holds for a mandate, certificate or signed form: they
  accumulate until named. The names are kept in the change's sealed payload (no migration), and the
  change detail shows the approver each file's named documents that are still current, and the
  current photo or signature a new one will supersede.
- An unknown id, another member's, another type's or one no longer current is refused at upload
  (`member.document_replacement_invalid`, which does not say which); one no longer current at
  approval refuses it as `member.change_stale`. A member holds at most five current files of a
  type: an upload that would pass that after approval is refused (`member.document_limit_reached`),
  and approval checks it again, because removing a proposed file also removes what it named.
- An expiry date is judged only on the numbers the change writes, so an already expired one does not
  block an unrelated change. The pack is read only for identifier changes; by-laws are not read.
- The old phone number is told (`member.contact.changed`, SMS) unless the tenant turns
  `member_contact_change_notice_enabled` off; the recipient directory reads the superseded row by
  the dispatch's subject and never the new number.

### As built (#544): the entrance fee

- `LedgerMemberAdmissionFee` is the only member class that reaches accounting. It posts event
  `MEMBER_ENTRANCE_FEE`, fact `ENTRANCE_FEE`, dated `admitted_on`, to the home branch, under the
  tenant's own posting rule. The narrative is "Entrance fee" and the member number.
- The source key is `entrance-fee:<member id>`: accounting allows one posting per source module
  and key, so a bare `entrance-fee` would have admitted one fee-paying member per tenant.
- Accounting has no default mapping set, so the tenant setting `member_fee_mapping_set_id` names
  the one a rule with account roles resolves with.
- The admit route is `SERIALIZABLE`. A consent refusal or withdrawal also updates
  `member.updated_at` (not `row_version`), and admission holds the home branch `FOR SHARE`: without
  these an admission that waited for a lock would decide on what it read before waiting.
- With a fee, before a number is taken: the fee is in the functional currency
  (`member.admission_fee_currency`), the current proof of payment has a reference
  (`member.payment_reference_missing`) and the officer works in the home branch
  (`member.admission_branch_not_selected`, decision 38). A reference another member's proof holds
  is warned about and counted in the audit row, not refused (decision 39).
- A repeat by the same approver from the same `row_version` writes nothing and answers as before.
- A mistaken admission's journal is reversed by an accountant (`journal.reverse`); the member
  module never reverses or refunds.

### As built (#546b): KYC reviews

- `kyc_review` (`V89`) and the rules of W4 are built; the daily job and its reminders are #546c's,
  below. Details and the choices made are in the [member ERD](../database/member-erd.md), "As built
  (#546b)".
- A review reuses `member.capture` and `member_change.approve`; there is no new permission.
- The second person is the tenant's switch `require_maker_checker_for_kyc_reviews` (ADR 0066,
  #550, on by default): off, the submitter may approve or send back, audited `HIGH`.
- Erasure has no switch: it always needs a second person.
- A member's first date, when an interval first appears, is never within 90 days, and those moved
  to the 90th day are spread over up to 12 months (decisions 15 and 36).
- A review has no ad hoc form: it is done on the open row, early if wanted.

### As built (#546c): the daily job and reminders

- `kyc-review-daily` opens the missing reviews and asks for the reminders of reviews and of
  expiring identity numbers and documents, 30 and 7 days before and once expired. It decides
  nothing: standing is computed as it is read. Details in the
  [member ERD](../database/member-erd.md), "As built (#546c)".
- `RecipientDirectory.resolve` takes the message's subject id (amends P6), for `{due_date}`.
  `MemberMessaging.request` answers whether it asked for anything new.

### As built (#547a): suspension, lifting and reactivation

- A suspension, its lifting and a reactivation are each a `member_status_request` that a second
  person approves (D9). The member does not change until then; one request waits per member.
  `member_status.change` proposes and withdraws (the requester only), `member_status.approve`
  decides, both at the home branch. The second person is the tenant's switch
  `require_maker_checker_for_member_status` (ADR 0066, on by default): off, the requester may
  decide their own request if they also hold `member_status.approve`, audited `HIGH` with
  `selfApproved`. Late cancellation of an exit has its own switch (#547b); #547c gives completion
  one.
- Each starts from one state: `SUSPEND` from `ACTIVE`, `LIFT` from `SUSPENDED`, `REACTIVATE` from
  `DORMANT` (a dormant member is not suspended). Approval re-checks it. The reason becomes the
  member's status reason and history reason; erasure and the access export cover it.
- A suspension sends `member.suspended`; lifting and reactivating send nothing.
- `V93` creates all of #547's tables. `member_exit` is written from #547b. `member_exit.approve`
  is not seeded by `V93`: #547c seeds it in its own migration, with its audit call site.
  `member_exit` also carries the signed request and a
  two-person withdrawal (decisions 45 and 46), and `member_exit_signed_request_required` is a
  tenant setting an exit read reports against (#547b) and completion enforces (#547c).
- `member.deceased.nominee` has templates in `en` and `sw`; #547c sends it. Its `member_name` is
  the member who died, not the recipient.

### As built (#547b): exit request, evidence and cancellation

Details in the [member ERD](../database/member-erd.md), "`member_exit`". `V95` adds
`member_exit_dropped_cancellation`.

- `member_status.change` requests an exit at the home branch, from `ACTIVE`, `DORMANT` or
  `SUSPENDED`; the member is `EXITING` at once. No clearance is asked at the request.
- A pending status change **refuses** the request (`member.status_request_pending`). It is not
  withdrawn for the caller: a withdrawal is its requester's alone (`V93`).
- A voluntary exit takes effect `exit_notice_days` after notice, under the by-law in force when it
  is recorded (kept on the history row). A death or an expulsion takes effect that day.
- Cancellation (decision 46): before the effective date one holder of `member_status.change`, not
  only the one who recorded it; **on or after** it, `member_status.approve` decides, a second
  person under `require_maker_checker_for_member_exit_cancellation` (on by default). A death or
  expulsion is therefore always a late cancellation. #547c moved the approval to
  `member_exit.approve`.
- Every reason is kept (owner decision): a rejection needs one, and a rejected or taken-back
  cancellation is kept with what was asked, exported, and overwritten by erasure. Audit rows hold
  no text.
- Evidence is a death record or a signed request, attached to the exit. A change to the member
  neither counts nor replaces these files. A withdrawn exit's files are kept, superseded.
- `member.exit.requested` is sent for a voluntary exit and an expulsion, never for a death.

### As built (#547c): clearance and completion

`V97` (`member_exit.resolution_recorded_by`, `member_exit.approve`, the wording of
`member.exit.requested`).

- A product module clears an exit through the port `MemberExitClearance` (base package): `blockers`
  answers reason codes, `settle` runs in the completion's transaction. Products are asked and
  settled in the order of their codes. Share capital implements it (#561); with no other product, no
  other balance is checked.
- `POST .../exits/{exit_id}/complete` takes `member_exit.approve` at the home branch and is
  `SERIALIZABLE`; one failure rolls everything back. It refuses before the effective date, while a
  cancellation, a status request or a member change waits, without the evidence, and while a
  product has a blocker (`member.exit_not_cleared` names each product and code).
- The second person, under `require_maker_checker_for_member_exit_completion` (on by default), is
  not the requester, not whoever stated the resolution reference and not whoever uploaded the
  evidence.
- Approving or rejecting a late cancellation moved from `member_status.approve` to
  `member_exit.approve`: it is the same decision about the same exit.
- Completion makes identifiers not live, ends employments, cancels an open KYC review and pending
  acknowledgements, and keeps what `clearance` said.
- For a death, each current nominee is sent `member.deceased.nominee` (a guardian for a nominee
  under 18). No ordinary message reaches a member recorded as dead, from any event, unless that
  exit was cancelled. A nominee with no phone or email is listed on the exit's read; the contact is
  shown to `member_exit.approve` holders only.

### As built (#548a): acknowledgements and signed forms

Details in the [member ERD](../database/member-erd.md), "`member_acknowledgement`".

- `subject_ref` is a UUID, not opaque text, and a request may be `CANCELLED`.
- The signed form is its own document type, `GUARANTOR_FORM`, so it does not count against the
  `SIGNED_FORM` files a change request may hold.
- A paper form is maker-checker under a tenant switch, on by default. Off, the uploader may
  confirm their own form, recorded `HIGH` as a self-approval (owner decisions 47 and 53).
- Only individual members guarantee (decision 48).
- The platform default message for `member.acknowledgement.requested` names guaranteeing a loan,
  the one purpose there is.
- `GET /api/v1/member-acknowledgements` lists the forms waiting for a second person.

### As built (#548b): the SMS code

Details in the [member ERD](../database/member-erd.md), "`member_acknowledgement`".

- P6 holds: the code is minted inside the send job and returned in memory. `common::messaging`
  gains `OneTimeValues`, which `member` implements and `notifications` calls inside the once-only
  step, and `SmsAvailability`, so no code is asked for where none can be sent.
- A code lasts 15 minutes and takes 5 tries; a request is sent at most 5. The limits are in the
  row, so they hold without the rate limiter.
- `member.capture` asks for another code and types it in; no second person is involved, because
  the code is the member's own proof.
- With no SMS provider (#800) only signed forms work, and the reads say `sms_available: false`.

### As built (#549a): the legacy import's upload and dry run

Columns in the [member ERD](../database/member-erd.md), "`member_import_batch`".

- One UTF-8 CSV of at most 5 MiB, 2,000 members and 20,000 lines. The first cell of a line names
  its record (`MEMBER`, `IDENTIFIER`, `ADDRESS`, `RELATED_PARTY`, `EMPLOYMENT`, `SIGNATORY`);
  lines starting `#` are notes. `GET /api/v1/member-imports/template` lists the columns.
- The file is stored encrypted before anything reads it. The document store accepts CSV only where
  a caller asks for it, so no other route does.
- The dry run is a job asked for through the outbox. It writes nothing to the register: the batch
  becomes `PENDING`, or `INVALID` with its file destroyed. One batch is open per society; one that
  is stuck `VALIDATING` can be withdrawn.
- A report holds line numbers, column names and closed codes, never a value of the file, so it can
  carry neither an identifier nor a spreadsheet formula.
- Missing non-core fields warn and flag the member; errors block (owner decision 49). A duplicate
  live identifier, a taken member number and an individual under 18 are errors.
- `require_maker_checker_for_member_import` (ADR 0066, on by default) arrives here, because
  rejection is already a checker's act; #549b uses it for approval.
- Approval and applying are #549b.

### As built (#549b): approving and applying an import

- `POST /api/v1/member-imports/{import_id}/approve` (`member.import_approve`, a second person
  unless the switch is off, a self-approval recorded as such) marks the batch `APPROVED` and asks
  for it to be applied through the outbox. The author may still withdraw an `APPROVED` batch, so
  one whose apply keeps failing does not hold the one open slot; while it is being applied the
  withdrawal waits and is then refused.
- The apply job writes **the whole file in one transaction**, under the batch row lock. It checks
  the file again first; any error fails the batch (`FAILED`, `validation_failed`, a new report)
  and writes no member. A repeated job finds the batch closed and does nothing. A clash that
  appears during the write rolls all of it back and the job's retry then fails the batch.
- Members are stored as drafts with their parts, then numbered and moved by `IMPORT_ACTIVE`,
  `IMPORT_DORMANT` or `IMPORT_EXITED`, which only `MemberImportWriter` takes. The member number
  counter, which admissions queue on, is held for that last part only.
- No submission, admission fee or message. The uploader is each member's captor and the approver
  makes the writes, so neither may verify an imported member's identifiers.
- An exited member's identifiers are not live, their employments are ended and no review opens.
  Every other imported member gets a `DUE` KYC review, at least 90 days out and spread over up to
  12 months, or the pack's interval if shorter (owner decision 50). Nothing imported was verified.
- A `PROCESSING` consent is recorded only where the file states its date and method (decision 51),
  with wording version `legacy-import`; the stated date is `member_consent.given_on` (`V98`).
- Related parties are written as stated, without the capture rules: a nominee's gaps are warnings.

### As built (#549c): verifying imported members

No migration.

- The identity check of #538 also takes an **imported** member who is `ACTIVE`, `DORMANT` or
  `SUSPENDED`, for a current number that is not yet `VERIFIED`; a verified number changes only by
  a member change, whose approver retypes it. A captured member's check is unchanged
  (`SUBMITTED` only).
- Neither the file's uploader nor its approver verifies what it brought in
  (`member.verifier_is_maker`, audited `DENIED`), under
  `require_maker_checker_for_member_import_verification` (ADR 0066, on by default): off, they may,
  with `member_identity.verify`, audited `HIGH` as a self-approval.
- Approving a member change verifies the numbers it adds (#545), so the same rule holds there
  (#550): on an imported member, neither the uploader nor the approver of the file approves a
  change that adds a number a document proves (`member.verifier_is_maker`, `DENIED` on
  `member.change_approve`, nothing written). They may still propose it, and approve a change that
  adds none. With the switch off they may, and both the change's and the verification's audit
  rows are `HIGH` self-approvals.
- A KYC review of an imported member is **approved** only when every current number a document
  proves is `VERIFIED` (`member.identifier_not_verified`), the rule an application meets. The
  pack's required identifiers and documents are checked as for any review; missing ones are added
  by a member change.

### As built (#550): the exit reason of an imported member

Owner decision 60. Column in the [member ERD](../database/member-erd.md), "`member`" (`V111`).

- A `MEMBER` line takes an optional last cell, `exit_reason`: `VOLUNTARY`, `DECEASED` or
  `EXPELLED`. A file without it imports as before; blank means not stated, so not deceased.
- It is for an `EXITED` row only (`exit_reason_not_allowed`), and only an individual is
  `DECEASED` (`not_for_member_type`).
- It is kept on `member`, not as a `member_exit` row: no exit was made here and there is no
  evidence to hold.
- No message reaches a member recorded `DECEASED`: the one recipient directory skips them, as it
  does a member with a `DECEASED` exit. Nominees of an imported member are never told either,
  since only a completed exit tells them.
- It is in the data-subject export and nulled by erasure.

### Changes to the issues

An import batch is approved under `member.import_approve` by someone other than its maker (D9).
#534 waits on #532; #538 on #537; #540 on #537. #549 gains one migration (`member.import` and an
import-batch table). #536 owns the recipient columns. #535 drops streaming and MinIO.

## Owner decisions

Decided on 2026-12-23: the recommendation in every row.

| # | Question | Options | Recommendation |
| --- | --- | --- | --- |
| O1 | The P3 pack values | Confirm, or change values | Confirm the identity and document values as proposed; leave months and days unset until sourced |
| O2 | W1 changes: add `SUBMITTED`/`APPROVED` exits, let a suspended member exit, return a withdrawn exit to its previous status | Accept, or keep the signed W1 | Accept: without them an applicant can hold an ID forever and a suspended member cannot die or be expelled |
| O3 | Families sharing a phone | Refused (as signed), or allow shared phones | Keep as signed |
| O4 | Is `PROCESSING` consent required to submit? | Yes, or no | Yes |
| O5 | A former member returns | New record and number, or reopen | New record and number |
| O6 | Until #544, no admission where the entrance fee is above zero | Accept, or admit without posting | Accept |
| O7 | Names and addresses in plaintext | Accept, or encrypt and lose name search | Accept |
| O8 | Retention before erasing an exited member; how long to keep rejected applications | A number of years each | 7 years after exit, 1 year for rejected, both to be confirmed against law |

## Member lifecycle (W1)

```mermaid
stateDiagram-v2
    [*] --> DRAFT: capture
    DRAFT --> SUBMITTED: submit
    DRAFT --> WITHDRAWN: withdraw
    SUBMITTED --> UNDER_REVIEW: verification passes
    SUBMITTED --> DRAFT: return
    UNDER_REVIEW --> DRAFT: return
    UNDER_REVIEW --> REJECTED: reject
    UNDER_REVIEW --> APPROVED: approve
    APPROVED --> ACTIVE: admit
    APPROVED --> WITHDRAWN: withdraw
    ACTIVE --> DORMANT: dormancy job
    DORMANT --> ACTIVE: reactivate
    ACTIVE --> SUSPENDED: suspend
    SUSPENDED --> ACTIVE: lift
    ACTIVE --> EXITING: request exit
    DORMANT --> EXITING: request exit
    SUSPENDED --> EXITING: request exit
    EXITING --> ACTIVE: withdraw exit
    EXITING --> DORMANT: withdraw exit
    EXITING --> SUSPENDED: withdraw exit
    EXITING --> EXITED: complete exit
    REJECTED --> [*]
    WITHDRAWN --> [*]
    EXITED --> [*]
```

The diagram differs from the epic's: `SUBMITTED --> DRAFT` (a failed verification needs a way
back), `APPROVED --> WITHDRAWN`, `SUSPENDED --> EXITING`, and a withdrawn exit returning to the
previous status (O2). `APPROVED` to `ACTIVE` is a separate act because the fee posts with it. The
checker of an approval, rejection or return is never the maker or submitter while the
`require_maker_checker_for_member_applications` switch is on. Every transition
writes a transition-log row and one audit row; notifications come from its events (ADR 0004).
Lock order: the member row, the `SACCO_MEMBER` counter, then the `JOURNAL` counter (#544).

## Other workflows

- **W2, submission.** Submission checks required fields, identifiers, documents, related parties
  (P16) and duplicates, then marks identifiers live. Verification then moves the application to
  `UNDER_REVIEW`. Duplicates are checked here only, never when a draft is saved. Amended in #537:
  a duplicate refusal names no other member (not even a number) and no value, and #543 records each
  one with `AuditService.recordIndependently`, carrying the refusal code.
- **W3, change.** A maker's `member_revision` is applied only on a checker's approval; old and new
  values go to the change log, masked; changed identifiers are checked again. One pending revision
  per member.
- **W4, KYC.** With `kyc_refresh_months` set, admission and each completed review set the next due
  date, and the job opens reviews for members admitted before the interval existed; a daily job
  reminds; overdue or an expired document is `KYC_EXPIRED` in `MemberStanding`.
- **Dormancy** (#547) is set by the daily `member-dormancy-daily` job only, as the system actor, with
  no second person and no route. Products report activity through `MemberActivity`, which also
  says from which day its history is complete (`coversFrom`; null: it does not run for the
  tenant). An `ACTIVE` member becomes `DORMANT` once the by-laws' `dormancy_months` have passed
  since the latest of admission, their last becoming `ACTIVE` (reactivation, a lifted suspension
  or a cancelled exit), their last activity and every product's `coversFrom`. With no product
  running or no period stated, nothing happens. A member with a status change waiting for its
  second person is left alone. A dormant member cannot guarantee.
- **Home branch** changes are a revision section (`HOME_BRANCH`).
- **W5, exit.** Voluntary exits wait out the by-law notice; deceased (with a death record) and
  expelled are immediate; every product clears through `MemberExitClearance`; a checker completes;
  identifiers stop being live.
- **W6, guarantee.** `GuarantorEligibility` answers yes or no with reason codes; acknowledgement is
  by SMS code or a staff-recorded signed form, never inferred.
- **W7, notifications.** Template by event, channel and language, then the tenant default, then
  English; sent as a JobRunr job; the dispatch row holds status and provider reference, never text.
  Completing verification and withdrawing an application send no message (accepted by the owner).

## Catalogue

| Kind | Values |
| --- | --- |
| Member type | `INDIVIDUAL`, `JOINT`, `GROUP`, `CORPORATE` |
| Status | `DRAFT`, `SUBMITTED`, `UNDER_REVIEW`, `APPROVED`, `ACTIVE`, `DORMANT`, `SUSPENDED`, `EXITING`, `EXITED`, `REJECTED`, `WITHDRAWN` |
| Identifier type | `NATIONAL_ID`, `PASSPORT`, `TAX_ID`, `REGISTRATION_NUMBER`, `PHONE`, `EMAIL` |
| Document type | `PHOTO`, `SIGNATURE`, `ID_SCAN`, `PROOF_OF_PAYMENT`, `REGISTRATION_CERTIFICATE`, `MANDATE`, `ADMISSION_PERMISSION`, `DEATH_RECORD`, `SIGNED_FORM`, `GUARANTOR_FORM` |
| Relation kind | `NEXT_OF_KIN`, `NOMINEE`, `BENEFICIARY` |
| Mandate rule | `ANY_ONE`, `ANY_TWO`, `ALL` |
| Standing reason | `NOT_ACTIVE`, `SUSPENDED`, `DORMANT`, `EXITING`, `KYC_EXPIRED`, `SIGNATORIES_INSUFFICIENT`, `SHARE_BUILDUP_OVERDUE` (#560), `BOSA_CONTRIBUTION_OVERDUE` (#598) |
| Notification event | `member.application.submitted`, `.returned`, `.rejected`, `.approved`, `member.admitted`, `member.kyc.due`, `member.kyc.expired`, `member.suspended`, `member.dormant`, `member.exit.requested`, `member.exited`, `member.acknowledgement.requested` |

**By-law keys (E2):** `entrance_fee` (money), `exit_notice_days` (integer), `dormancy_months`
(integer), `allowed_member_types` (list). E3 adds `minimum_share_capital` (money, ADR 0064).

## Permissions

Block `43000000-`, module `member`, all `TENANT` scope unless marked. Administrators receive every code (V23's
rule); non-admin bundles are decided in the sub-issue that adds the code.

| Code | Kind | Requires | Added by |
| --- | --- | --- | --- |
| `member.view`, `member.capture`, `member.approve` | view, mutation, mutation | `member.view` | #532 |
| `bylaw.view`, `bylaw.propose`, `bylaw.approve` | view, mutation, mutation | `bylaw.view` | #534 |
| `notification_template.view`, `.manage` | view, mutation | the view | #536 |
| `notification_default_template.manage` (`PLATFORM` scope, `V91`) | mutation | `notification_template.view` | owner decision |
| `member_identity.verify` | mutation | `member.view` | #538 |
| `member_document.view` | view | none | #543 |
| `employer.view`, `.manage`, `.approve` | view, mutation, mutation | `employer.view` | #540 |
| `member_consent.record` | mutation | `member.view` | #542 |
| `data_subject_request.view`, `.manage`, `.approve` | view, mutation, mutation | the view | #542 |
| `member_change.approve` | mutation | `member.view` | #545 |
| `member_status.change`, `member_status.approve`, `member_exit.approve` | mutation | `member.view` | #547 |
| `member.import`, `member.import_approve` | mutation, mutation | `member.view` | #549 |

## Consequences

- One new module and about twenty-four tables; `notification_*` belong to `notifications`,
  `stored_object` and the index key to `common`.
- Admission is unusable in production until the pack version with P3's values is approved and in
  force, and, where by-laws set a fee, until #544.
- Each sub-issue still adds at most one migration and registers its tables and routes with the
  privilege, segregation and permission tests.

# Member Schema

This document is the database-design authority for epic #530 (E2 Membership and KYC).
[ADR 0062](../adr/0062-member-register-kyc-and-lifecycle.md) records the decisions (D1-D15),
workflows (W1-W7) and design points (P1-P16) it implements. ADR 0062 is **Accepted** (2026-12-23),
and this document follows it. #532 has built the register tables (`V76`), the state machine and the
member number; #534 has built the by-law tables (`V77`) and `SocietyPolicy`; #536 has built the
notification tables, templates (`V80`) and the send path; #537 has built the two identifier tables
(`V81`), the blind index, the normalisation, the identifier routes and the member search; #538 has
built the identity verification evidence table (`V82`) and the verification routes that write it;
#539 has built the related parties (`V83`); #540 has built the employer register and employments
(`V84`); #541 has built the signatories (`V85`) and the non-individual capture; #542 has built the
consent register and data-subject requests (`V86`) with erasure; #543a the member documents
(`V87`); #543 has built the application and admission; #544 the entrance fee at admission; #545
changes to an admitted member (`V88`); #546a the standing port and read (no table), #546b the KYC
reviews (`V89`) and #546c their daily job and reminders; `V90` added each transition's reason. #547
has built status requests and exits up to their completion (`V93`, `V97`) and the dormancy job
(no table: it reads `member` and `member_transition_log`, and a move into `ACTIVE` records
`businessDate` in that log's metadata). #548a has built the acknowledgements and guarantor
eligibility (`V94`), #548b the SMS code, and #549 the legacy import (`V96`, `V98`).

Each sub-issue transcribes its tables. If implementation proves a change is required, change this
document (and ADR 0062 where a decision moves) first, then write the forward-only migration.
Conventions come from [the foundation schema](foundation-schema.md), the approval-lifecycle tables
of [the regulatory schema](regulatory-erd.md) and CLAUDE.md "Database and identifiers".
The items under [Open points](#open-points) are not settled.

## Conventions

| Shorthand | Meaning |
| --- | --- |
| **STD** | `id UUID PK DEFAULT uuidv7()`; `guid UUID NOT NULL DEFAULT uuidv7()` unique; `created_at TIMESTAMPTZ NOT NULL`; `created_by UUID` null; `updated_at TIMESTAMPTZ NOT NULL`; `updated_by UUID` null; `row_version BIGINT NOT NULL DEFAULT 0 CHECK (>= 0)` |
| **APP** | `guid`, `id`, `created_at`, `created_by` only (append-only; no `updated_*`, no `row_version`) |
| **TENANT** | `organisation_id UUID NOT NULL` FK `organisation (id)`, and `UNIQUE (organisation_id, id)` |
| **FK(x)** | Composite `(organisation_id, x_id)` to the target's `(organisation_id, id)` |
| `*_enc` | `TEXT` envelope of `TenantDataCipher` (`fdk1.<version>.<payload>`), never plaintext; no separate key-version column (P8) |
| Privileges | For the application role, after `REVOKE ALL`. No table grants `DELETE`, `TRUNCATE`, `REFERENCES` or `TRIGGER` |

Rules for every table:

- Every table below differs from `V42`'s default grant, so each is listed in
  `NarrowedTablePrivileges` and `ApplicationRolePrivilegesTests`.
- Actor columns (`*_by`) have no foreign key: the record outlives the actor (`V47`).
- No trigger (ADR 0024). Status sets are `CHECK`s; transitions are the FSM's.
- No personal data in logs, audit rows, metrics, job arguments, transition-log metadata or
  exception messages. Jobs take ids. `configuration_change` masks every personal column (P11).
- The cipher context binds table, column and row id (P8), so a row holding an envelope takes its
  id before the insert (`uuidV7()`); `member_person`'s row id is `member_id`.
- A store holding envelopes registers a `TenantCiphertextSource` (#505), so a data-key destroy
  cannot strand data. Sources: `tenant_blind_index_key`, `member_person`, `member_identifier`,
  `member_related_party`, `member_employment`, `member_revision`, `stored_object`.

## Entity relationships

Dotted lines are logical references with no foreign key.

```mermaid
erDiagram
    organisation ||--o{ member : "registers"
    branch ||--o{ member : "home of"
    member ||--o| member_person : "is a person"
    member ||--o{ member_address : "lives at"
    member ||--o{ member_transition_log : "logs"
    member ||--o{ member_identifier : "identified by"
    organisation ||--o| tenant_blind_index_key : "indexes with"
    member_identifier ||--o{ identity_verification : "verified by"
    member ||--o{ member_related_party : "next of kin, nominees"
    employer ||--o{ member_employment : "employs"
    member ||--o{ member_employment : "employed by"
    member ||--o{ member_signatory : "signed for by"
    member ||--o{ member_signatory : "signs for"
    member ||--o{ member_document : "holds"
    stored_object ||--o| member_document : "stores"
    member ||--o{ member_revision : "pending changes"
    member ||--o{ kyc_review : "reviewed"
    member ||--o{ member_consent : "consents"
    member ||--o{ data_subject_request : "requests"
    member ||--o{ member_status_request : "status changes"
    member ||--o{ member_exit : "exits"
    member_document |o--o{ member_exit : "death record"
    member ||--o{ member_acknowledgement : "acknowledges"
    member_document |o--o{ member_acknowledgement : "signed form"
    stored_object ||--o| member_import_batch : "holds file of"
    organisation ||--o{ member_import_batch : "imports"
    organisation ||--o{ bylaw_policy_version : "sets"
    bylaw_policy_version ||--o{ bylaw_parameter : "holds"
    organisation |o--o{ notification_template : "overrides"
    notification_template ||--o{ notification_dispatch : "renders"
    member ||..o{ notification_dispatch : "receives"
    member_related_party ||..o{ notification_dispatch : "receives"
```

## `member` module: the register (#532)

### `member`

Owner `member`. Created by #532 (`mandate_rule` added by #541). STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_number` | `TEXT` | yes | 1-40 characters; set at admission or import (D2, D3) |
| `member_type` | `TEXT` | no | `INDIVIDUAL`, `JOINT`, `GROUP`, `CORPORATE` |
| `status` | `TEXT` | no | The eleven states of W1, all declared by #532 (including `APPROVED` to `WITHDRAWN`) |
| `home_branch_id` | `UUID` | no | FK(branch) on `home_branch_id` |
| `display_name` | `TEXT` | no | 1-200; plaintext, searched. For an individual, derived from the names as `first middle last` |
| `preferred_language` | `TEXT` | no | Language code from the pack's list; default `en` |
| `mandate_rule` | `TEXT` | yes | #541: `ANY_ONE`, `ANY_TWO`, `ALL` |
| `submitted_by` | `UUID` | yes | Latest submitter, for the checker rule |
| `submitted_at` | `TIMESTAMPTZ` | yes | |
| `status_reason` | `TEXT` | yes | 1-500; return, reject, withdraw, suspend. Latest only (each entry's is in `member_transition_reason`); never copied to audit |
| `admitted_on` | `DATE` | yes | Business date |
| `exited_on` | `DATE` | yes | Business date |
| `imported_exit_reason` | `TEXT` | yes | #550 (`V111`): `VOLUNTARY`, `DECEASED`, `EXPELLED`; why a member imported as `EXITED` had left, if the file said. An exit made here records its kind in `member_exit` |
| `erased_at` | `TIMESTAMPTZ` | yes | Added by #542; set when pseudonymised ([Erasure](#erasure)) |

| Constraint or index | Definition |
| --- | --- |
| `uq_member_number` | `UNIQUE (organisation_id, member_number)` |
| `chk_member_number_admitted` | Number set exactly when `ACTIVE`, `DORMANT`, `SUSPENDED`, `EXITING`, `EXITED` |
| `chk_member_admitted_on` | `admitted_on` set for the same states |
| `chk_member_exited_on` | `exited_on` set exactly when `EXITED`, and `>= admitted_on` |
| `chk_member_imported_exit_reason` | A value only on an `EXITED` member with an `import_batch_id` |
| `chk_member_mandate` | (#541) `mandate_rule` null when `member_type = 'INDIVIDUAL'` |
| `chk_member_submitted_pair` | `submitted_by` and `submitted_at` both or neither |
| `chk_member_submitted_state` | `submitted_by` set for `SUBMITTED`, `UNDER_REVIEW`, `APPROVED` |
| `idx_member_branch_status` | `(organisation_id, home_branch_id, status)` |
| `idx_member_name` | `(organisation_id, lower(display_name), id)` |

Privileges: `SELECT, INSERT, UPDATE`. A later `user_account` link (D1) is not designed here.

The same migration backfills a `SACCO_MEMBER` row in `reference_sequence` for every tenant, and new
tenants get it with their default counters. The number format is three tenant settings (P7), not
columns here.

A member number is the prefix, then `<branch code>-` when the tenant includes it, then the counter
padded with zeros. An import keeps the legacy number; it moves the counter past only if re-rendering
it for the member's home branch under the current format gives identical text, so a large legacy
number jumps the counter: without a prefix, a 12-digit phone number used as a member number moves
it past that number, and the reservation returns the value read so an import can show the jump. A
value of 999999999999 is refused, since it would use up the counter. Admission skips a number
already held, at most 1,000 times, then refuses. An import of a number that admission has already
issued is refused by `uq_member_number`, so #549 imports before admissions start.

**Lock order.** A transaction that numbers a member locks the member row, then the `SACCO_MEMBER`
counter, then the `JOURNAL` counter (the entrance fee, #544).

### `member_person`

Owner `member`. #532. One row per individual. Key `(member_id)`, so no `id` column; it has `guid`,
the audit columns and `row_version`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | PK; FK(member) |
| `organisation_id` | `UUID` | no | Tenant |
| `first_name`, `last_name` | `TEXT` | no | 1-100 |
| `middle_name`, `place_of_birth`, `occupation` | `TEXT` | yes | 1-100 |
| `date_of_birth_enc` | `TEXT` | yes | Required at submission by the service |
| `gender` | `TEXT` | yes | `FEMALE`, `MALE`, `OTHER`, `UNDISCLOSED` |
| `marital_status` | `TEXT` | yes | `SINGLE`, `MARRIED`, `DIVORCED`, `WIDOWED`, `SEPARATED`, `UNDISCLOSED` |
| `nationality` | `CHAR(2)` | yes | ISO 3166-1 alpha-2 |

Privileges: `SELECT, INSERT, UPDATE`.

### `member_address`

Owner `member`. #532. STD, TENANT. The epic does not draw its columns; #532 confirmed these.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `address_type` | `TEXT` | no | `PHYSICAL`, `POSTAL` |
| `line_1` | `TEXT` | no | 1-200 |
| `line_2`, `locality`, `region`, `postal_code` | `TEXT` | yes | 1-200, 1-100, 1-100, 1-20 |
| `country_code` | `CHAR(2)` | no | |
| `ended_at` | `TIMESTAMPTZ` | yes | A replaced address is ended, not deleted |

`uq_member_address_current`: partial unique `(organisation_id, member_id, address_type)` where
`ended_at IS NULL`. Privileges: `SELECT, INSERT, UPDATE`.

### `member_transition_log`

Owner `member`. #532. The shape of the repository's other transition logs (STD, including
`updated_*` and `row_version`, which the shared persistence writes), TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `branch_id` | `UUID` | yes | Home branch at the time |
| `entity_id` | `UUID` | no | FK(member) on `entity_id` |
| `transition_name`, `status_from`, `status_to` | `TEXT` | no | |
| `metadata_jsonb` | `JSONB` | no | Default `{}`; ids and codes only, no reason text |

A `SUBMIT` row records `bylawVersionId`; an `ADMIT` row records it too (the version whose fee was
charged) and, when a fee was posted (#544), `journalEntryId`, `journalReference` and, if the tenant
chose one, `mappingSetId`. The writer refuses any other key. The journal is found the other way by
`posting_request` (`source_module` `member`, `source_entity_id` the member). The member number is allocated by `ADMIT` alone.

There is no reason column: a reason is on `member.status_reason` (the latest) and in
`member_transition_reason` (each entry's). Index
`(organisation_id, entity_id, created_at DESC)`. Privileges: `SELECT, INSERT`.

### member_transition_reason (`V90`)

Why one transition-log row happened, for a return, rejection or withdrawal. Written by the
transition-log writer in the act's transaction.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | Standard identifiers |
| `organisation_id` | `UUID` | no | |
| `member_id` | `UUID` | no | FK(member) |
| `member_transition_log_id` | `UUID` | no | FK(member_transition_log); unique per tenant |
| `reason` | `TEXT` | yes | 1-500, plain text as `status_reason` is; `NULL` once erased |

Privileges: `SELECT, INSERT` and `UPDATE` of `reason`, `updated_at`, `updated_by`. It is exported
for an access request. `V90` backfills `member.status_reason` to the member's newest return,
rejection or withdrawal row; a tie on that instant is left out, and earlier reasons are lost.

The transitions, one source each: `SUBMIT`, `WITHDRAW` (from `DRAFT`), `VERIFY`,
`RETURN_UNVERIFIED` (from `SUBMITTED`), `RETURN`, `REJECT`, `APPROVE` (from `UNDER_REVIEW`), `ADMIT`,
`WITHDRAW_APPROVED` (from `APPROVED`), `MARK_DORMANT`, `SUSPEND`, `REQUEST_EXIT` (from `ACTIVE`),
`REACTIVATE`, `REQUEST_EXIT_DORMANT` (from `DORMANT`), `LIFT_SUSPENSION`,
`REQUEST_EXIT_SUSPENDED` (from `SUSPENDED`), and `WITHDRAW_EXIT_TO_ACTIVE`, `WITHDRAW_EXIT_TO_DORMANT`,
`WITHDRAW_EXIT_TO_SUSPENDED`, `COMPLETE_EXIT` (from `EXITING`).

Audit actions are one per business act, not per edge: `member.return` (`RETURN_UNVERIFIED` and
`RETURN`), `member.withdraw` (`WITHDRAW` and `WITHDRAW_APPROVED`), `member.exit_request` (the three
`REQUEST_EXIT*`) and `member.exit_withdraw` (the three `WITHDRAW_EXIT_TO_*`). #547 chooses the
`WITHDRAW_EXIT_TO_*` edge from `member_exit.previous_status`, never from the request.

## Identifiers and verification

### `tenant_blind_index_key`

Owner `common::data-keys` (P1). Created by #537. STD, TENANT. The name is new here.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `index_key_enc` | `TEXT` | no | Random HMAC key sealed by the tenant's data key |

`UNIQUE (organisation_id)`: one key per tenant, created on first use and never replaced. A data-key
rotation re-seals the same key, so no blind index changes. It is read only through
`mac(org, context, value)`; the context separates purposes.

Privileges: `SELECT, INSERT`, `UPDATE (index_key_enc, updated_at, updated_by, row_version)`.

### `member_identifier`

Owner `member`. #537. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `identifier_type` | `TEXT` | no | `NATIONAL_ID`, `PASSPORT`, `TAX_ID`, `REGISTRATION_NUMBER`, `PHONE`, `EMAIL` |
| `value_enc` | `TEXT` | no | Normalised value |
| `blind_index` | `BYTEA` | no | 32 bytes, HMAC with the tenant's index key; the type is part of the input |
| `is_live` | `BOOLEAN` | no | Default false; true from `SUBMITTED`, cleared on return, rejection, withdrawal and exit (P4) |
| `superseded_at` | `TIMESTAMPTZ` | yes | A changed or removed value; added here to tell it from a draft one |
| `verification_status` | `TEXT` | no | `UNVERIFIED`, `VERIFIED`, `FAILED` |
| `expires_on` | `DATE` | yes | Identity documents |

| Constraint or index | Definition |
| --- | --- |
| `uq_member_identifier_live` | Unique `(organisation_id, identifier_type, blind_index) WHERE is_live AND identifier_type <> 'EMAIL'` |
| `chk_member_identifier_superseded` | Not both `is_live` and `superseded_at` set |
| `uq_member_identifier_current` | Unique `(organisation_id, member_id, identifier_type) WHERE superseded_at IS NULL` |
| `chk_member_identifier_expiry` | `expires_on` only for `NATIONAL_ID` and `PASSPORT` |
| `idx_member_identifier_index` | `(organisation_id, identifier_type, blind_index)` for search |
| `idx_member_identifier_member` | `(organisation_id, member_id)` |

A value is checked for its general shape only (owner decision, #537): no pack key defines a
country's identifier format.

Phone is unique among live identifiers; email is not (P4). A joint member holds no phone or tax
number of its own (service rule). A changed value is a new row; the old row is superseded.
`value_enc` is rewritten only by re-key and erasure.

Privileges: `SELECT, INSERT`, `UPDATE (value_enc, blind_index, is_live, superseded_at,
verification_status, expires_on, updated_at, updated_by, row_version)`; `blind_index` for erasure.

### As built (#537)

`V81__member_identifiers.sql` transcribes both tables and adds `uq_member_identifier_current` and
`chk_member_identifier_expiry`, and the usual version and verification-status checks. The
normalised forms (`IdentifierNormalisation`): a national ID, passport or tax number is NFKC, upper
case, without spaces or hyphens, `[A-Z0-9]{4,30}`; a registration number is the same without
spaces only, with `/`, `-` and `.` allowed and at least one letter or digit; an email address is
NFC, trimmed, lower case, at most 254, with no format characters. A phone number is E.164
(libphonenumber): without a `+` it is read in the organisation's `country_code`, only its length is
checked, and an extension or a letter is refused. The type rules
(`identifierRuleViolation`): one current per type; an individual holds all but a registration
number, a joint member an email only, a group or company a registration number, tax number, phone
and email. The blind-index context is `member_identifier.<type in lower case>`, and the cipher
contexts are `tenant_blind_index_key.index_key_enc:<id>` and `member_identifier.value_enc:<id>`.

`PUT /api/v1/members/{member_id}/identifiers` replaces a draft's whole set under the member row
lock and bumps the member's `row_version`: a row whose value and expiry are unchanged is kept, any
other is superseded. It compares nothing with other members: that would be an unaudited, tenant-wide
probe of who is registered, and the check belongs to submission (W2). `MemberIdentifierLiveness`'s
`markLive` and `clearLive` set `is_live` inside the caller's transaction, one row at a time in
identifier type order so that two submissions cannot deadlock; the live unique index refuses a
duplicate as `member.identifier_duplicate`. Submission (#543) marks them live and audits each
duplicate refusal with `AuditService.recordIndependently`, carrying the refusal code and never the
value; the answer names no other member. Return, rejection and withdrawal clear them.

`POST /api/v1/members/search` matches a whole member number, part of a display name or a whole
identifier (`macIfKeyed` over the normalised value, then `idx_member_identifier_index`; current
rows of any status, within the caller's branches). It opens no stored value. It writes nothing,
except that an identifier search writes one independent audit row (actor, identifier type, hit
count; never the value or index).
The name match is `LIKE '%fragment%'` with the wildcards escaped: `idx_member_name` gives its
order but cannot narrow it, so it reads every name of the tenant; `pg_trgm` is the remedy if a
register grows large enough to matter.

The `GET` masks each value (last four characters, at least half hidden; an email keeps its first
character and domain) for every reader but the author of a `DRAFT`, and says so in `masked`.

### `identity_verification`

Owner `member`. #538. APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_identifier_id` | `UUID` | no | FK(member_identifier), so #538 follows #537 |
| `source` | `TEXT` | no | `MANUAL`, `NIDA`, `IPRS` |
| `outcome` | `TEXT` | no | `VERIFIED`, `NOT_VERIFIED` |
| `document_seen` | `TEXT` | yes | Document type code; required for `MANUAL` |
| `external_reference` | `TEXT` | yes | Opaque provider id, bounded; never a raw response or the identifier |
| `fallback_reason` | `TEXT` | yes | Code, when `MANUAL` replaced the pack's source |
| `verified_by` | `UUID` | no | Officer |
| `verified_at` | `TIMESTAMPTZ` | no | |

Index `(organisation_id, member_identifier_id, verified_at DESC)`. Privileges: `SELECT, INSERT`.

### As built (#538)

`V82__member_identity_verification.sql` creates the table as above, with these CHECKs:
`document_seen` is one of `NATIONAL_ID_CARD`, `PASSPORT`, `REGISTRATION_CERTIFICATE` or
`TAX_CERTIFICATE`; `fallback_reason` is `SOURCE_NOT_CONFIGURED` or `SOURCE_UNAVAILABLE` and only
with `MANUAL`; `external_reference` is 1-128 characters of `A-Z a-z 0-9 . _ : / + = -`, so no raw
response fits. It seeds `member_identity.verify` (`MUTATION`, `TENANT`, `MEDIUM`,
`43000000-…-009`, requires `member.view`) for the administrators only.

The routes (`POST` and `GET
/api/v1/members/{member_id}/identifiers/{identifier_id}/verifications`, no migration) write and read
it. A check is of a `SUBMITTED` member's current identifier, never `PHONE` or `EMAIL`, under the
member row lock. Three owner decisions:

1. The verifier types the number from the document. It is normalised and its blind index compared
   with the stored one; `VERIFIED` is refused on a mismatch (audited `DENIED`, never the number) and
   `NOT_VERIFIED` stays possible. No stored value is opened and reads stay masked.
2. Whoever captured the member or submitted the application (any `SUBMIT` row of
   `member_transition_log`) may not verify it, unless the tenant's
   `require_maker_checker_for_identity_verification` switch is off (#550).
3. Only the matching document records a check, of either outcome: `NATIONAL_ID` a
   `NATIONAL_ID_CARD`, `PASSPORT` a `PASSPORT`, `TAX_ID` a `TAX_CERTIFICATE`,
   `REGISTRATION_NUMBER` a `REGISTRATION_CERTIFICATE`; any other pair is 422
   `member.document_not_matching`, refused before the number is compared.

A check sets the identifier's `verification_status` (`VERIFIED` or `FAILED`; the latest wins),
recorded in the change log. `source` is chosen by the server: `MANUAL` is the one adapter of the
`IdentityVerification` port; a pack naming `NIDA` or `IPRS` records `MANUAL` with
`SOURCE_NOT_CONFIGURED`, and a missing binding or pack value records `MANUAL` with no reason.
`SOURCE_UNAVAILABLE` has no writer until a live adapter exists.

## Parties and employment

### `member_related_party`

Owner `member`. #539. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `relation_kind` | `TEXT` | no | `NEXT_OF_KIN`, `NOMINEE`, `BENEFICIARY` |
| `full_name` | `TEXT` | no | 1-200 |
| `relationship` | `TEXT` | no | 1-60 |
| `contact_enc` | `TEXT` | yes | A phone number, email or postal address; required of a nominee by the service |
| `allocation_percent` | `NUMERIC(5, 2)` | yes | `> 0` and `<= 100`; set exactly for `NOMINEE` |
| `date_of_birth_enc` | `TEXT` | yes | ISO date; required of a nominee by the service |
| `guardian_name` | `TEXT` | yes | 1-200; with `guardian_contact_enc` or not at all |
| `guardian_contact_enc` | `TEXT` | yes | Required of a nominee under 18 by the service |
| `identification_type` | `TEXT` | yes | `NATIONAL_ID`, `PASSPORT`, `BIRTH_CERTIFICATE`; with the number or not at all |
| `identification_number_enc` | `TEXT` | yes | Wanted, not required |
| `ended_at` | `TIMESTAMPTZ` | yes | Removed or replaced |

Index `(organisation_id, member_id) WHERE ended_at IS NULL`. The 100% total spans rows and is
checked in the service, under the member row lock. Privileges: `SELECT, INSERT, UPDATE`.

### As built (#539)

`V83__member_related_parties.sql` transcribes the table. A nominee's contact and date of birth are
service rules, not `CHECK`s, so that erasure can null them. There is no blind index and no
uniqueness: nothing searches or compares these values. The cipher context is
`member_related_party.<column>:<id>`; one ciphertext source covers the four envelope columns.

`PUT /api/v1/members/{member_id}/related-parties` replaces a draft's whole set (at most 20) under
the member row lock and bumps the member's `row_version`: a party stated exactly as it is keeps its
row, any other current row is ended. On every save a nominee needs a contact, a share and a date of
birth, and a guardian when under 18 on the business date; shares have at most two decimals and
total at most 100.00. An identification number is normalised as a national ID or passport number
is, a birth certificate number as a registration number is. Text is trimmed.

`MemberRelatedPartyCompleteness.problems` is what submission (#543) asks: an individual names a
next of kin, and nominees, when any, total exactly 100.00.

The `GET` shows the contact, guardian contact and identification number whole only to the author of
a `DRAFT`; for everyone else at most the last four characters, and `masked` says so. Names, dates of
birth and shares are not masked.

### `employer`

Owner `member`. #540. STD, TENANT. The approval columns are new here.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `code` | `TEXT` | no | 1-40 of `A-Z0-9/.-`, canonical; never changed |
| `name` | `TEXT` | no | 1-200 |
| `check_off_code` | `TEXT` | yes | As `code`; several employers may share one |
| `status` | `TEXT` | no | `PENDING_APPROVAL`, `ACTIVE`, `REJECTED`, `INACTIVE`, `WITHDRAWN` |
| `proposed_name` | `TEXT` | yes | Set while a change to an approved employer is pending (P15) |
| `proposed_check_off_code` | `TEXT` | yes | The pending code; read only with `proposed_name` set (null = none) |
| `proposed_status` | `TEXT` | yes | `INACTIVE` or `ACTIVE` while a deactivation or reactivation is pending |
| `proposed_by` | `UUID` | no | Maker of the creation or of the latest change |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Both or neither; null while anything is pending |
| `decision_reason` | `TEXT` | yes | 1-500; required on `REJECTED` |
| `proposal_withdrawn` | `BOOLEAN` | no | The last proposal was ended by its proposer; default `FALSE` |

One proposal waits at a time (`chk_employer_one_proposal`). `name`, `check_off_code` and `status`
change only on approval, which clears the proposed columns; so does a rejected change.
`uq_employer_code (organisation_id, code) WHERE status NOT IN ('REJECTED', 'WITHDRAWN')`, so a
refused or withdrawn registration
frees its code; a withdrawn proposal's `decided_by` is `proposed_by`
(`chk_employer_withdrawn_by_proposer`, `chk_employer_withdrawn`; `V110`). An approver or rejecter
differs from the proposer while `require_maker_checker_for_employers` is on, a service rule;
`idx_employer_check_off (organisation_id, check_off_code)`. Privileges: `SELECT, INSERT`, and
`UPDATE` of the name, check-off code, status, `proposed_*`, decision, `proposal_withdrawn` and
`updated_*` columns and `row_version` only.

### `member_employment`

Owner `member`. #540. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `employer_id` | `UUID` | no | FK(employer) |
| `payroll_number_enc` | `TEXT` | yes | Envelope, context `member_employment.payroll_number_enc:<id>` |
| `payroll_blind_index` | `BYTEA` | yes | 32 bytes; set exactly when `payroll_number_enc` is |
| `from_date` | `DATE` | no | |
| `to_date` | `DATE` | yes | `>= from_date`, inclusive |
| `ended_at` | `TIMESTAMPTZ` | yes | Removed or replaced; the row is kept |

`ex_member_employment_no_overlap`: GiST exclusion on `(organisation_id, member_id, employer_id,
daterange(from_date, to_date, '[]')) WHERE ended_at IS NULL`, `extensions.gist_uuid_ops` (`V6`).
`ex_member_employment_payroll`: GiST exclusion on `(organisation_id, employer_id,
payroll_blind_index, daterange(from_date, to_date, '[]')) WHERE ended_at IS NULL`
(`extensions.gist_bytea_ops`; P15), so a number is one employment's on each day, a future end date
included, and reusable after it.
`idx_member_employment_employer (organisation_id, employer_id, member_id)` and
`idx_member_employment_member (organisation_id, member_id)`.
Privileges: `SELECT, INSERT`, and `UPDATE` of `payroll_number_enc` (re-key), `ended_at`,
`updated_at`, `updated_by` and `row_version` only.

### As built (#540)

- Routes: `/api/v1/tenant/employers` (register, change, deactivate, reactivate, approve, reject,
  withdraw, list with `status`, `pending` and `q`, read) and `PUT`/`GET
  /api/v1/members/{member_id}/employments`.
- A draft's employments are replaced as a whole set, by its author, under the member row lock
  (at most 20). A row stated unchanged is kept; any other is ended and a new one added. An
  employer that is not `ACTIVE` takes no new row; an existing one may be restated with the same
  start and no later end. Employment of an admitted member is #545's.
- A payroll number, employer code and check-off code are canonical: NFKC, upper case, no spaces,
  `A-Z`, `0-9`, `/`, `.`, `-`, 1-40. A payroll number is indexed with the context
  `member_employment.payroll`. Names and reasons refuse control, format and blank-only text.
- `employer.view` at any one branch reads the whole register.
- The proposer may withdraw what waits (`employer.manage`, `employer.withdraw`): a change leaves
  the employer as it was, a registration becomes `WITHDRAWN`. `pending=true` is the rows with no
  decision.
- An employment read gives each employer's approved code and name, under `member.view` alone.
- The check-off read port is `CheckOffMembers` (named interface `member::check-off`): admitted
  members employed on a date, by employer or check-off code, as ids only. `CheckOffPayroll` (#575)
  adds the payroll number and name for a deduction schedule, and only `payments` may use it.
- A withdrawn or abandoned draft's open employments keep their payroll numbers held until the
  application lifecycle (#543) ends them.

### `member_signatory`

Owner `member`. #541. STD, TENANT. The migration also adds `member.mandate_rule`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | The non-individual member; FK(member) |
| `signatory_member_id` | `UUID` | no | FK(member) on `signatory_member_id` |
| `role` | `TEXT` | no | 1-60 |
| `ended_at` | `TIMESTAMPTZ` | yes | Removed |

`CHECK (member_id <> signatory_member_id)`; partial unique
`(organisation_id, member_id, signatory_member_id) WHERE ended_at IS NULL`; index
`(organisation_id, signatory_member_id)`. "Signatory has exited" is derived from the signatory's
status, not stored. Privileges: `SELECT, INSERT, UPDATE`.

### As built (#541)

`V85__member_signatories.sql` creates the table and `member.mandate_rule` (with
`chk_member_mandate_rule` and `chk_member_mandate`). A signatory is an `INDIVIDUAL` member of the
tenant, of any branch. `PUT /api/v1/members/{member_id}/signatories` replaces a draft's rule and
whole set under the member row lock, by the author; an unchanged pair keeps its row, any other is
ended. A signatory **counts** towards a mandate while `ACTIVE` or `DORMANT`; one `SUSPENDED`,
`EXITING` or `EXITED` is flagged on every member they sign for. The fewest who must count:
`ANY_ONE` 1, `ANY_TWO` 2, `ALL` 1 (all who still count sign), and a `JOINT` member at least 2.

`GET /api/v1/members/{member_id}/mandates` is the reverse read (by
`(organisation_id, signatory_member_id)`): the members this one currently signs for, with the role,
under `member.view` at this member's home branch, listing and counting only members of branches
the reader can view.

Submission (#543) asks, as checks of `MemberSignatoryCompleteness`, that the by-laws list the
type, a mandate rule is set, enough signatories for the rule (their rows held `FOR SHARE`), **every**
current one `ACTIVE`, and, for a `GROUP` or `CORPORATE` member, the identifiers of the pack's
`entity_required_identifiers` (a pack that states none refuses, `regulatory.parameter_missing`).
Admission (`requireForAdmission`) counts only those who still sign and refuses only when too few
remain. An entity's name and a signatory's role are stored trimmed of white space and space
separators; one of nothing else is `member.text_blank`. A `JOINT` member holds no registration or
tax number. Submission requires the signed `MANDATE` of every joint, group and company member and
the registration certificate of a group or company. Products and `MemberStanding` (#546) read
`MemberMandates`. Company beneficial owners are not recorded.

## Documents (#543)

### `member_document`

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `document_type` | `VARCHAR(30)` | no | `PHOTO`, `SIGNATURE`, `ID_SCAN`, `PROOF_OF_PAYMENT`, `REGISTRATION_CERTIFICATE`, `MANDATE`, `ADMISSION_PERMISSION` (`V99`), `DEATH_RECORD`, `SIGNED_FORM`, `GUARANTOR_FORM` (`V94`) |
| `stored_object_id` | `UUID` | no | FK(`stored_object`), unique |
| `payment_reference` | `VARCHAR(100)` | yes | a `PROOF_OF_PAYMENT` only |
| `expires_on` | `DATE` | yes | |
| `status` | `VARCHAR(20)` | no | `CURRENT`, `SUPERSEDED`, `REMOVED`, `PROPOSED` (#545, with `member_revision_id`) |

Plus the conventional `id`, `guid`, `organisation_id`, `member_id` (the tenant's member) and audit
columns with `row_version`. Index `(organisation_id, member_id, document_type)` over current rows.
The application role holds `SELECT, INSERT` and `UPDATE` of `status`, `expires_on`,
`payment_reference` and the audit columns; it deletes nothing.

### As built (#543a)

`V87__member_documents.sql` creates the table and `member_document.view`. The draft's author adds,
changes and removes files under the member row lock. A file is stored before that lock
(`DocumentStore.store`), after an unlocked check that the caller is the author of a current draft,
so a refusal after it leaves only a `PENDING` object for `document-purge`. The limit of files per
type is checked before the store too. A photo or signature is
one current file, and a new one supersedes it; other types hold up to five. A file replaced or
removed in a draft has its key destroyed; those of a submitted application stay. `DEATH_RECORD` and
`SIGNED_FORM` are admitted by the table and refused by the upload until the exit and change work.
`MemberDocumentErasure`, a `MemberDataEraser`, destroys every file of a member and nulls the
reference and expiry date when an erasure is approved. The list shows a payment reference only to
the member's author and to holders of `member_document.view` at the home branch; expiry dates are
shown to every reader.

## By-laws (#534)

The tables and `SocietyPolicy` live in `member`, in their own package behind a named interface
(P13). A version is proposed whole, then approved, rejected or withdrawn, and superseded by the
next, in the shape of `V53` and `V63`: no draft, submit or parameter revision.

### `bylaw_policy_version`

Owner `member`. #534. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `version_number` | `INTEGER` | no | `> 0` |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` |
| `effective_from` | `DATE` | no | Business date |
| `effective_to` | `DATE` | yes | Inclusive; set on supersession |
| `proposed_by` | `UUID` | no | |
| `proposed_at` | `TIMESTAMPTZ` | no | |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Null exactly when `PENDING` |
| `decision_reason` | `TEXT` | yes | Set exactly when `REJECTED`, 1-500 |

| Constraint or index | Definition |
| --- | --- |
| `uq_bylaw_policy_version_number` | `UNIQUE (organisation_id, version_number)` |
| `uq_bylaw_policy_version_pending` | One `PENDING` per tenant |
| `ex_bylaw_policy_version_no_overlap` | Inclusive daterange per tenant where `APPROVED` or `SUPERSEDED` |
| `chk_bylaw_policy_version_withdrawn` | `WITHDRAWN` only by the proposer |

An approver or rejecter differs from the proposer while `require_maker_checker_for_bylaws` is on:
a service rule, not a `CHECK` (`V110`, ADR 0066).

Privileges: `SELECT, INSERT`, `UPDATE (status, effective_to, decided_by, decided_at,
decision_reason, updated_at, updated_by, row_version)`.

### `bylaw_parameter`

Owner `member`. #534. APP, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `policy_version_id` | `UUID` | no | FK(bylaw_policy_version) |
| `parameter_key` | `TEXT` | no | `entrance_fee`, `exit_notice_days`, `dormancy_months`, `allowed_member_types`, `minimum_share_capital` (#553); closed catalogue in code |
| `value` | `JSONB` | no | Typed by the catalogue |

`UNIQUE (organisation_id, policy_version_id, parameter_key)`. Privileges: `SELECT, INSERT`.

### As built (#534)

`V77__member_bylaws.sql` transcribes both tables and `bylaw.*`. It also holds the window, superseded
closed, decision, non-blank reason and row-version checks of `V63`, and a key-shape `CHECK` on
`parameter_key` (the closed catalogue is code: `BylawParameterCatalog`). "Neither author nor
submitter" of the issue means "not the proposer". The pack-bound check on values, deferred by #534,
was built by #814: a proposal and an approval refuse a value outside the pack's legal limit
(`member.bylaw_beyond_legal_limit`). Values are
stored canonically: `entrance_fee` as `{"amount": "500", "currency": "KES"}` (a decimal string,
zero allowed, in the functional currency), the two counts as numbers and the member types as a list
in enum order; `minimum_share_capital` has the form of `entrance_fee` and may be left out (ADR 0064,
"By-law keys"); the other four are required. A start is from the business date to one year after it
(so a mistyped year cannot block later versions for long), at proposal and
again at approval (the date is locked `FOR SHARE`), and after the approved version's; a successor
closes its predecessor the day before. `SocietyPolicy.forTenant(organisation, date)` reads the
`APPROVED` or `SUPERSEDED` version whose window holds the date, asks no permission and caches
nothing.

## Documents and notifications (`common`, `notifications`)

### `stored_object`

Owner `common` (document store). #535. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `storage_key` | `TEXT` | no | Opaque, random; no name or identifier in it |
| `content_type` | `TEXT` | no | From the bounded list |
| `size_bytes` | `BIGINT` | no | Plaintext size, `> 0` and at most 5 MiB (5,242,880), or 10 MiB for `application/octet-stream` (`V137`) |
| `sha256` | `BYTEA` | no | 32 bytes, of the **ciphertext** |
| `object_key_enc` | `TEXT` | no | Random per-object key sealed by the tenant data key |
| `encryption_format` | `TEXT` | no | AES-256-GCM in one operation, with its version |
| `status` | `TEXT` | no | `PENDING`, `STORED`, `PURGING`, `PURGED` |

The row commits as `PENDING` before the single PutObject and is marked `STORED` after it, in the
caller's transaction. A purge request marks it `PURGING` and, in the same transaction, overwrites
`object_key_enc` with a sealed empty string, which destroys the object's key. A job deletes the
object of every `PURGING` row and of every `PENDING` row older than an hour, then marks the row
`PURGED` (P2). A rotation re-seals `object_key_enc` only, on rows of every status. A document is
not scanned for malware (follow-up #725).

`UNIQUE (storage_key)`; `UNIQUE (organisation_id, id)` from TENANT. `CHECK`s hold the size bounds,
the 32-byte hash and the status set; a partial index on `updated_at` covers the `PENDING` and
`PURGING` rows the job reads. Privileges: `SELECT, INSERT`, `UPDATE (object_key_enc, status,
updated_at, updated_by, row_version)`.

`V78__stored_object.sql` transcribes the table (#535).

### `notification_template`

Owner `notifications`. #536 (`V80`). STD. `organisation_id` is **nullable** (null = platform
default), so this table has no TENANT composite key.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `organisation_id` | `UUID` | yes | FK `organisation (id)` |
| `organisation_key` | `UUID` | no | Generated: `COALESCE(organisation_id, <all-zero UUID>)` |
| `event_code` | `TEXT` | no | ADR 0062 catalogue |
| `channel` | `TEXT` | no | `SMS`, `EMAIL` |
| `language` | `TEXT` | no | |
| `subject` | `TEXT` | yes | Email only, and required there; one line, at most 200 |
| `body` | `TEXT` | no | Placeholders only, no personal data; SMS 480, email 4000 |
| `active` | `BOOLEAN` | no | An inactive tenant override is ignored |

`UNIQUE (organisation_key, event_code, channel, language)`; `organisation_id` is never the
all-zero UUID. Platform defaults (English and Kiswahili) are seeded by the migration. A tenant
never writes a platform row (service rule); a platform administrator may rewrite a default's
subject and body under `notification_default_template.manage` (`V91`), never create or switch one
off. Resolution takes the recipient's language, then the
pack's default language (`en` for a tenant with no binding), then `en`; within a language the active tenant override wins over the
platform row. Placeholders are a closed set per event, substituted once, never by a template
engine.
Privileges: `SELECT, INSERT`, `UPDATE (subject, body, active, updated_at, updated_by,
row_version)`.

### `notification_dispatch`

Owner `notifications`. #536 (`V80`). STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `recipient_kind` | `TEXT` | no | `MEMBER`, `RELATED_PARTY` |
| `recipient_id` | `UUID` | no | **No FK** (P6) |
| `subject_id` | `UUID` | yes | What the message is about, where needed; no FK |
| `template_id` | `UUID` | yes | FK `notification_template (id)`; single column, platform rows |
| `event_code`, `channel` | `TEXT` | no | |
| `language` | `TEXT` | yes | Resolved, with `template_id`, at send time; both required once `SENT` |
| `dedupe_key` | `TEXT` | no | Deterministic from the source event; ids and codes only |
| `status` | `TEXT` | no | `PENDING`, `SENT`, `FAILED`, `SKIPPED` |
| `attempts` | `INTEGER` | no | `>= 0` |
| `provider_reference` | `TEXT` | yes | |
| `failure_code` | `TEXT` | yes | Closed set; never an exception message |

No body, address, phone number or acknowledgement code. `UNIQUE (organisation_id, dedupe_key)`;
index `(organisation_id, recipient_kind, recipient_id, created_at DESC)`, and a partial index on
`(updated_at)` over `PENDING` rows, for finding waiting messages (there is no sweep).
`template_id` is a single-column foreign key, so the database does not stop one tenant's dispatch
from naming another's template: the send path sets it only from the tenant-filtered resolver. The
channel is part of `dedupe_key`, so one event's SMS and email are two rows.

**Sending** (ADR 0062, P6 as decided for #536). `MemberMessaging.request` writes a row for each
channel of the event in the caller's transaction and publishes `MemberMessageRequested` (tenant and
dispatch ids) to the outbox. The outbox handler queues one JobRunr job with a deterministic id. The
job resolves the recipient and the template and sends; it holds no text. A recipient with no
address for the channel ends `SKIPPED` (`failure_code` `NO_ADDRESS`). A channel that is switched off (`finaxis.sms.provider=NONE`, or email
disabled) ends `SKIPPED` (`CHANNEL_OFF`). Only the gateway call is a job step; the template and
language are written just before it, so a retry that sends nothing keeps them. A `SENT` or
`SKIPPED` row is never written again. A failure is retried by the ADR 0063 policy (about three days),
`PENDING` with the failure kind in `failure_code` until retries end, then `FAILED`; the first and
final failure are audited. SMS leaves by `finaxis.sms.provider` (`LOG`, refused in production, or
`NONE`); no provider adapter exists yet. `RecipientDirectory` is given the message's subject id:
`member` fills `due_date` (`dd-MM-yyyy`) from the KYC review, identifier or document it names
(#546c). `member.acknowledgement.requested` needs `code`, which its producer must add; until then
such a message ends `FAILED`.

Privileges: `SELECT, INSERT`, `UPDATE (template_id, language, status, attempts,
provider_reference, failure_code, updated_at, updated_by, row_version)`.

## Application, change and life after admission

### `member_revision`

Owner `member`. #545. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `sections` | `TEXT[]` | no | Any of `HOME_BRANCH`, `IDENTITY`, `ADDRESSES`, `LANGUAGE`, `IDENTIFIERS`, `RELATED_PARTIES`, `EMPLOYMENT`, `SIGNATORIES`, `DOCUMENTS` |
| `payload_enc` | `TEXT` | no | Old and new values, one envelope (at most 64 KiB plaintext) |
| `base_row_version` | `BIGINT` | no | Member version the proposal was made against |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |
| `proposed_by` | `UUID` | no | |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Both or neither; set when not pending |
| `decision_reason` | `TEXT` | yes | Required on `REJECTED` |

The payload is the erasable record of old and new values (D9, P11); the change log holds them
masked. `uq_member_revision_pending`: one `PENDING` per `(organisation_id, member_id)`. An approver
or rejecter differs from `proposed_by` while the member-changes switch is on (a service rule since
`V110`, which dropped the `CHECK`); a
withdrawal is the proposer's (`CHECK`).
Privileges: `SELECT, INSERT`, `UPDATE (status, decided_by, decided_at, decision_reason,
payload_enc, updated_at, updated_by, row_version)`; `payload_enc` for re-key and erasure.

### As built (#545b)

`V88__member_revision.sql` creates the table, adds `member_document.member_revision_id` and the
`PROPOSED` document status (a proposed file is not the member's until approval), seeds
`member_change.approve` and the `member.contact.changed` SMS template (`en`, `sw`; sending it is
#545c's).

- A change holds several sections, each a full replacement, and a section equal to what the member
  holds is refused. `DOCUMENTS` is declared at proposal and is the only way files are attached.
- The payload is versioned JSON of old and new values, sealed under the context
  `member_revision.payload_enc:<id>`. The member's version does not move on a proposal.
- The access export reads the subject's role from other members' changes with signatories, both
  sides, by opening each (no plaintext index of who is named).

### As built (#545c)

No migration. Approval refuses an erased payload and old values the member no longer holds, applies
the sections through the draft's appliers, promotes `PROPOSED` documents to `CURRENT` (superseding
only the ones the proposer named for them, held as `documentReplacements` in the sealed payload, and
the current photo or signature; their files are kept), records `identity_verification` rows for the
typed official numbers, marks the new identifiers live last, reruns the completeness checks and
writes masked `configuration_change` rows that name the approver.

### `kyc_review`

Owner `member`. #546. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `due_on` | `DATE` | no | |
| `status` | `TEXT` | no | `DUE`, `PENDING_APPROVAL`, `COMPLETED`, `CANCELLED` |
| `completed_on` | `DATE` | yes | Set exactly when `COMPLETED` |
| `outcome` | `TEXT` | yes | `CONFIRMED`, `UPDATED` |
| `submitted_by`, `submitted_at` | `UUID`, `TIMESTAMPTZ` | yes | Maker; neither while `DUE` |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Checker; differs from the maker while the KYC-reviews switch is on, a service rule since `V110` dropped the `CHECK` |
| `return_reason` | `TEXT` | yes | 1-500; the latest return; erasable |
| `last_reminder` | `TEXT` | yes | `DUE_30`, `DUE_7`, `EXPIRED`; written by #546c |

One open (`DUE`, `PENDING_APPROVAL`) review per member; index `(organisation_id, due_on, id)` where
open. A returned submission goes back to `DUE`. Privileges: `SELECT, INSERT`, `UPDATE` on `status,
completed_on, outcome, submitted_by, submitted_at, decided_by, decided_at, return_reason,
last_reminder, updated_at, updated_by, row_version`.

### As built (#546b)

`V89__member_kyc_review.sql` creates the table. No permission is added.

- Dates come from the tenant's pack (`kyc_refresh_months`). Admission opens a review due
  `admitted_on` plus the interval, in its transaction; an approved review opens the next, counted
  from `completed_on`. A pack without the key, or a tenant with no pack, opens none; an open review
  stays when the key goes. A changed interval applies from the next review.
- A member with no open review when the key appears is opened by
  `KycReviewSchedule.openMissing` (500 a call; the daily job of #546c is its one caller): the
  later of the last completion or admission plus the interval and today plus
  90 days; a date moved to the 90th day is then spread over up to 12 months (never more than the
  interval) by a fixed offset of the member.
- Routes: `GET /members/{member_id}/kyc-reviews`, `GET /kyc-reviews` (open ones) and
  `POST .../kyc-reviews/{review_id}/{submit,withdraw,approve,return}`. `member.capture` submits and
  `member_change.approve` decides, never the submitter. Lock order: member, review, business date.
- Submission and approval require an active, dormant or suspended member, no pending change and the
  identifiers and documents submission of an application requires, none expired. Verification of
  numbers, next of kin, nominees, consents and signatories are not rechecked.
- `outcome` is `UPDATED` when a change was approved since the last completed review, else
  `CONFIRMED`. A change approved between submission and approval counts too.
- Standing: `kyc_due_on` is the open review's date and `KYC_EXPIRED` applies from the day after it.
- `return_reason` is in the access export and nulled by erasure.
- `CANCELLED` is written by the completion of an exit (#547c) only.

### As built (#546c): the daily job and reminders

`KycReviewDailyJob` (`kyc-review-daily`, `finaxis.member.kyc-review.schedule`, default 04:10) runs
`KycReviewDaily` for every `ACTIVE` tenant that has a business date
(`MemberTenantDirectory`, implemented by `lifecycle`). No table, column or permission is added.

- It opens missing reviews (`openMissing`, until a batch is not full), then asks for reminders.
  Either part failing for a tenant is logged by class name and leaves the other part and the other
  tenants. Meters `finaxis.member.kyc_review.opened`, `.reminders` and `.failed_tenants`, and one
  log line: counts only.
- Stages: `DUE_30` (30 to 8 days before), `DUE_7` (7 days before up to the date) and `EXPIRED`
  (after it). Only the stage a date is in is sent, so a skipped day is caught up and nobody gets
  two stages at once. `DUE_30` and `DUE_7` send `member.kyc.due`, `EXPIRED`
  `member.kyc.expired`. The dedupe key is `kyc:<record id>:<stage>`.
- **Reviews:** `DUE` ones only; a submitted review waits for staff, not for the member.
  `last_reminder` and the message commit together, 500 to a transaction, the review rows locked
  and a locked one left for the next run. The review's `row_version` does not move.
- **Identity numbers and documents:** what standing reads as expiry (current identifiers; current
  `ID_SCAN`, `REGISTRATION_CERTIFICATE` and `MANDATE` documents), with or without a review
  interval. A number and a document of one member expiring on one day are one message. The dedupe
  key alone stops a repeat; a date more than 30 days past is no longer reminded.
- Members active, dormant or suspended and not erased are reminded; a tenant that is not
  `ACTIVE` sends nothing and opens nothing.

`MemberStandings` (#546a) needs no table: it reads the member's status, signatories and the
`expires_on` of current identifiers and documents (ADR 0062, "Member standing"). Another module adds
a reason of its own through `MemberStandingContributor`: `shares` answers `SHARE_BUILDUP_OVERDUE`
(#560) and `deposits` `BOSA_CONTRIBUTION_OVERDUE` (#598).

### `member_consent`

Owner `member`. #542. APP, TENANT. Append-only: no `created_*`, `updated_*` or `row_version`.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `purpose` | `TEXT` | no | `PROCESSING`, `MARKETING`, `CREDIT_BUREAU` |
| `channel` | `TEXT` | yes | `SMS`, `EMAIL`, for `MARKETING` only; null = every channel |
| `granted` | `BOOLEAN` | no | A refusal or withdrawal is a new row with false |
| `method` | `TEXT` | no | `SIGNED_FORM`, `IN_PERSON`, `SMS` |
| `wording_version` | `TEXT` | no | 1-40 of letters, digits, `.`, `_`, `-` |
| `recorded_at`, `recorded_by` | `TIMESTAMPTZ`, `UUID` | no | The latest row is in force |
| `given_on` | `DATE` | yes | The date a legacy import states (`V98`) |

Index `(organisation_id, member_id, purpose, recorded_at DESC, id DESC)`.
Privileges: `SELECT, INSERT`.

### `data_subject_request`

Owner `member`. #542. STD, TENANT.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `kind` | `TEXT` | no | `ACCESS`, `RECTIFICATION`, `ERASURE`, `OBJECTION`, `CONSENT_WITHDRAWAL` |
| `received_on` | `DATE` | no | Not after the business date |
| `due_on` | `DATE` | yes | `>= received_on`; null only for a `CONSENT_WITHDRAWAL` |
| `status` | `TEXT` | no | `OPEN`, `COMPLETED`, `REFUSED` |
| `outcome_code` | `TEXT` | yes | `FULFILLED`, `PARTLY_FULFILLED`, `NO_ACTION_NEEDED`, `ERASED` |
| `refusal_reason` | `TEXT` | yes | Required on `REFUSED`, 1-500 |
| `completed_by`, `completed_at` | `UUID`, `TIMESTAMPTZ` | yes | Set when completed or refused |

Index `(organisation_id, due_on) WHERE status = 'OPEN'` and `(organisation_id, member_id)`. `CHECK`:
an `ERASED` outcome is an `ERASURE` whose `completed_by` differs from `created_by`. An access export
is served, not stored. Privileges: `SELECT, INSERT`, `UPDATE (status, outcome_code,
refusal_reason, completed_by, completed_at, updated_at, updated_by, row_version)`.

### As built (#542)

- **Consent.** `POST` and `GET /api/v1/members/{member_id}/consents`. No row means no
  (`MemberConsents.allows`, the latest entry for the channel or for every channel). Withdrawing a
  consent in force opens a `CONSENT_WITHDRAWAL` case; membership is unaffected. No product message
  is marketing yet, so nothing calls the port.
- **Requests.** `/api/v1/data-subject-requests`. `due_on` is `received_on` plus the pack's
  `data_subject_response_days`; no pack version holds it yet, so the officer states it. A
  withdrawal's case then has none and is never overdue. `?overdue=true` and the daily
  `data-subject-reminder` job (a `WARN` with counts only) show the late ones.
- **Export.** `GET /{request_id}/export` for an open `ACCESS` request, a JSON attachment read from
  one snapshot: the register entry, every identifier, verification, address, related party,
  employment and signing relation (ended and replaced ones marked with `ended_at`), the status
  history, consents and requests, and each document's metadata (#543a; not the file). The member's
  own sealed values are in full; a related party's
  contacts and identification number are masked. The audit trail is not in it. Its rate-limit policy is `member-data-export`, 5 a minute.
- **Erasure.** `POST /{request_id}/approve-erasure` with the retyped `confirmation`, by someone
  other than the recorder. Closes the member's other open requests and records one configuration
  change per group or joint member the person signed for. Retained on an employment: `employer_id`,
  `from_date`, `to_date` (accepted). Refused
  for a current member, an application in progress (withdraw or reject it first) and a former
  member within `member_exited_retention_years` (a tenant setting, 7-100, no default; unset
  refuses). Drafts, rejected and withdrawn applications are erased at once. `GET
  /expired-records` lists applications closed a year ago or more and former members past the
  retention period; the system never erases by itself.
- **`V86` also grants `UPDATE (payroll_blind_index)` on `member_employment`**, which erasure nulls
  with the number.

### `member_status_request`

Owner `member`. #547a, `V93`. STD, TENANT. A suspension, its lifting or a reactivation, proposed by
one person and decided by another.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `kind` | `TEXT` | no | `SUSPEND` (from `ACTIVE`), `LIFT` (from `SUSPENDED`), `REACTIVATE` (from `DORMANT`) |
| `reason` | `TEXT` | no | 1-500; the history reason once approved |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` |
| `requested_by` | `UUID` | no | |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Null exactly while `PENDING`; a withdrawal's are the requester's |
| `decision_reason` | `TEXT` | yes | Set exactly when `REJECTED` |

One `PENDING` request per member. The member is unchanged until approval. No `CHECK` compares the
decider with the requester: the second person is the tenant's switch (ADR 0066).
Privileges: `SELECT, INSERT`, `UPDATE (reason, status, decided_by, decided_at, decision_reason,
updated_at, updated_by, row_version)`; `reason` and `decision_reason` for erasure.

### `member_exit`

Owner `member`. #547, `V93` (written from #547b). STD, TENANT.

As built (#547b): the request locks the member, then the business date; every later act the member,
then the exit, then the business date. `row_version` is the exit's. The exit's two document columns
name its current evidence; a replaced file is superseded and destroyed, and on withdrawal the files
are superseded and kept. Change requests ignore them (they neither count towards a type's limit nor
are replaced). A withdrawal from `effective_on` onwards sets the three `withdrawal_*` columns and
waits; a rejection or a take-back keeps it in `member_exit_dropped_cancellation` and clears them. A
completion refuses while they are set.

A completion (#547c) stores `clearance` as `[{"product": …, "reasons": [...]}]`, one entry per
product asked, sets `decided_by` and `member.exited_on` (the business date), and takes
`member_exit.approve` (`V97`).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `exit_kind` | `TEXT` | no | `VOLUNTARY`, `DECEASED`, `EXPELLED` |
| `notice_given_on`, `effective_on` | `DATE` | no | `effective_on >= notice_given_on` |
| `previous_status` | `TEXT` | no | `ACTIVE`, `DORMANT` or `SUSPENDED`; a withdrawn exit returns to it |
| `death_record_document_id` | `UUID` | yes | The member's own document; required to complete `DECEASED` |
| `signed_form_document_id` | `UUID` | yes | The member's own document; required to complete a voluntary exit only under `member_exit_signed_request_required` (decision 45), so no `CHECK` asks for it |
| `resolution_reference` | `TEXT` | yes | 1-100; required to complete `EXPELLED` |
| `status` | `TEXT` | no | `REQUESTED`, `WITHDRAWN`, `COMPLETED` |
| `clearance` | `JSONB` | no | Product codes and reason codes only; an array |
| `requested_by` | `UUID` | no | |
| `resolution_recorded_by` | `UUID` | yes | Who stated the resolution reference after the request (`V97`) |
| `withdrawal_requested_by`, `withdrawal_requested_at`, `withdrawal_reason` | | yes | A withdrawal waiting for a second person, needed after the effective date (decision 46) |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Null exactly while `REQUESTED`; a second person under the tenant's switch (ADR 0066) |

One `REQUESTED` exit per member. `V93` seeds no exit permission: `V97` seeds
`member_exit.approve`, with its audit call site.
Privileges: `SELECT, INSERT`, `UPDATE (death_record_document_id, signed_form_document_id,
resolution_reference, status, clearance, withdrawal_requested_by, withdrawal_requested_at,
withdrawal_reason, decided_by, decided_at, updated_at, updated_by, row_version)`; erasure overwrites
`resolution_reference` and clears `withdrawal_reason`.

### `member_exit_dropped_cancellation`

Owner `member`. #547, `V95`. STD, TENANT. A cancellation of an exit that waited and was rejected or
taken back; personal data, no row is deleted.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id`, `member_exit_id` | `UUID` | no | FK(member), FK(member_exit) |
| `outcome` | `TEXT` | no | `REJECTED`, `TAKEN_BACK` |
| `requested_by`, `requested_at` | `UUID`, `TIMESTAMPTZ` | no | Who asked |
| `request_reason` | `TEXT` | yes | 1-500 |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | no | Who rejected or took it back |
| `rejection_reason` | `TEXT` | yes | 1-500; set exactly for `REJECTED` |

Privileges: `SELECT, INSERT`, `UPDATE (request_reason, rejection_reason, updated_at, updated_by)`,
the reasons for erasure.

### `member_acknowledgement`

Owner `member`. `V94` (#548a). STD, TENANT. One request that a member agree to something a
product holds. **No amount column**: what a guarantee is worth is the product's.

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `member_id` | `UUID` | no | FK(member) |
| `purpose` | `TEXT` | no | `GUARANTEE` |
| `subject_ref` | `UUID` | no | The product's own id of what is agreed to |
| `status` | `TEXT` | no | `PENDING`, `CONFIRMED`, `DECLINED`, `EXPIRED`, `CANCELLED` |
| `expires_at` | `TIMESTAMPTZ` | no | Expired from this instant on |
| `method` | `TEXT` | yes | `SMS_CODE`, `SIGNED_FORM`; set exactly when confirmed |
| `code_hmac` | `BYTEA` | yes | 32-byte MAC of the SMS code, never the code (#548b) |
| `code_expires_at` | `TIMESTAMPTZ` | yes | With `code_hmac` |
| `codes_sent`, `failed_attempts` | `INTEGER` | no | Codes asked for; tries taken on the code held |
| `signed_form_document_id` | `UUID` | yes | FK(member_document), a `GUARANTOR_FORM` |
| `recorded_by`, `recorded_at` | `UUID`, `TIMESTAMPTZ` | yes | Who uploaded the form |
| `confirmed_by`, `confirmed_at` | `UUID`, `TIMESTAMPTZ` | yes | Who confirmed it |
| `decided_at` | `TIMESTAMPTZ` | yes | Set exactly when no longer `PENDING` |

One `PENDING` per `(organisation_id, member_id, purpose, subject_ref)`. A pending row past
`expires_at` reads `EXPIRED` and takes no act; its row is rewritten only when a successor for the
same subject is made. `confirmed_by` may equal `recorded_by`: the second person is a tenant
switch, so no `CHECK` can state it. Privileges: `SELECT, INSERT` and a column-level `UPDATE` of
`status`, `method`, `code_hmac`, `code_expires_at`, `codes_sent`, `failed_attempts`,
`signed_form_document_id`, `recorded_by`, `recorded_at`, `confirmed_by`, `confirmed_at`,
`decided_at`, `updated_at`, `updated_by` and `row_version`; no `DELETE`.

As built (#548a):

- **Eligibility** (`GuarantorEligibility`): no restriction on the member's standing, member type
  `INDIVIDUAL`, and no code from a product's `GuarantorCheck` (none exists yet). It is checked when
  a request is made, when a form is uploaded and when it is confirmed.
- **Signed form**: `member.capture` uploads it (a `GUARANTOR_FORM` document; `V94` widens
  `chk_member_document_type`); `member.approve` confirms or returns it. With
  `require_maker_checker_for_guarantor_forms` (ADR 0066) on (the default) the confirmer is not the uploader;
  off, the uploader may confirm their own, audited `HIGH` with `selfApproved`. A returned, declined
  or cancelled request's form is removed and its file destroyed.
- **SMS code** (#548b, no migration). A request texts a code when it is made, if the deployment
  has an SMS provider and the member a current phone number; `resend` texts another. `codes_sent`
  counts the codes asked for (at most 5) and names each send, `acknowledgement-code:<id>:<n>`.
  The six digits are made inside the send job's once-only step (the `OneTimeValues` port) and
  exist in memory only: `code_hmac` is their MAC under the tenant's blind-index key, bound to the
  row, and `code_expires_at` is 15 minutes on. Only the latest send may mint, so a job retried
  after a `resend` ends `SKIPPED` (`SUPERSEDED`); a retry of the latest send mints a new code,
  which ends the one before. `resend` clears the code and `failed_attempts`.
  `failed_attempts` is taken (at most 5 a code) in a transaction of its own before the code is
  compared, so a refusal cannot roll a try back and parallel guesses cannot exceed the limit; a
  matching code gives its try back, and is cleared. Neither a mint nor a try moves `row_version`.
  A confirmed row is `SMS_CODE`, with no `confirmed_by`: the code is the member's own proof.
- **Erasure** cancels what is pending; the rows stay. The access export lists them.

### `member_import_batch`

Owner `member`. #549. STD, TENANT. As built in #549a (`V96`).

| Column | Type | Null | Notes |
| --- | --- | --- | --- |
| `stored_object_id` | `UUID` | no | FK(stored_object); the uploaded file, AES-256-GCM |
| `status` | `TEXT` | no | `VALIDATING`, `INVALID`, `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `APPLIED`, `FAILED` |
| `row_count`, `member_count`, `error_count`, `warning_count`, `flagged_count` | `INTEGER` | no | `>= 0`, from the dry run |
| `highest_legacy_number` | `BIGINT` | yes | Highest counter value the file's member numbers stand for |
| `report` | `JSONB` | no | Line numbers, column names and closed codes only, no values; at most 5,000 |
| `proposed_by` | `UUID` | no | |
| `decided_by`, `decided_at` | `UUID`, `TIMESTAMPTZ` | yes | Set for a decision or withdrawal |
| `decision_reason` | `TEXT` | yes | Why it was rejected; staff text |
| `applied_at`, `failure_code` | `TIMESTAMPTZ`, `TEXT` | yes | When applied; why it `FAILED` |

One open batch (`VALIDATING`, `PENDING`, `APPROVED`) per tenant, by a partial unique index.
`member.import_batch_id` names the batch that brought a member in (written when it is applied). It
opens the identity check to the admitted member, keeps the batch's uploader and approver from
making it, and makes a KYC review wait for it (#549c). A `MEMBER` line may end with `exit_reason`
(#550), kept in `member.imported_exit_reason`: no message reaches a member recorded `DECEASED`,
there or by a `member_exit`. Who decides is
the service's rule under the tenant switch, not a `CHECK` (ADR 0066).

Privileges: `SELECT, INSERT`, `UPDATE` of the status, count, report, decision, outcome and stamp
columns; no `DELETE`.

**Retention.** The row holds no member data, so it has no eraser and no export entry and is kept as
the record of the import. The file holds member data and is destroyed (key first, P2) when the
batch turns `INVALID`, `REJECTED`, `WITHDRAWN`, `APPLIED` or `FAILED`.

## Erasure

Built in #542; each later table adds its own eraser (P15). `member.erased_at` marks the member.

| Data | On erasure |
| --- | --- |
| `NOT NULL` names and other required text (`display_name`, `first_name`, `last_name`, `full_name`, `relationship`, `line_1`) | Overwritten with a constant |
| Optional personal columns, `member.imported_exit_reason` among them | Nulled; free text (reasons, references) blanked, or a constant where a `CHECK` requires text |
| `member_identifier.value_enc`, `blind_index` | A sealed empty string; random bytes |
| `payroll_number_enc`, `payroll_blind_index`, other optional envelopes | Nulled |
| `member_employment.employer_id`, `from_date`, `to_date` | Retained (accepted) |
| `member_signatory.role` (the member's, and those naming them) | Overwritten; the row is ended |
| `data_subject_request.refusal_reason` | Overwritten with a constant |
| `member_address.country_code` | `ZZ` (no country) |
| `member_revision.payload_enc`, `decision_reason` | A sealed empty string; `[erased]` where a reason was given, and for a rejection made afterwards |
| The member's signatory role in other members' `member_revision.payload_enc` | Overwritten on both sides, whatever the change's status, and re-sealed |
| Documents | Key destroyed at once (`PURGING`), then deleted from the store (`PURGED`) |

A never-admitted applicant has no ledger history, so no financial retention wait; a former member
waits out `member_exited_retention_years` (O8). Rows are kept and ids stay, so financial records
and history stay whole. `member_transition_log.metadata_jsonb` is append-only and is not erased, so
nothing personal may be written to it.

## Constraints and uniqueness

| Rule | Enforced by |
| --- | --- |
| Member number unique per tenant | `uq_member_number` |
| Number exactly when admitted; rejected takes none | `chk_member_number_admitted` |
| Identifier unique per type among live ones, email excepted | `uq_member_identifier_live` |
| Payroll number one employment's per employer on each day | `ex_member_employment_payroll` |
| One blind-index key per tenant | `tenant_blind_index_key` unique |
| Current address per type | `uq_member_address_current` |
| Employment periods do not overlap | `ex_member_employment_no_overlap` |
| Approved by-law versions do not overlap; one pending | Exclusion and partial unique index |
| One pending revision, open KYC review, requested exit, pending acknowledgement | Partial unique indexes |
| Signatory pair once while current; never itself | Partial unique and `CHECK` |
| Checker is not maker | Service, under the tenant switch of each decision (ADR 0066; `V110` dropped the `CHECK`s on by-laws, employer, revision and KYC review); `CHECK` on erasure |
| Nominees total 100% | Service, under the member lock (spans rows) |
| Enough signatories for the mandate | Service |

## Sub-issues and migrations

At most one migration each was planned, and numbers are taken at merge. As built, #547 took
three (`V93`, `V95`, `V97`), #549 two (`V96`, `V98`) and #550 four (`V92`, `V109`, `V110`,
`V111`).

| Sub-issue | Migration contents | Needs tables from |
| --- | --- | --- |
| #531 | None (ADR 0062 and this document) | |
| #532 | `member`, `member_person`, `member_address`, `member_transition_log`; `SACCO_MEMBER` backfill; `member.*` permissions | `V1` |
| #533 | None (API rename only, P9) | |
| #534 | `bylaw_policy_version`, `bylaw_parameter`; `bylaw.*` | After #532 |
| #535 | `stored_object` | `V1` |
| #536 | `notification_template` (with defaults), `notification_dispatch` with its recipient columns; template permissions | `V1` |
| #537 | `tenant_blind_index_key`, `member_identifier` | #532 |
| #538 | `identity_verification`; `member_identity.verify` | #537 |
| #539 | `member_related_party` | #532 |
| #540 | `employer`, `member_employment`; `employer.*` | #532, #537 |
| #541 | `member_signatory`, `member.mandate_rule` | #532 |
| #542 | `member_consent`, `data_subject_request`, `member.erased_at`; their permissions | #532 |
| #543 | `member_document` | #532, #535 |
| #544 | None | |
| #545 | `member_revision`; `member_change.approve` | #532 |
| #546 | `kyc_review` | #532 |
| #547 | `member_status_request`, `member_exit`; status permissions, nominee templates (`V93`); `member_exit_dropped_cancellation` (`V95`); `member_exit.approve` (`V97`, #547c) | #532, #543 (via #546) |
| #548 | `member_acknowledgement` | #532, #543 (via #546) |
| #549 | `member_import_batch`; `member.import`, `member.import_approve` (`V96`); `member_consent.given_on` (`V98`) | #532, #535, #537 |
| #550 | `V92`: `maker_checker_switch_request`; `maker_checker_switch.disable`; `V109`: stored switch-offs retired; `V110`: the second-actor `CHECK`s of `V77`, `V84`, `V88` and `V89` relaxed; `V111`: `member.imported_exit_reason` | #534, #540, #545, #546, #549 |

## Open points

Owner decisions O1-O8 in [ADR 0062](../adr/0062-member-register-kyc-and-lifecycle.md) are
decided. The retention periods (O8) are still to be confirmed against law. Also open:

1. **Proposed columns.** `member_import_batch`, the code sets (consent purposes, KYC, request and
   exit statuses), `superseded_at`, `payment_reference`,
   and the `tenant_blind_index_key` name have no source; the
   sub-issue that builds each confirms them.

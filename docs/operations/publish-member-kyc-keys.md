# Publishing the member KYC keys, and preparing a development tenant (#543)

A member is submitted, and so admitted, only where the tenant's bound pack states the KYC keys of
[ADR 0062 P3](../adr/0062-member-register-kyc-and-lifecycle.md). **No seeded pack version
holds all of them**, so until a version that does is published, `submit` answers
`409 regulatory.parameter_missing`. Publishing is a platform act by two people. `V100` seeds one, for
Kenya: `entity_required_documents` with `ADMISSION_PERMISSION` only. Replace it with the full list.

## Publishing, on any environment

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds plus the keys below, cited
   `owner decision dd-MM-yyyy` with the date of the decision.

   | Key | Tanzania | Kenya |
   | --- | --- | --- |
   | `member_identity_document` | `["NATIONAL_ID"]` | `["NATIONAL_ID","PASSPORT"]` |
   | `member_tax_identifier_required` | `true` | `true` |
   | `individual_required_documents` | `["PHOTO","ID_SCAN","PROOF_OF_PAYMENT"]` | `["PHOTO","SIGNATURE","ID_SCAN"]` |
   | `entity_required_documents` | `["REGISTRATION_CERTIFICATE","MANDATE","ADMISSION_PERMISSION"]` | same |
   | `entity_required_identifiers` | `["REGISTRATION_NUMBER","TAX_ID"]` | same |

   **None of these values is verified against a legal text** (ADR 0062 O1).

   `ADMISSION_PERMISSION` is the permission that lets a group or company join: in Tanzania the
   Registrar's written permission (Cooperative Societies Act 2013, s.49(1)), in Kenya the
   resolution of the general meeting (Co-operative Societies Act, Cap. 490, s.16). Both were read
   on public copies: confirm them against the current text. Leave it out where the law asks for no
   permission, and then the platform does not ask for one.

   `PROOF_OF_PAYMENT` in the list does not itself require anything: a proof of payment is asked for
   only when the by-law entrance fee is above zero.
2. **Choose the effective date.** It must be after the start of the latest version and after the
   business date of every tenant bound to the pack. In Tanzania version 2 starts on 2027-01-01, so
   2027-01-02 at the earliest. In Kenya read the start of `V100`'s version, 2027-01-02 or later. If `V66` skipped, seed the weekend first
   (`docs/operations/regulatory-weekend-seed.md`).
3. **Submit** it (the maker), then **approve** it as a second platform person
   (`.../versions/{version_id}/submit` and `.../approve`).

## Once a review interval is published

With `kyc_refresh_months` in force, the daily `kyc-review-daily` job
(`finaxis.member.kyc-review.schedule`) opens a review for each member admitted before it: none due
within 90 days, those spread over up to twelve months. Members are reminded by SMS and email 30
and 7 days before a date and once it has passed. It does the same for an expiring identity number
or document, which needs no interval.

## A development tenant

`scripts/local-member-kyc.sh` does the above for `KE-SASRA-NWDT` on a local environment, then
creates a tenant on the version's first day with `local.admin` and `local.checker` as its
administrators, and approves by-laws with an entrance fee of zero. Start the application with the
`local` profile first:

```bash
docker compose up -d postgres redis keycloak seaweedfs
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun    # in another shell
scripts/local-member-kyc.sh
```

The `local` profile makes both identities platform super administrators. A member then needs two
people: capture and submit as `local.admin`, verify, approve and admit as `local.checker`, because
whoever captured or submitted may do none of the three
(unless the tenant turned the identity-verification and applications switches off).

To let the tenant's only person invite the second, the script writes
`require_maker_checker_for_user_invites` `false` straight into the compose database and turns it on
again once `local.checker` is in. No API can do this for one person (ADR 0066). It is a development
shortcut: do not copy it to a shared or production environment.

`FINAXIS-LOCAL` is left as it is, on its own pack version and business date.

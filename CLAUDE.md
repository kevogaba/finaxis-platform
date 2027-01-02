# Project Guidance

Canonical rules for this repository. `AGENTS.md` points here; keep this file authoritative
and update it (not a copy elsewhere) when a rule changes. Prefer pointing to `docs/` over
restating detail here.

Kotlin-first Spring Boot Web MVC OAuth2 resource server on Java 25. Prefer Kotlin for
application code; do not add Java to new code without a specific framework/runtime reason,
and document that reason in the change.

Hexagonal layers: `domain` (framework-independent model/value objects), `application` (ports
and use-case services), `adapter` (persistence/web/security/messaging inbound & outbound),
`config`. Before changing code, ask whether the approach is overly complex; simplify while
preserving security boundaries and testability.

## Implementation status

Modules (`com.finaxis.platform`): `iam` (identity, authorization, active-organisation context,
roles, permissions, and user REST adapters), `lifecycle` (organisation/branch/user/membership
FSMs, tenant setup, business date, audit views, the business calendar (market holidays, tenant and
branch closures and the `BusinessCalendar` port, #507, whose profile is read from the tenant's
bound pack through `regulatory::policy`, which `lifecycle` may depend on, and REST adapters),
`accounting`
(general-ledger boundary, posting contracts, the fiscal-calendar and chart-of-accounts schema
with their lifecycles, the journal schema, the synchronous posting engine, versioned posting rules,
reversal, control-account reconciliation, manual journals, the daily-balance projection, the trial
balance, GL ledger and financial-statement read models, and the sub-ledger statement contract
(`docs/architecture/subledger-statements-and-balances.md`) - see
`docs/architecture/accounting-module-boundary.md`; REST adapters from #52 cover the chart of
accounts, the fiscal calendar and period close, the posting rules, the manual journals and the
posted journals (search, detail, by number, lineage and reversal) and reconciliation (runs, a
break's sign-off, the control-account filter on the chart, rebuild history) and the reports (trial
balance, account ledger with its sealed cursor, roll-up, balance sheet, income statement, and
#526's cash flow and changes in equity over the pack's reporting lines, with `comparative` years,
branch-aware for `accounting_report.view` and rate-limited by `accounting-report`) and a bounded
trial-balance CSV export (`accounting_report.export`, rate-limited by `tenant-export`), ADR 0051,
and `/accounting/approvals`, the one list of what awaits an accounting approval (ADR 0038, amended:
a new maker-checker type joins `AccountingApprovalType` and its store);
the recurring job `accounting-proof-sweep`, hosted by lifecycle, proves the daily-balance
projection, reconciles every control account, proves the projection of every foreign-currency
account (#443) and
proves each tenant's recent journals against their lines (#361, the detector for what the owner
can write past `V46`'s commit-time check), its journal counter and the gaps in its newest entry
numbers, the posting-rule windows of its recent postings (#450) and how far the daily-balance
projection is behind across tenants (#451, an aggregate: no tenant label) and the suspense and
clearing accounts above a tenant-approved threshold (#449), the realised-FX line of its recent
journals (#489) and the zero profit-and-loss balance of its newest closed fiscal year (#370) on a
schedule,
`docs/operations/accounting-proof-sweep.md`), `notifications` (outbox handler → JobRunr job),
`regulatory` (epic #501, ADR 0060: the pack schema of `V59`, its `regulatory_pack.*` permissions,
the pack-version lifecycle, the `RegulatoryPolicy` read path (`regulatory::policy`) and the tenant
binding of `V65` (#512, the base-package port `TenantRegulatoryBindings`); see "Partly built"),
`common` (reusable transitions/audit/context/persistence/web infra, the outbox and job-worker
upkeep, and the failure model of external calls), `config`. The period-end FX revaluation run, its close guard and routes (#445, ADR 0055)
exist, and so does realised gain or loss at settlement (its decision 9, #489, ADR 0058,
`V57`) and the year-end close (#370, ADR 0059, `V58`). #53's meters (ADR 0052),
their alert documentation and runbooks exist
(`docs/operations/accounting-observability.md`; no alert rules file is committed).
The accounting go/no-go gate (#54) is recorded in `docs/architecture/accounting-readiness-report.md`:
GO, with two conditions (the bootstrap identities are dealt with before a real environment is
exposed, and a product slice retries `accounting.posting_retries_exhausted`). Read its known limits
before building a balance-bearing product on the posting path.
The E1 gate (#527), in the same report, is **GO for product work** (E2 onward) on the completed
accounting core (ADR 0061, `V69`-`V75`). **It is not a go-live approval**: the go-live conditions
are listed there and open, among them evidence that each environment's bootstrap identities are
dealt with (the first platform administrator it depends on is #719), a published pack
version with the classification schemes and the reserve minimum, the opening sub-ledger detail
providers and the four charts, approved as provisional only.

**Partly built:** the `member` module (epic #530, E2: the SACCO member register, KYC and
lifecycle; ADR 0062 and `docs/database/member-erd.md`). It owns the SACCO member; "membership" in
`iam` and `lifecycle` stays a staff user's access to a tenant. #532 built the descriptor, `V76`, the
member state machine (`MemberLifecycle`, with its transition-log writer), the member number
(`MemberNumberAllocator`, `allocate` and `reserveLegacy`, `MANDATORY`; the tenant's format through
the port `MemberNumberFormatLookup`, implemented by `lifecycle`, which depends on `member`) and the
three `member.*` codes. It also built capture, amendment and reads of a `DRAFT` individual
(`/api/v1/members`; `MemberDraftService`, `MemberQueryService`): the ports `MemberPermissionGuard`
(implemented by `iam`), `MemberBranchLookup` and `MemberBusinessDateLookup` (`lifecycle`), the date
of birth encrypted under the tenant's data key, and `MemberAuditCommands`, the only builder of a
member audit row. A member mutation returns id, status and `row_version` only, and a `MemberActor`
is built by `MemberCaller` only (ADR 0062 P11; `ReadGateRules`). #543 built
the application: `POST .../{member_id}/submit` (the author), `complete-verification`, `return`,
`reject`, `approve`, `admit` and `withdraw` (`MemberSubmissionService`, `MemberReviewService`,
`MemberAdmissionService`,
`MemberWithdrawalService`; `MemberStateChange` is the one write path of `member.status`), and the
`capture-options`, `readiness` and `transitions` reads (`MemberApplicationQueryService`). The
checker of a decision is never the captor or a submitter while its switch is on
(`require_maker_checker_for_identity_verification` for verifying and completing the checks,
`..._member_applications` for return, reject, approve and admit; off, their act is audited `HIGH`
as a self-approval). Submission rules are functions over
member data (`domain/ApplicationRequirements.kt`, `MemberApplicationRequirements`). Admission
(`member.approve`, not the captor or a submitter while that switch is on) checks branch, consent, by-laws and signatories
again, takes the number last (gapless) and charges the fee of the by-law version the application was
submitted under, posted through `MemberAdmissionFee` (#544)
(`scripts/local-member-kyc.sh` prepares a development tenant,
`docs/operations/publish-member-kyc-keys.md`). #537 built a draft's identifiers (`PUT` and `GET
/api/v1/members/{member_id}/identifiers`; `MemberIdentifierService`, the draft's author under the
member row lock, with `MemberDraftLock` shared with amendment): values normalised (a phone number to
E.164, read in the organisation's country through the port `MemberCountryLookup`, `lifecycle`),
encrypted and blind-indexed, and `MemberIdentifierLiveness` (`markLive`, `clearLive`, `MANDATORY`),
which submission calls. It also built `POST /api/v1/members/search` (member number, part of a
name or a whole identifier, one of them; a `@BodyCarriedRead` with its own
`member-search` rate-limit policy, 30 a minute per user, which slows but does not stop guessing a
masked identifier; `MemberQueryService.search`, target-aware `member.view`, summaries only; a
search by identifier writes one independent `member.identifier_search` audit row (actor, type, hit
count, never the value or index), the one exception to a body-carried read changing no state). #539 built a draft's next of kin, nominees and beneficiaries (`PUT` and `GET
/api/v1/members/{member_id}/related-parties`; `MemberRelatedPartyService` and
`MemberRelatedPartyQueryService`; the draft's author writes under
the member row lock; contacts and identification numbers masked for everyone else). A draft's
nominee shares may total below 100.00, never above; `MemberRelatedPartyCompleteness`
(a next of kin for an individual, nominees exactly 100.00) is what submission asks. #541 built joint, group and corporate members (`V85`): the by-laws decide which types
are captured (an individual also with none in force), `PUT` and `GET
/api/v1/members/{member_id}/signatories` replace a draft's mandate rule and individual signatories,
`GET /api/v1/members/{member_id}/mandates` lists whom a member signs for, in viewable branches only,
a signatory who is suspended, leaving or gone is flagged and no longer counts, the port
`MemberMandates` is for `MemberStanding` (#546), and `MemberSignatoryCompleteness`
(submission wants every signatory `ACTIVE`; `requireForAdmission`, enough who still sign, is
admission's); submission also demands the signed mandate document. #542 built the consent
register, data-subject requests and erasure (`V86`): `GET`/`POST
/api/v1/members/{member_id}/consents` (`MemberConsentService`; append-only, no row means no; the
port `MemberConsents`, which no marketing send calls yet) and `/api/v1/data-subject-requests`
(request, answer, export, expired records, and erasure approved by a second person:
`MemberErasureService`, `member.erased_at`; the daily `data-subject-reminder` job). **A new table
holding a member's personal data adds a `MemberDataEraser` and joins the export
(`MemberExportStore`, ended rows included)**. #534 built
the versioned
by-laws (`V77`; `/api/v1/tenant/bylaws`, `BylawPolicyService`,
a proposer and a second approver, unless `require_maker_checker_for_bylaws` is off) and the
`SocietyPolicy` read port (`member::policy`), which a
consumer module depends on. A by-law may be stricter than the pack's `max_exit_notice_days` and
`min_dormancy_months`, never looser (`BylawLegalLimits`; no pack value, no limit): a looser one is
refused at proposal and approval, and one the law overtakes later is flagged on the reads
(`legal_limit_breaches`) while `SocietyPolicy.forTenant` answers the legal limit. `V100` seeds
both for Kenya (`docs/operations/publish-bylaw-limits.md`). **A new by-law the law bounds
is one more entry in that list, never a check of its own.** #540 built the employer
register (`V84`; `/api/v1/tenant/employers`, `EmployerService`: every registration, change,
deactivation and reactivation is approved by a second person (while
`require_maker_checker_for_employers` is on), unless its proposer withdraws it;
the list takes `pending` and a name-or-code `q`), a draft's employments (`PUT` and
`GET /api/v1/members/{member_id}/employments`, the author under `MemberDraftLock`) and the
check-off read port `CheckOffMembers` (`member::check-off`, member ids only, no payroll number).
#543a built a draft's documents (`V87`; `/api/v1/members/{member_id}/documents`;
`MemberDocumentService`, `MemberDocumentQueryService`): raw-body uploads to the document store, the
photo and signature open to `member.view`, every other file also needing `member_document.view`
with each opening audited, a payment reference shown only to the author and to
`member_document.view` holders, the metadata in the access export, and `MemberDocumentErasure`
(a `MemberDataEraser`).
#545 built changes to an admitted member: propose, read, withdraw, reject (`V88`,
`member_revision`) and, with no migration, `POST .../changes/{change_id}/approve`
(`MemberChangeApprovalService`: a second person unless `require_maker_checker_for_member_changes`
is off (a change adding a number a document proves then also needs the identity-verification switch
off), old values still held, numbers typed again, required
files, submission rules on the result, identifiers verified and live, old phone told unless
`member_contact_change_notice_enabled` is `false`). A new change section adds its drift check,
evidence rule and completeness check. An approval supersedes only the documents the proposer named
for a proposed file (`replaces` on its upload, kept in the sealed payload) and the current photo or
signature, never every file of a type; a type keeps at most five current files.
#546a built `MemberStandings` (base package; `of`, and `lockForAct`, `MANDATORY`, the member and
signatory rows `FOR SHARE` and the business date held): status, KYC currency computed on the
business date from identifier and identity, registration and mandate document expiry, the
restriction codes and the mandate; `GET /api/v1/members/{member_id}/standing` (`member.view`,
target-aware); and `MemberBoundaryRuleTests` (outside `member` only its base package, `policy` and
`check-off`, and no member table's generated type).
#546b built KYC reviews (`V89`; `GET /api/v1/members/{member_id}/kyc-reviews`, `GET
/api/v1/kyc-reviews` and `POST .../{review_id}/{submit,withdraw,approve,return}`;
`KycReviewService`, a second person under `member_change.approve` while
`require_maker_checker_for_kyc_reviews` is on): the pack's `kyc_refresh_months`
opens a review at admission and after each approval, and an overdue one makes KYC expired.
#546c built the daily `kyc-review-daily` job (`KycReviewDaily`, `ACTIVE` tenants through
`MemberTenantDirectory`): it opens missing reviews (`KycReviewSchedule.openMissing`, its one
caller) and asks for `member.kyc.due` and `member.kyc.expired` 30 and 7 days before and once
expired, for `DUE` reviews and for expiring identity numbers and documents
(`kyc:<record id>:<stage>`); `RecipientDirectory` gets the subject id for `{due_date}`.
#548a built acknowledgements (`V94`): the ports `GuarantorEligibility` (an individual with no
standing restriction and no code from a product's `GuarantorCheck`) and `MemberAcknowledgements`
(a product's request with an expiry, no amount), and staff routes that upload a signed
`GUARANTOR_FORM`, confirm or return it (a second person unless the tenant switched
`require_maker_checker_for_guarantor_forms` off), decline and cancel; `GET
/api/v1/member-acknowledgements` lists the forms waiting.
#548b built the SMS code (no migration): `AcknowledgementCodes` mints six digits inside the send
job through `common::messaging`'s `OneTimeValues` (only the MAC is stored; only the latest send
mints), `POST .../acknowledgements/{acknowledgement_id}/{resend,confirm}`
(`AcknowledgementCodeService`; 15 minutes, 5 tries taken in their own transaction, 5 codes a request,
its own `member-acknowledgement-code` rate limit) and `sms_available` on the reads. No SMS
provider exists (#800), so in production only signed forms work.
#545b built changes to admitted members (`V88`, `member_revision`; `MemberChangeService`,
`MemberChangeDocumentService`, `MemberChangeQueryService`): propose, attach `PROPOSED` files, read
with masked old and new values, withdraw and reject, one pending change per member. A proposal can confirm a guessed
masked value, so it has its own rate limit
(`member-change-proposal`), answers `member.change_empty` only after every section passed its rules
and records it `DENIED`.
#544 posts the entrance fee at admission:
`member` depends on `accounting::posting` and `accounting::domain`, and only
`LedgerMemberAdmissionFee` calls them (event `MEMBER_ENTRANCE_FEE`, the tenant's own rule and the
setting `member_fee_mapping_set_id`; `docs/operations/entrance-fee-posting.md`). The admit route is
`SERIALIZABLE`; with a fee the officer works in the home branch; `GET
/api/v1/members/{member_id}/admission-fee` reads the fee. **A write that changes what an admission
decides on but not the member row calls `MemberChangeMarker.markChanged` under the row lock.**
#547a built suspension, lifting and reactivation (`V93`; `member_status_request`;
`MemberStatusService`, `MemberStatusRequestQueryService`;
`/api/v1/members/{member_id}/status-requests` and the queue `/api/v1/member-status-requests`):
`member_status.change` asks and withdraws (the requester only), `member_status.approve` decides,
the requester only with the switch `require_maker_checker_for_member_status` off (ADR 0066);
nothing moves until approval; a suspension sends `member.suspended`.
#547b built the exit request, its evidence and cancellation (`member_exit`; `V95`,
`member_exit_dropped_cancellation` keeps both reasons of a rejected or taken-back cancellation;
`MemberExitService`, `MemberExitDocumentService`, `MemberExitWithdrawalService`,
`MemberExitQueryService`; `/api/v1/members/{member_id}/exits` and the queue
`/api/v1/member-exits`): the member is `EXITING` at once, a pending status change refuses the
request, and a cancellation on or after the effective date takes a second person
(`member_exit.approve`, switch `require_maker_checker_for_member_exit_cancellation`).
#547c built clearance and completion (`V97`; `MemberExitCompletionService`, `POST
.../exits/{exit_id}/complete`, `SERIALIZABLE`, `member_exit.approve`, switch
`require_maker_checker_for_member_exit_completion`): every `MemberExitClearance` bean (base
package; **a product that holds something of a member implements it**) is asked for blockers and
then settles in the completion's transaction, and nominees are told of a death. **No message is
sent to a member recorded as dead.**
#549a built the legacy import up to its decision (`V96`, `member_import_batch`;
`/api/v1/member-imports`; `MemberImportService`, `MemberImportDryRun`, `MemberImportValidation`,
which #549b runs again when it applies): the CSV is stored encrypted and destroyed once the batch
is closed, and a report holds lines, columns and codes only. #549b built approval and applying
(`.../approve`, `MemberImportApply` in a job, `MemberImportWriter`, `V98`): one transaction for
the whole file, rechecked first; the `IMPORT_*` transitions are that writer's alone. #549c opened
the identity check to admitted imported members (`member.import_batch_id`; not the file's uploader
or approver, under `require_maker_checker_for_member_import_verification`), and their KYC review is
approved only once every number a document proves is verified. #550 holds the same rule where a
member change verifies: an importer approves no change that adds such a number
(`MemberImporterExclusion` is the one rule; a new path that writes `VERIFIED` asks it). #550 also
gave the import file an optional `exit_reason` for exited members (`V111`); a member imported as
`DECEASED` is skipped by the recipient directory like one with a `DECEASED` exit.
A new member table is added to that rule's list. A new write of a member's status, identifiers,
documents or signatories takes the member row lock.

**#550's maker-checker switches** (ADR 0066) govern the member decisions, each
`require_maker_checker_for_<name>`, on unless stored `false`: `bylaws`, `employers`,
`identity_verification`, `member_applications`, `member_changes`, `kyc_reviews`, `member_status`,
`member_exit_cancellation`, `member_exit_completion`, `guarantor_forms`, `member_import` and
`member_import_verification`. Erasure has none. Member changes being switchable carries a SASRA
12.a warning. Migrations: #547 took three (`V93`, `V95`, `V97`), #549 two (`V96`, `V98`), and
#550 `V92` and `V109`-`V111`. The E2 gate's report is
`docs/architecture/member-readiness-report.md`: the owner signed the epic off on 2026-12-26 and
#550 and #530 are closed. **It is not a go-live approval**: the report's conditions C1-C10 and C12
are open.

#547's dormancy (no migration; `docs/operations/member-dormancy.md`): the daily
`member-dormancy-daily` job (`MemberDormancyDaily`, `ACTIVE` tenants) is the only thing that makes a
member `DORMANT`, as the system actor. A product reports its members' own activity through
`MemberActivity` (base package), with `coversFrom`, the day its history starts; with no provider
running for the tenant, or no `dormancy_months` in the by-laws, nothing happens. **A new move into
`ACTIVE` joins `MemberStateChange.ENTERS_ACTIVE`, so the dormancy clock restarts from it.**

A submitted member's identifiers are verified by `POST` and listed by `GET
/api/v1/members/{member_id}/identifiers/{identifier_id}/verifications` (#538,
`IdentityVerificationService`): the officer types the number from the document and it is compared by
blind index (`VERIFIED` refused on a mismatch), neither the captor nor a submitter may verify while the identity-verification switch is on (both
audited `DENIED`), phone and email are not verified, a national ID takes an ID card, a passport
number a passport, a tax number a tax certificate and a registration number a registration
certificate (`member.document_not_matching`), its `POST` has its own `member-verification`
rate-limit policy (30 a minute per user), and the source is the pack's through the
`IdentityVerification` port, `MANUAL` (`SOURCE_NOT_CONFIGURED` when the pack names NIDA or IPRS)
being the one adapter.

**Partly built:** member messaging in `notifications` (#536): templates, their resolution
(`NotificationTemplateResolver`, language then pack default then `en`) and
`/api/v1/tenant/notification-templates`, and the platform defaults are listed and rewritten at
`/api/v1/platform/notification-templates` (`DefaultNotificationTemplateService`; never created or
switched off there; `row_version` required); the send path (`MemberMessaging`,
`notification_dispatch`, one job per message, `MemberMessageSender`) is built.

**Partly built:** the `shares` module (epic #551, E3). The design is
`docs/adr/0064-member-share-capital-and-dividends.md` (Accepted) and `docs/database/shares-erd.md`,
which every E3 migration transcribes. Its gate, `docs/architecture/shares-readiness-report.md`
(#565), is **GO for product work** since 2026-12-26, not a go-live approval (its go-live conditions
are open), and holds the write-path pattern that deposits (E5) and loans (E6) copy.
Shares are never refunded, in either market (its S1). #553 built the descriptor, `V101` and the share
products with their versioned terms (`/api/v1/tenant/share-products`,
`/api/v1/tenant/share-product-versions`; `ShareProductService`, `ShareProductVersionService`): a
proposer and a second approver, checked at proposal and at approval by `ShareTermsPolicyChecks`
against the pack (`PolicySnapshot.shares`), the by-law `minimum_share_capital` and the mapping set
(`SharePostingEvent.neededBy`). The ports `SharePermissionGuard` (`iam`) and `ShareTenantLookup`
(`lifecycle`) are in its base package; a `ShareActor` is built by `ShareCaller` only, and an audit
row by `ShareAuditCommands` only. The pack keys `share_refund_allowed`,
`compulsory_shares_seizable` and `share_terms_increase_requires_approval` are in no pack version
yet, so a term that needs one is refused `regulatory.parameter_missing`. An act reads its switch
through `ShareApprovalControls`; the declared switches (ADR 0066) are in `shares.application`, never
the base package, where Modulith proxies a bean and its key reads null.
#554 built the share accounts, movements and reversals (`V102`): `ShareMovementService` is the one
writer of `share_movement`, `share_balance` and `share_capital_total` (`ShareLedgerRuleTests`;
`MANDATORY`, inside `PostingTransactions`; locks: the member, the tenant's total, the account), and
every movement is a posted journal in the account's own branch, which never changes. A payment
arrives by `POST /api/v1/share-contributions` (an officer, under a receipt number) or through the
base-package port `ShareContributions` (another module, joining its posting transaction), #555;
each source has its own reference prefix. A repeat of a reference replays,
unless its payment was reversed (`shares.contribution_reversed`). A member may hold at most the
pack's `max_share_ownership_percent` of the capital (in no pack version yet), except that the by-law
minimum is always allowed. Reads are target-aware (`GET /api/v1/share-accounts`, `/{id}`,
`/{id}/movements`, `share_account.view`); `POST /api/v1/share-movements/{id}/reversals` asks for a
reversal and `/api/v1/share-reversals/{id}/{approve,reject,withdraw}` decides it
(`ShareReversalService`): a request that a second person approves, or one step once two people
turned `require_maker_checker_for_share_reversals` off, and never by the person who posted the
payment, whose reversal accounting refuses. **A change to a reversal, transfer or offset answers
with no typed reason** (only the reads show it), so the idempotency record never holds one. No typed text reaches the ledger or an audit row. `member`'s base
package offers `MemberDataEraser`, `MemberHoldings` (the access export) and `MemberRegisterLookup`
to a module that keeps accounts for members.
#556 built the transfers (`V103`; `/api/v1/share-transfers`, `ShareTransferService`): asked by one
person, approved by a second (unless the tenant stores `false` for
`require_maker_checker_for_share_transfers`) with the committee's minute, which moves the shares in
one posting (facts `SHARE_CAPITAL_OUT` and `SHARE_CAPITAL_IN`, each in its account's branch). Its
rules (`ShareTransferRules`: the pack's `share_transfer_allowed` and
`share_transfer_min_holding_months`, in no pack version yet, the terms, the minimum kept, the cap)
are judged when asked and again when approved; an applicant may be named and is admitted first. A
module that lends implements `MemberIndebtedness`.
#557 made shares answer accounting (`V104`): `JooqShareCapitalProof` proves the `SHARE_CAPITAL`
control account, and the sweep counts stored positions an owner's own movements contradict
(`SubledgerProofProvider.positionViolations`; `docs/operations/sql/share-capital-positions.sql`).
`ShareOpeningDetail` answers an opening batch's `SHARE_CAPITAL` line and, in the batch's own
transaction, makes or reverses the `OPENING` movements (`OpeningSubledgerDetail.posted`,
`.reversed`); `PUT` and `GET /api/v1/share-openings/{opening_balance_batch_id}/lines`
(`ShareOpeningService`, the batch's maker, `opening_balance.prepare` and `.view`) state a draft's
member lines, 500 at a time, each member replaced on their own
(`docs/operations/opening-member-shares.md`, the go-live order; `publish-share-keys.md`).
`GET .../totals` adds a batch's stated lines up for each branch.
#439 states an account: `GET /api/v1/share-accounts/{share_account_id}/statement` through
`JooqShareStatements` and accounting's `SubledgerStatementReader` (`accounting::statements`, the
interface a module lists to serve a statement).
#558 built the offsets (`V105`): the port `ShareOffsets` (`MANDATORY`) is how a lending module asks
to pay a member's loan with their shares and approves it, in the transaction that moves the loan;
each part of the loan above zero is its own event (`SHARE_OFFSET_PRINCIPAL`, `_INTEREST`, `_FEES`).
`/api/v1/share-offsets` lists, reads, rejects and withdraws only. An approval waits for the pack's
`share_offset_notice_days`, in no pack version yet.
#559 built draft dividends (`V106`; `/api/v1/dividend-declarations`, `DividendDeclarationService`,
tenant-wide `dividend.view` and `dividend.prepare`): an appropriation's one `DIVIDEND` line funds
one, `shares` reads it through accounting's port `AppropriatedFunds` and answers
`AppropriationDependants`; the job `ComputeDividendJob` works out each account's gross
(`DividendComputationService`, no permission check, one caller). By-law keys `dividend_basis` and
`dividend_eligibility` are optional; `dividend_allowed_bases` is in no pack version.
#562 built the decision and the posting of a dividend (`V108`; `DividendApprovalController`,
`DividendApprovalService`, `DividendReversalService`): capital evidence in the document store,
submit, withdraw, return, approve and reverse. `DividendGates` is the one judge, at submission and
again at approval. The approval queues `PostDividendJob` (`DividendPostingService`, no permission
check, one caller), which posts batches at institution level in the approver's name, the tax as its
own event `DIVIDEND_TAX`; the pack keys `dividend_requires_regulator_approval` and
`dividend_withholding_tax_percent` are in no pack version. The by-law
`dividend_deducts_share_arrears` (optional) sets part aside for unpaid shares, in `MEMBER_PAYABLE`
until the payout turns it into shares. `dues_deducted` is always 0: no module charges dues.
`GET .../totals` (`DividendTotalsQueryService`, `dividend.view`) is what an approver reads first:
the gross, the tax at today's rate or the approved one, what members get, and what is paid and owed.
#564 built the payout, with no migration: `POST .../pay-out` (`DividendPayoutService`,
`dividend.approve`) queues `PayDividendOutJob` (`DividendPayoutRunner`, no permission check, one
caller), one posting transaction for each allocation. The route is the account's
(`PUT /api/v1/share-accounts/{id}/dividend-payout-route`), else the optional by-law
`dividend_default_payout_route`, else `PAYABLE`. **A module that keeps savings or cash serves its
route through the port `DividendPayout`**: `CASH` (#583) and `SAVINGS` (#594) are served, and what
cannot go its way stays payable (its allocation still `POSTED`, so the dividend stays reversible),
is listed and is tried again when asked. `ShareMovementService.reinvest` is the write of what becomes shares
(`DIVIDEND_REINVESTMENT`); unpaid shares are bought of a compulsory product, and
`DividendMapping.productToBuy` refuses a set that debits another account than the dividend credited.
#560 built the build-up monitoring (`V107`): `ShareBuildupRules` is the one place that works out who
is behind with their compulsory shares, from the by-laws (`share_buildup_months`, optional), the
pack (`share_buildup_initial_percent`, `share_buildup_months`, in no pack version) and the terms in
force; nothing is stored. It feeds `GET /api/v1/share-buildup-arrears` (`share_account.view`,
target-aware), the reason `SHARE_BUILDUP_OVERDUE` through `member`'s port
`MemberStandingContributor` (a module's own reason on a member's standing) and the job
`share-buildup-daily`, which writes to a member once for each milestone. `AdmittedMembers`
(`member`) pages the admitted members without a name.
#561 built what a member's exit asks of shares, with no migration: `ShareExitClearance` (product
`shares`) holds the exit while a share, an undecided request or an unposted opening line is left and
closes the empty accounts with it; `GET /api/v1/share-accounts/{id}/nominee-parts` works out what
each nominee of a dead member receives (`NomineeParts`). `member`'s port `MemberExits` tells of the
open exit and the nominees, ids and percentages only.
#563 built the import, with no migration: `POST /api/v1/share-openings/{id}/import`
(`ShareOpeningImportService`, `ShareOpeningCsv`) checks a CSV against the register and loads it into
the draft opening batch, all or nothing, through `ShareOpeningService`; it has no approval of its
own.
**Every shares act that needs a second person sits behind a tenant switch** (its S19, the owner's
rule, ADR 0066's shape): off, the asker may approve if they hold the approval permission, and the
audit row is `HIGH` with `selfApproved`. It is meant for the whole platform later; do not apply it
outside this epic yet.

**Built:** the `payments` module (epic #566, E4: receipts, payouts, tills, statements,
suspense, cheques and check-off). The design is `docs/adr/0067-payments-teller-and-check-off.md`
(Accepted) and `docs/database/payments-erd.md`, which every E4 migration transcribes.
Payments moves money and never posts a product's entry: the ports a product implements or calls are
in `common::payments`, so no product depends on `payments`. #568 built the descriptor, `V113`, the
file profiles (`/api/v1/tenant/payment-file-profiles`, `FileProfileService`: a layout never changes,
a new one is a new row; `FileLayoutRules` judges it) and the settlement accounts
(`/api/v1/tenant/settlement-accounts`, `SettlementAccountService`: proposed, approved by a second
person while `require_maker_checker_for_settlement_accounts` is on, closed for good;
`SettlementAccountChecks` runs at proposal and again at approval). The ports
`PaymentPermissionGuard` (`iam`) and `PaymentTenantLookup` (`lifecycle`) are in its base package; a
`PaymentActor` is built by `PaymentCaller` only (or, for a job that finishes a stored act, by
`ActorOnRecord`, whose callers are listed in `ReadGateRules.ACTS_ON_RECORD`), and an audit row by
`PaymentAuditCommands` only. No code names a bank or a provider: `provider_code` is the tenant's own
label.
#569 built the obligation port and the allocation engine, with no migration and no route yet:
`ObligationProvider` (`common::payments`; **a product a member can pay implements it**, one bean per
`ObligationType`, and `payments` alone calls it, because it checks no permission) and
`AllocationPlanner` (`MANDATORY`; a stated split is applied exactly or refused, else the optional
by-laws `payment_allocation_priority` and `excess_money_route` decide), whose arithmetic is
`AllocationRules`. `PaymentBoundaryRuleTests` keeps products and `payments` apart: **a new payments
table joins its list**.
#570 built the tills (`V114`; `/api/v1/tills`, `/api/v1/till-sessions`, `/api/v1/cash-transfers`;
`TillService`, `TillSessionService`, `CashTransferService`, `CashTransferReceiving`,
`TillQueryService`), all checked at the till's branch: one person holds one till on one business
date, counts it, and a difference waits for its approval (#574); a teller's till closes empty. A
transfer is asked by who holds the source, approved by a second person (while
`require_maker_checker_for_cash_transfers` is on) within their `CASH_TRANSFER` authority limit, and
posts once, on receipt (`CASH_TRANSFERRED`, the setting `payments_mapping_set_id`; the receive route
is `SERIALIZABLE`). **`TillCash` is the one writer of `till_movement` and `till.cash_balance`**
(beside `TillOpeningDetail`, for an opening), in the posting transaction; locks: the transfer, the
sessions, the tills, the business date. `GET /api/v1/till-sessions/mine` is a teller's own till with
the day's totals, and a movement names what it was made for by reading its reference
(`TillMovementOriginType`): **a new kind of till movement a person can open joins that enum**.
#574 built the balancing, with no migration: `POST /api/v1/till-sessions/{id}/variance/approve`
(`TillVarianceService`, `till_session.supervise`, `SERIALIZABLE`; not the holder while
`require_maker_checker_for_till_variances` is on) posts a counted difference (`CASH_OVER`,
`CASH_SHORT`) and makes the till hold its count; a wrong count is made again, never rejected.
`JooqTellerCashProof` proves the `TELLER_CASH` control account
(`docs/operations/sql/teller-cash.sql`), `TillOpeningDetail` turns the first count of the tills into
the opening batch's `TELLER_CASH` line (`docs/operations/opening-till-cash.md`), and the port
`TillReadiness` counts what is not settled, for the end-of-day gate (#582).
#571 built the statements (`V115`; `POST /api/v1/tenant/settlement-accounts/{id}/statement-imports`,
the file as the body and its period stated; `/api/v1/tenant/statement-imports` reads them;
`StatementImportService`, `StatementQueryService`, tenant-wide, no second person): the stored file is
read by `ReadStatementJob` (`StatementParsing`, no permission check, one caller) with the account's
statement profile (`CsvStatementReader`, `CamtStatementReader`, `Mt940StatementReader`), kept whole
or `REFUSED` with line numbers and codes only, and destroyed when refused. **A transaction is kept
once for an account** (date, direction, amount, reference, and which of the file's equal lines it
is), so files may overlap. What names a person is sealed (`details_enc`), and the member number is
blind-indexed (`payer_index`). #579 matches the lines.
#572 built the payouts (`V116`; `/api/v1/members/{member_id}/payout-accounts`,
`/api/v1/member-payout-accounts`, `/api/v1/payouts`, `/api/v1/payout-batches`). A product that owes a
member credits `PAYOUTS_CLEARING`, calls `PayoutDispatcher` in the same posting transaction and
declares one `PayoutSource`, which takes the money back once when the payout fails or is cancelled
(`common::payments`; its product must be able to reverse its own journal). Where a member is paid is
changed only by a second person (`MemberPayoutAccountService`, while
`require_maker_checker_for_member_payout_accounts` is on), sealed, and copied into the payout when
its batch is approved, so a later change redirects nothing. A batch (`PayoutBatchService`, the switch
`require_maker_checker_for_payout_batches`) is approved as a whole; `IssuePayoutBatchJob`
(`PayoutBatchIssuing`, no permission check, one caller) posts each payout on its own in the
approver's name (`PAYOUT_ISSUED`), and then the file is made once, never again. Cash waits for a teller
(#578), and a cheque is drawn for it (#580). An open payout or a pending proposal holds a member's
exit.
#573 built the receipts (`V117`; `/api/v1/receipts`, `/api/v1/receipt-reversals`,
`/api/v1/members/{member_id}/held-money`). `ReceiptService.record` takes a payment into an approved
bank or mobile-money account once for each reference of that account, and in one posting transaction
credits `RECEIPTS_CLEARING` (`RECEIPT_RECORDED`), lets each product take its part in its own branch
(`CLEARING_MOVED` between branches) and holds the rest for the member (`EXCESS_HELD`). A part a
product declines is held when the by-laws made the split and refuses the receipt when a person
stated it. Held money later pays what is owed (a receipt with channel `INTERNAL`) or is paid back as
a payout (`HeldMoneyService`), and is never negative. A second person undoes a receipt with
everything it paid (`ReceiptReversalService`, the switch
`require_maker_checker_for_receipt_reversals`), never whoever recorded it, and not once a statement
line names it. `GET /api/v1/members/{member_id}/obligations`
(`MemberObligationQueryService`, `receipt.record` in some branch) asks the same planner first, with
nothing locked or stored. Every set that maps `CLEARING` for a receipt maps the account designated
`RECEIPTS_CLEARING`. The daily sweep proves both clearing accounts through accounting's port
`ModuleLedgerProof` (**a module whose use of the ledger no control account reconciles implements
it**; `docs/operations/sql/payments-clearing.sql`). Money held and a waiting reversal hold a member's
exit.
#575 built the deduction schedules of check-off (`V118`; `/api/v1/checkoff-cycles`, tenant-wide, no
second person: a schedule moves no money). `CheckoffCycleService` opens an employer's month (this
one or the next) and asks for its schedule; `BuildCheckoffScheduleJob` (`CheckoffScheduleBuilding`,
no permission check, one caller) asks each `ObligationProvider` what the staff should pay in the
month, writes one line for each member and obligation, and stores one file with one line for each
person in the layout of a `CHECKOFF_SCHEDULE` profile. Who left the employer or the society, or has
no payroll number, is listed with the reason. A schedule is rebuilt on request until the employer
answered it (#581), and its digest is the same for the same obligations. **Only `payments` may use
`member::check-off`'s `CheckOffPayroll`, which opens payroll numbers** (`MemberBoundaryRuleTests`).
#576 built the transfers between a vault, a bank account and a float, with no migration
(`/api/v1/treasury-transfers`; `TreasuryTransferService` asks and decides under the permissions,
the switch and the limit of a cash transfer, `TreasuryTransferMoving` moves, `SERIALIZABLE`).
Sending posts into the account mapped to the role `TRANSIT`, and arriving out of it: a vault's
holder counts the cash, and an account shows a line of its own statement, which is then `MATCHED`.
Both ends must map `TRANSIT` to one account. What was sent is called off by reversing what sent it,
by somebody else. An account with an open transfer is not closed. `GET
/api/v1/tenant/settlement-accounts/{id}/float` tells the balance (`LedgerAccountBalances`,
accounting's base package) against the account's limits, and `payments-clearing.sql` proves the
transit account.
#577 built the money whose owner nobody knows (`V119`; `SuspenseService`, `SuspenseKeeping`;
`/api/v1/suspense-items`, `/api/v1/suspense-resolutions`). A receipt may name no member: its money
then waits in the `SUSPENSE` control account, one open `suspense_item` for each receipt. One person
says whose it is or that the bank sent it back, and another approves, which moves it
(`require_maker_checker_for_suspense_resolutions`). A receipt that a statement names is never undone:
its money goes to suspense, to be given to its owner. The last days come from the pack when an item
opens (`reconciliation_resolve_days`, `reconciliation_escalate_days`), and the job `suspense-daily`
(`SuspenseDaily`) marks what is past them. `JooqSuspenseProof` proves the account; it has no opening
detail, so an opening balance on `SUSPENSE` is refused. A waiting resolution holds its member's exit.
#578 built what a teller does for a member (`V120`; `POST /api/v1/till-sessions/{id}/receipts`,
`/payouts` and `/teller-approvals`, `/api/v1/teller-approvals`; `TellerReceiptService`,
`TellerPayoutService`, `TellerApprovalService`), only at the caller's own open session on the
business date. Taking cash is `ReceiptBooking` with the till as the account (`CASH_RECEIVED`,
channel `CASH`); a till above its limit takes no more until cash went to the vault. Cash taken in
error is undone only while its session is open. A cash payout is approved (`PayoutApprovalService`)
and then paid once by a teller (`CASH_PAID`), which confirms it and is final. Above the teller's
`TELLER_RECEIPT` or `TELLER_PAYOUT` authority limit the act needs a `teller_approval`: asked at the
session, decided by a person whose own limit covers it (`require_maker_checker_for_teller_limits`),
good once for that member, payout and amount, and ended with the session.
#579 built the matching of statements and the exceptions (`V121`; `StatementMatching`, queued after an
import is read, by `POST /api/v1/tenant/statement-imports/{id}/match` and by the job
`reconciliation-daily`; it checks no permission and acts in the uploader's name). Each line is one
posting transaction (`StatementLineMatching`): a line that names a recorded receipt, payout,
transfer or refund proves it, and money in that nobody recorded becomes a receipt, the member's
whose exact number the payer gave, else in suspense. What is left is a `reconciliation_exception`
(`/api/v1/reconciliation-exceptions`, `ReconciliationService`), settled by somebody who had no part
in the money and did not post to the account since it was last reconciled
(`require_maker_checker_for_payment_exceptions`; a refusal is audited `DENIED`). It moves no money:
a bank charge is settled by naming the ordinary journal that records exactly it. Lines booked before
`settlement_account.reconciled_from` are in the opening balance and ignored. The port
`LedgerAccountActivity` (`accounting`) tells who posted to an account and what a journal moved
there. **A new kind of record that moves a settlement account joins `StatementLineMatches` and
`StatementComparison`, or its money is an exception.**
#580 built the cheques (`V122`; `/api/v1/cheques`, `POST /api/v1/payouts/{id}/cheque`;
`ReceivedChequeService`, `ChequeBouncing`, `IssuedChequeService`). A member's cheque is an
`UNCLEARED` receipt whose money waits in the cheque-clearing account and pays nothing until a person
or a statement says the bank has it; a bounce reverses exactly what was posted, and the optional
by-law `cheque_bounce_fee` is then an obligation that payments itself provides (`ChequeBounceFees`).
A cheque of the society pays one approved payout, which it confirms once presented and fails when
cancelled. No permission and no switch of its own: whoever recorded or drew a cheque never bounces or
cancels it.
#581 built what an employer sends back (`V123`; `/api/v1/checkoff-remittances`,
`CheckoffRemittanceService`). `ReadRemittanceJob` compares a file with the month's schedule by payroll
number and says how each person differs; a person joins it to the employer's one receipt (`SPLIT`, an
`employer_id`), and the file less who stays unpaid is exactly that receipt. A shortfall takes a second
person (`checkoff.approve`, `require_maker_checker_for_checkoff_shortfalls`). `CreditRemittanceJob`
(`CheckoffCrediting`, no permission check, one caller) then makes one `CHECK_OFF` receipt for each
member, each in its own posting transaction, and goes on where it stopped. A number nobody has goes to
suspense, and what a product refuses is held for the member. A closed month takes no more. The port
`DeductionVariances` (`common::payments`) tells a product which of its members an employer did not
pay for. Whoever is unpaid is named by line, by the employer's payroll number or by a whole kind of
difference (`unpaid_variances`), and `GET .../{id}/summary` adds a file up and says how far crediting
is. `GET /api/v1/payment-approvals` (`PaymentApprovalQueryService`) is the one list of what waits for
a decision in payments, of the kinds the caller may decide: **a new maker-checker act in payments
joins `PaymentApprovalType` and its store**.
#582 built the end-of-day gate (`V124`; `EndOfDayGate`, `lifecycle`): `cob/start` and a manual
advance are refused while a `BLOCKING` readiness check fails (`lifecycle.end_of_day_blocked`),
unless a second person authorised an override of that day and those checks
(`/api/v1/tenant/business-date/overrides`, `business_date.override`, switch
`require_maker_checker_for_end_of_day_overrides`); whoever authorised it never ends the day under
it. A module adds its checks through `DayEndChecks` (`common::day-end`); payments does
(`PaymentsDayEndChecks`), and a missing statement, suspense or an exception past its last day passes
once carried forward with a reason (`/api/v1/day-end-carry-forwards`). **An act that can make a
blocking check fail holds the open business date** (`lockOpenBusinessDate`), so a manual journal is
submitted only while the day is `OPEN`.
#583 connected the products, with no migration: `member` (`EntranceFeeObligations`) and `shares`
(`ShareObligations`) are `ObligationProvider`s, `DividendCashPayout` serves a dividend's `CASH`
route through `PayoutDispatcher` (event `DIVIDEND_PAYOUT`), and `HeldForAdmission` implements
`member`'s port `AdmissionMoney`. The one-way setting `payments_through_receipts`
(`PaymentsCutover`, `ReceiptsOnly`, `common::payments`) is refused until every provider answers
`unready` with nothing. **A new product that takes a member's payment is an `ObligationProvider`,
and its direct entry route asks `ReceiptsOnly` first.**
#584 recorded the gate in `docs/architecture/payments-readiness-report.md`: **GO for product
work** since 2026-12-27, **not a go-live approval** (known limits and open go-live conditions), the
set-up order in `docs/operations/payments-setup.md` and the month-end peak test,
`./gradlew checkoffPeak`. One file of an employer or a statement holds up to 150,000 lines and
10 MiB, and a payout batch 2,000.

**Built:** the `deposits` module (epic #585, E5: BOSA deposits and FOSA savings on one
engine). The design is `docs/adr/0068-member-deposits-and-savings.md` (Accepted) and
`docs/database/deposits-erd.md`, which every E5 migration transcribes. BOSA money is never
withdrawn, only refunded on leaving; only `FamilyPolicy` branches on the family
(`DepositFamilyRuleTests`); money comes in only through receipts and goes out only through payouts.
#587 built the descriptor, `V126` and the products with their versioned terms
(`/api/v1/tenant/bosa-products`, `/api/v1/tenant/savings-products` and their `-product-versions`;
`DepositProductService`, `DepositProductVersionService`, one service for both families, each route
handing in its own family's policy, so neither finds the other's rows): a proposer and a second
approver while `require_maker_checker_for_deposit_products` is on, checked at proposal and at
approval by `DepositTermsChecks` (the pack's `deposit_product_types_allowed`, in no pack version
yet; receipts switched on; each family's own control account; the events of the terms mapped). The
ports `DepositPermissionGuard` (`iam`) and `DepositTenantLookup` (`lifecycle`) are in its base
package; a `DepositActor` is built by `DepositCaller` only, and an audit row by
`DepositAuditCommands` only.
#588 built the accounts (`V127`; `/api/v1/deposits/bosa-accounts`,
`/api/v1/deposits/savings-accounts` and their `-account-requests`; `DepositAccountService`,
`DepositAccountRequestService`, `DepositAccountQueryService`, target-aware): **`DepositMovementService` is the one writer of
`deposit_movement` and `deposit_balance`** (`DepositLedgerRuleTests`; `MANDATORY`, inside
`PostingTransactions`; locks: the member, then the account), every movement a posted journal in the
account's own branch. A repeated reference replays. Freezing and releasing an account is asked by
one person and approved by a second while `require_maker_checker_for_deposit_accounts` is on. A
child's name and birth date are sealed.
#589 built what comes in and moves inside, with no migration: `DepositObligations` (the
`ObligationProvider` of type `DEPOSIT`; the only way money comes in) and `DepositDues`, which works
out what is owed each month from the plans, the optional by-law `minimum_monthly_deposit` and the
movements, never stored; `DepositPayouts` (the `PayoutSource`; #595 dispatches); and the transfers
(`POST .../savings-accounts/{id}/transfers` and `.../bosa-contributions`,
`DepositTransferService`, `savings.transfer` at the source branch, `SERIALIZABLE`, final):
**nothing leaves BOSA** (`FamilyPolicy.transferTo`), and another member's savings are reached only
where the pack's `member_to_member_transfer_allowed` (in no pack version yet) says so.
#590 built the holds (`V128`): the ports `DepositHolds` (`MANDATORY`; lending places, lowers and
ends a pledge in its own transaction, all of a loan's in one call, one pledge for each obligation)
and `DepositPositions` (what a member has, each family apart). A legal hold is two more kinds of
account request, with the switch `require_maker_checker_for_deposit_holds`. **What may leave an
account is `DepositAccount.available`, never its balance**; a change of a hold moves the account's
`row_version`, so a new write of holds goes through `DepositHoldStore`.
#591 made both families answer accounting (`V129`): `DepositProof` proves each control account and
its stored positions (`docs/operations/sql/deposit-positions.sql`), and `DepositOpeningDetail` opens
or takes back the accounts with an opening batch. `/api/v1/deposits/bosa-openings` and
`/savings-openings` (`DepositOpeningService`, the batch's maker) state a draft's accounts, 500 at a
time (`docs/operations/opening-member-deposits.md`).
#592 built the daily interest of savings (`V130`): `DepositInterestTask`, a `DayLeftTask`
(`common::day-end`; `lifecycle` queues one job for each task once the business date has moved),
works out every calendar day that is over, posts one `ACCRUAL` journal for each day, product and
branch in whole minor units (`PostingService.accrue`), and pays at the end of the product's month,
quarter or year, less the pack's `interest_withholding_tax_percent` (in no pack version yet; without
it nothing is paid and `savings_interest_paid` warns at the day's end). A credit undone later gives
back what it had earned. **A module that posts into days that are over implements accounting's
`PeriodCloseCheck`**, or a period could close before its last day is posted. `InterestProof` proves
`ACCRUED_INTEREST_PAYABLE`; an opening line may state `accrued_interest`.
#593 built the yearly interest of BOSA deposits (`V131`; `/api/v1/deposits/bosa-interest-declarations`;
`InterestDeclarationService`, `InterestDeclarationDecisions`, `InterestPaymentService`,
`InterestReversalService`, tenant-wide): the optional by-laws `deposit_interest_basis`,
`deposit_interest_source` (a cost of the year, also when nothing is stated, or out of the surplus
through the appropriation line `DEPOSIT_INTEREST`) and `deposit_interest_default_route` decide how.
Three jobs, each with one caller and no permission check, work it out (`InterestComputation`), post
it once approved (`DeclaredInterestRunner`) and pay it once the general meeting's minute is attached
(`InterestPaymentRunner`), an account at a time, less the pack's tax. What cannot go its way stays
owed. Interest the year bears is an `ACCRUAL` dated its last day, whose period waits for it
(`DeclaredInterestCloseCheck`). An `INTERIM` declaration is only the rate of members who leave
(#600). `require_maker_checker_for_deposit_interest` is its switch.
#594 built the statements, with no migration: `GET .../{account_id}/statement` for each family
(`DepositStatementQueryService`, over the providers `BosaDepositStatements` and
`SavingsDepositStatements`, each blind to the other family's accounts) and `GET
/api/v1/deposits/member-statements/{member_id}` (`MemberDepositStatementQueryService`: a section for
each family whose view the caller holds). `DividendToSavings` serves the `SAVINGS` route of a
dividend, so `deposits` depends on `shares` (its base package only): it answers null, having written
nothing, unless the savings product's rule takes the money from the very account the dividend was
credited to (`AccountMappingSets.postsOnly` with an account).
#595 built the withdrawals of savings (`V132`; `DepositWithdrawalService`, `savings.withdraw` at the
account's branch; `POST .../savings-accounts/{id}/withdrawals` and `.../withdrawal-notices`,
`/api/v1/deposits/savings-withdrawals`): the movement and its payout are posted in one transaction,
the optional by-laws `withdrawal_notice_above` and `withdrawal_notice_days` (stated together) ask for
notice of a large one, and a payout that fails puts the money back (`RETURNED`). **Cash of a
withdrawal is the teller's to pay** (`PayoutRequest.tellerDecides`): it needs no approval of the
payout, only a second person above the teller's limit, and for every one of a teller with no limit
(owner decision O8). BOSA deposits have no withdrawal (`FamilyPolicy.withdrawalEvent`).
#596 built fixed and call deposits (`V133`, `deposit_term`; `DepositTermService`,
`savings.maintain`; `.../savings-accounts/{id}/terms`, `.../running-term/maturity` and
`.../running-term/call`): a term keeps the rate and rules it was placed under, and while it runs no
money enters or leaves the account (`DepositAccount.termRunning`). The end of a day settles the
terms that are over (`TermMaturities`, `TermSettlement`, no permission check): it pays the interest
and rolls, moves or pays the money; one whose instruction cannot be followed becomes `MATURED` and
the member is told. Ending one early is the account request `END_TERM` (`TermEndings`): the member
keeps the product's `early_interest_percent` of the interest, never less than the principal.
#597 built the charges and standing instructions (`V134`): the terms state a charge for a withdrawal
(posted with it, and returned with it), for a month and for a month that ended below the minimum
(`MonthCharges`, no permission check, one caller, once an account and month); a charge takes no more
than is available and what is missing is not owed. `StandingInstructionService` (`savings.maintain`;
`.../savings-accounts/{id}/standing-instructions`) records what a member wants moved again and again,
a fixed amount or all above one, to another account of theirs, to what they owe or to themselves;
`StandingInstructionExecution` (no permission check, one caller) carries out each due date once when
a day ends, tries a refused one again for `retries` days and then tells the member. **Savings pay
what a member owes through the port `MemberObligationPayments`** (`common::payments`, implemented by
`payments`), in one posting (`SAVINGS_TO_OBLIGATION`), by staff at
`POST .../savings-accounts/{id}/obligation-payments` or by an instruction, and never a deposit.
#598 built the monitoring of the monthly contributions, with no migration: `DepositDues.behind` is
the one place that works out who is behind, from what they agreed to, the by-law
`minimum_monthly_deposit` and what they contributed; nothing is stored. It feeds `GET
/api/v1/deposits/bosa-contribution-arrears` (`bosa_deposit.view`, target-aware), the reason
`BOSA_CONTRIBUTION_OVERDUE` on a member's standing and the job `bosa-contribution-daily`, which
writes to a member once a month.
#599 built dormancy and unclaimed money (`V135`): the job `deposit-dormancy-daily` (`DormancyDaily`,
`DormancySweep`, the system actor) turns savings the member has not used for the product's
`dormancy_months` `DORMANT` and, where the tenant's pack states `unclaimed_after_months`, opens an
`unclaimed_asset_case` with that version's rule copied onto it. `/api/v1/deposits/unclaimed-savings`
(`UnclaimedCaseService`: notice, the general meeting's minute, propose, withdraw, reject, reclaim;
`UnclaimedCaseApproval`, `SERIALIZABLE`: the whole balance goes to the authority or to the reserve
and the account closes) needs `unclaimed_asset.manage` and `.approve`, with the switch
`require_maker_checker_for_unclaimed_assets`. A member who comes back asks for `REACTIVATE`
(`UnclaimedReturns`). **Every sign of the member moves `last_member_activity_on`; what the society
does itself never does.** A balance that leaves for good goes through `DepositRemovals`, after
`FinalInterest`.
#600 built leaving and offsets (`V136`): `DepositExitClearance` (product `deposits`) says what an
exit waits for and then, in the exit's transaction, adds the interest (a savings account's own, or
the declared shares and the part year at the approved interim rate), sends each balance to the
member or to each nominee of a dead one (`DepositRefunds`, `deposit_refund`, one payout each) and
closes the accounts. A refund that never arrives is `OWED` and is paid again by `POST
/api/v1/deposits/{bosa,savings}-refunds/{id}/pay-again`: **a closed account is never reopened for
it.** `MemberExitClearance.dueOn` states the pack's `deposit_refund_max_days` on the exit
(`refund_due_on`). `PayoutRequest.nomineeId` names a payout's recipient who is no member: cash or
cheque only. The port `DepositOffsets` (`MANDATORY`) is how a lending module pays a loan from
deposits, in the shape of `ShareOffsets`: asked and approved by two officers (switch
`require_maker_checker_for_deposit_offsets`), after the pack's `deposit_offset_notice_days`, each
part of the loan its own event, and what was pledged for that loan freed by as much. The
`-offsets` routes list, read, reject and withdraw only.
#601 built the import, with no migration: `POST /api/v1/deposits/{bosa,savings}-openings/{id}/import`
(`DepositOpeningImportService`, `DepositOpeningCsv`, the columns from `FamilyPolicy.openingColumns`)
checks a CSV and loads it into the draft opening batch, all or nothing. `DepositOpeningJudge` holds
the rules of a line for both ways in; it has no approval of its own.
`GET /api/v1/deposits/approvals` (`DepositApprovalQueryService`) is the one list of what waits for a
decision in deposits, of the kinds the caller may decide: **a new maker-checker act in deposits joins
`DepositApprovalType` and its store** (a loan offset does not: the lending module decides it). Three
reads tell what an act would come to before it is asked, and store nothing: `WithdrawalOutlookService`,
`EarlyEndingOutlookService` and the expected tax on a declaration's totals.
#602 recorded the gate in `docs/architecture/deposits-readiness-report.md` (**GO for product work**
since 2026-12-30, **not a go-live approval**: its go-live conditions are open) and the
daily-interest peak test, `./gradlew savingsInterestPeak`
(`docs/development/savings-interest-peak-test.md`).

**Built:** the `lending` module (epic #603, E6: loan products, approval policies,
applications, loan accounts, daily interest, repayments and changes). The design is
`docs/adr/0069-lending.md` (Accepted) and `docs/database/lending-erd.md`, which every E6 migration
transcribes.
**The rule of the different person is never switchable for a decision on a loan or its payout**; what
a loan needs of guarantors and collateral, its class and provisions are E6B's. An application a
member makes online is epic #911's, and N4 of the ADR leaves the room.
#606 built the descriptor, `V138` and the set-up: the approval policies
(`/api/v1/tenant/loan-approval-policies`; `LoanPolicyRules` judges the stages: every amount has a
deciding stage, an insider's loan the board, and the committee where the pack's
`loan_committee_required`, in no pack version yet, says so), the insider register
(`/api/v1/loan-insiders`, which joins a member to their own staff login) and the core capital figures
(`/api/v1/tenant/core-capital-figures`). Each is proposed and approved by two people behind its own
switch (`LendingApprovalSwitches`). `LendingDecisions` is the one judge of who may decide. The ports
`LendingPermissionGuard` (`iam`) and `LendingTenantLookup` (`lifecycle`) are in its base package; a
`LendingActor` is built by `LendingCaller` only, and an audit row by `LendingAuditCommands` only.
`AuthorityOperationClass.LOAN_APPROVE` has no adopter until the stage decisions of #608.
#605 built the loan products (`V139`; `/api/v1/tenant/loan-products` and `-product-versions`;
`LoanProductService`, `LoanProductVersionService`): a product is a code and a name, and its versions
state everything a loan does, never edited once proposed. `LoanTermsRules` judges the terms alone,
`LoanTermsChecks` against the approval policy, receipts switched on and the mapping set
(`LoanPostingEvent.neededBy`; principal and accrued interest on their control accounts), and
`LoanTermsLegalChecks` against the pack (`PolicySnapshot.lending`, six keys in no pack version yet,
`docs/operations/publish-loan-keys.md`) and the optional by-laws `loan_deposit_multiple`,
`loan_minimum_net_pay_percent`, `loan_minimum_membership_months` and `loan_minimum_share_capital`,
at proposal and again at approval. **No code asks which product a loan has** (`ProductCodeRuleTests`):
a new behaviour is a term of the version.
#607 built the schedule engine, with no migration: `LoanSchedule` is the one place that works out
instalments, from periods (`DueDates`), a day count (`partOfYear`, exact fractions) and the terms,
always with `BigDecimal`; `LoanQuotes` adds the charges and `EffectiveRate` the yearly cost. `GET
.../loan-product-versions/{id}/quote` (`LoanQuoteService`, `loan_product.view`) is the calculator and
stores nothing. **A later schedule calls `LoanSchedule`, never a formula of its own.**
#608a built the applications up to their review (`V140`; `/api/v1/loan-applications`;
`LoanApplicationService`, `LoanSubmissionService`, `LoanDocumentService`,
`LoanApplicationQueryService`): an officer writes a draft down, and only they change it and its
files; submitting or withdrawing it is anybody's who holds `loan_application.capture` at the
member's home branch. Submission asks what the pack's `loan_application_required_fields` names,
checks the member's standing, dates the decision (`loan_decision_days`; both keys are in no pack
version) and stores the route (`LoanRoutePlanner`: the product's stages, then the policy's for the
amount and the flags), a new round each time. The applicant's finances are an envelope; they and the
files need `loan_finances.view`, or the captor's own draft, and each reading is audited.
**`LoanApplicationStateChange` is the one write path of `loan_application.status`; it checks no
permission**, so that a member's own application (#911) can use it later.
#608b built the review, with no migration (`LoanDecisionService`, `LoanAppraiser`, `LoanReviewSteps`):
`POST .../{id}/decisions` is the open stage's, one decision for each person and round.
`LoanDecisionAuthority` is the one judge of who may decide: never who captured, submitted or already
decided, nor the applicant, their signatories or a relative in the insider register; no setting
changes it, and at an `APPROVAL` stage a person with no `LOAN_APPROVE` limit approves nothing. The
appraisal (`AppraisalRules`) goes by the stricter of the product's rule and the by-law's, stores the
figures sealed, and runs again when the amount falls; the single-borrower limit and arrears are the
law's and are never overridden. It needs by-laws in force and a core capital figure. A lower amount
picks the stages ahead again (`stagesAhead`); a higher one needs a return. The last stage makes the
offer, kept whole with its digest (`LoanOfferJson`), and the day's end lets it lapse
(`LoanOfferExpiryTask`).
#609 built the loan accounts (`V141`; `/api/v1/loans`, its `/schedule` and `/movements`, reads only,
target-aware `loan.view`; `LoanAccountQueryService`): **`LoanMovementService` is the one writer of
`loan_movement` and `loan_balance`** (`LoanLedgerRuleTests`; `MANDATORY`, inside
`PostingTransactions`; locks: the member, then the loan), every movement a posted journal in the
loan's own branch. A repeated reference replays. A command names the event and the four parts of the
debt it changes; the signs each type may have are `LoanMovements`' and a CHECK. A repayment is one
journal although it may pay no fee: **a fact of zero gives no line** (`PostingRulePolicy`), for any
module, and stays part of the fingerprint. `LoanPrincipalProof` and `LoanInterestProof` prove their
control accounts and `LoanFeesProof` (a `ModuleLedgerProof`) the fees and penalties
(`docs/operations/sql/loan-positions.sql`).
#610 built the acceptance and the payout (`V142`): `POST /api/v1/loan-applications/{id}/acceptance`
(`LoanAcceptanceService`, `loan_application.capture` at the home branch; the signed agreement, and
for a group or company who signed, checked against the mandate) and `POST .../{id}/payouts`
(`LoanPayoutService`, `loan.disburse`, `SERIALIZABLE`): **whoever decided, captured or has an
interest in a loan never pays it out, and no setting changes it**. One route pays a loan whole or a
part of it: the first payout opens the loan and appraises again, and takes the charges, once, on
the approved amount; a later one makes a new schedule for the instalments left (`LoanSchedules`).
It goes to savings through the port `SavingsCredits` (`deposits`' base package, `MANDATORY`; also
how a dividend gets there) or to a payout, never as cash. `LoanPayoutReturns` is the
`PayoutSource`: a payout that never arrived is reversed whole, and the application is `ACCEPTED`
again when nothing else of the loan stands. **No other movement of a loan uses the reference prefix
`payout:`.** `GET /api/v1/loans/{id}/disbursements` lists them.
#611 built the repayments (`V143`): `LoanObligations` (the `ObligationProvider` of type `LOAN`) is
the only way money comes in. **`LoanDues` is the one place that works out what is due and since
when**, from the running schedule and what was settled, never stored; `LoanRepaymentRules` divides a
payment in the product's order, tells what clears the loan (`GET /api/v1/loans/{id}/clearance`) and
makes the new schedule of an early repayment, which only undoing that repayment takes back.
`LoanMovementService` is told the plan and never works one out. `POST /api/v1/loans/{id}/offsets` and
`.../offsets/{offset_id}/approve` (`LoanOffsetService`, `loan.offset` at the loan's branch and the
code of the account that pays, `SERIALIZABLE`) pay a loan from the borrower's deposits or shares
through `DepositOffsets` and `ShareOffsets`, whose modules keep the request, the notice and the second
person.
#612 built the daily interest (`V144`): `LoanInterestTask`, a `DayLeftTask`, posts one `ACCRUAL`
journal for each day, product version and branch in whole minor units, then the charges of the
instalments that fall due; running it again changes nothing. **`LoanUpkeep` is the one place that
brings a loan up to date**: an act locks a loan through it, so a payment never waits for the run,
and what an act worked out ahead is kept in `accrued_ahead` until a run counts it. `LoanAccrual` is
the one function of what a loan earned, always whole from the start of a period, and it holds the
pack's limit on a delinquent loan (`delinquent_interest_capped`, `loan_delinquent_after_days`). The
port `LoanAccrualSuspension` (`MANDATORY`) stops and resumes a loan's interest; it checks no
permission, and whoever classifies loans calls it. `LoanInterestCloseCheck` makes a period wait for
its last day.
#613 built the security, with no migration: the port `LoanSecurity` (base package) has one bean for
each `SecurityKind`, asked at the `SECURITY_CONFIRMATION` stage and again at acceptance
(`LoanSecurityChecks`); a kind nobody provides leaves the application waiting
(`lending.security_provider_missing`), as guarantors and collateral do until E6B. `LoanPledges` is
the one caller of `DepositHolds`: it pledges the borrower's own deposits when the offer is accepted
(BOSA first, a reference for each account), `LoanProgress.secure` lowers them as principal is
repaid, and the close or giving an accepted loan up (`WITHDRAW_ACCEPTED`) frees them. Undoing a
repayment pledges again what there still is and never fails for want of it. `GET
.../{id}/security` tells where each kind stands.
#614 built the penalties and waivers (`V145`): `LoanPenalties` is the one formula of what a late
instalment costs, charged by `LoanUpkeep` before any act on the loan and by the day's end. `POST
/api/v1/loans/{loan_id}/waivers` asks (`loan_waiver.request`) and `/api/v1/loan-waivers` lists,
approves, rejects and withdraws (`LoanWaiverService`, `LoanWaiverApprovalService`, `SERIALIZABLE`):
a penalty, a fee or interest, never insurance or principal, up to the approver's `LOAN_WAIVE` limit
(no limit approves nothing) and never by somebody with an interest in the loan. The port
`LoanPositions` (base package, no permission check) tells what a running loan owes and how late it is.
#615 built the changes (`V146`): an application of another `kind` than `NEW` names a running loan.
`TOP_UP` and `REFINANCE` are new loans whose payout clears the old one in the same posting
(`LoanRefinancing`, through `MEMBER_PAYABLE`; undone with the payout). `RESCHEDULE` and `RESTRUCTURE`
give the loan another schedule under its own terms (`LoanChangeService`, `POST .../new-schedule`,
`loan.disburse`), recorded in `loan_restructure`. `GET
/api/v1/loans/{id}/schedule?schedule_version=` reads any earlier schedule and `/changes` lists the
decided ones.
#616 connected lending to the rest, with no migration: `LoanExitClearance` (a running loan or an open
application holds an exit), `LoanGuarantorCheck` (`LOAN_IN_ARREARS`), the day-end check
`loan_interest_posted` (it only warns) and `GET /api/v1/loans/{id}/deductions` (what an employer did
not deduct as asked). Check-off asks for each loan's next instalment through `LoanObligations`, and
an appraisal counts BOSA deposits, never savings. **No product implements `MemberActivity` yet, on
purpose: lending alone would make every member who only saves dormant.**
`GET /api/v1/loan-approvals` (`LoanApprovalQueryService`) is the one list of what waits for a
decision in lending other than on a loan, of the kinds the caller may decide: **a new maker-checker
act in lending joins `LoanApprovalType` and its store** (an offset does not: it is approved on its
loan). `GET /api/v1/loan-applications?waiting_for_me=true` is the work list of who decides on loans:
`LoanDecisionDesk` says what a person may reach, by the rules of `LoanDecisionAuthority` (**a new bar
on a decision joins both**). Two reads tell what an act would come to and store nothing:
`LoanPayoutOutlookQueryService` (the plan of `LoanPayoutPlanner`) and the repayment outlook of
`LoanAccountQueryService`.
#617 built the messages (`V147`): `LoanApplicationStateChange` asks for those about an application
(`LoanMessages`), and the job `loan-reminder-daily` (`LoanReminderDaily`) for an instalment due
within three days, once, and for a late loan, once a month. **What a text says of its subject (a
refusal's reason from a closed list, a due date) comes from a `MessageWords` bean of the module that
owns it (`common::messaging`), asked when the message is sent; no amount and nothing typed.**
#618 built the opening (`V148`; `/api/v1/loan-openings`, `docs/operations/opening-loans.md`):
`LoanOpeningDetail` answers an opening batch's `LOAN_PRINCIPAL` and `ACCRUED_INTEREST_RECEIVABLE`
lines and opens each stated loan with its own rate, number and first schedule (`OpeningSchedules`;
all that is overdue is its first line), pledges included, or cancels them when the batch is reversed
before anything happened to them. `LoanOpeningService` (the batch's maker, 500 at a time) and
`LoanOpeningImportService` (a CSV, all or nothing, no approval of its own) share the rules of
`LoanOpeningJudge`. `GET /api/v1/loans/{id}/statement` states the principal (`LoanStatements`). **A
loan's number is unique among those not cancelled.**
#619 recorded the gate in `docs/architecture/lending-readiness-report.md` (**GO for product work**
since 2026-12-31, **not a go-live approval**: its go-live conditions are open), the set-up order in
`docs/operations/lending-setup.md` and the month-end peak test, `./gradlew loanRepaymentPeak`.

**Partly built:** the `creditrisk` module (epic #621, E6B: guarantees, collateral, loan classes,
provisions, recovery and write-off). The design is `docs/adr/0070-credit-risk.md` and
`docs/database/credit-risk-erd.md`, which every E6B migration transcribes. `lending` never depends on
it. #623 built the descriptor and `V149`.
#625 built the guarantees (`V150`; `POST /api/v1/loan-applications/{id}/guarantees` and
`/api/v1/guarantees`; `GuaranteeService`, `GuaranteeSubstitutionService`, `GuaranteeQueryService`,
at the loan's branch): a member is asked until the offer is accepted and answers through
`MemberAcknowledgements`, whose row is the only record of the consent. They stand one for one with
what they have free in deposits and savings, never with shares. `GuarantorSecurity` answers the kind
`GUARANTORS`: the money is held at acceptance (`GuaranteeHolds`, the one caller of `DepositHolds`
here and the one writer of `guarantee_lien` and `guarantee_movement`) and freed when the loan is
given up. One guarantor takes the place of another in two steps (switch
`require_maker_checker_for_guarantee_substitutions`, off by default). A live guarantee holds its
guarantor's exit. A `CreditRiskActor` is built by `CreditRiskCaller` only, and an audit row by
`CreditRiskAuditCommands` only.

**Partly built:** the `regulatory` module (epic #501, E0). #503 built its module descriptor, the
pack schema (`V59`: `regulatory_pack`, `regulatory_pack_version`, `regulatory_parameter` and the
version's transition log, with their narrowed grants), the three `regulatory_pack.*` permissions and
the stores behind its ports. #504 built the configuration change log: `V60` (`configuration_change`,
append-only, and `config_change.view`), the `ConfigurationChangeRecorder` port in `common::audit`,
`GET /api/v1/tenant/configuration-changes`, and its adoption by tenant settings, GL accounts,
posting rules and the business calendar (#507). #505 built the per-tenant data keys in `common`
(`common::data-keys`): `V61` (`tenant_data_key`, `tenant_data_key.view` and
`tenant_data_key.rotate`), `TenantDataCipher` (AES-256-GCM envelopes, one data key per tenant and
version, wrapped by the deployment key-encryption key behind a port and configured under
`finaxis.security.data-keys.*`, with no default in production), created at tenant approval and by
`tenant-data-key-maintenance`, rotated, re-keyed, destroyed and re-wrapped through
`/api/v1/platform/tenants/{tenant_id}/data-keys` and `/api/v1/platform/data-keys/kek-rewrap`.
Sensitive tenant settings are its first adopter, dormant until a sensitive key exists; see
`docs/operations/tenant-data-keys.md`. #506 built the parameter catalogue in code only (no
migration; the next free migration was then `V62`): `RegulatoryParameterCatalog` in
`regulatory.application.catalog` holds the 53 v1 keys, their typed value rules, the citation forms
of ADR 0060 Q3, the required keys per licence class, `checkVersion` and the key-by-key
`RegulatoryParameterDiff`, called by the pack-version services (#509). The eighteenth key,
`required_classification_schemes` (#521), is in no pack version; `V75` seeds the lines (#525), and
a platform pair publishes it (`docs/operations/publish-classification-schemes.md`). It admits
`CASH_FLOW` and `EQUITY_COMPONENT`; `RETURN_LINE` is added with the first return line (E8). The
nineteenth, `reserve_transfer_min_of_surplus` (#524), is in no pack
version either, so no tenant can appropriate a surplus until a verified value is published. The
twentieth, `identity_verification_source` (#538, ADR 0062 D8), is in no pack version either; a
consumer uses `MANUAL` when it is absent. A snapshot's identity keys are on `identity`. The E2 KYC keys of ADR 0062 P3
(`member_tax_identifier_required`, `individual_required_documents`, `entity_required_documents`,
`entity_required_identifiers`, `kyc_refresh_months`, `data_subject_response_days`) are in no pack
version; `member_identity_document` is a list; the entity identifiers bind groups and companies,
not joint members. #507
built `V62` (the
business calendar, `lifecycle`'s part of D13: market holidays, tenant and branch closures, and the
`BusinessCalendar` port; see "Database and identifiers"). #508 built `V63` (the authority limits:
`authority_limit`, the `AuthorityLimits` port in `common::authority`, and its first adopters,
manual-journal approval and reversal; see "Database and identifiers" and "Authorization"). #509
built the pack-version lifecycle as application services only, with no migration:
`RegulatoryPackVersionLifecycle` (the eight transitions of ADR 0060 W1),
`PackVersionProposalService` (propose, amend, submit, withdraw), `PackVersionDecisionService`
(return, reject, approve, which supersedes the predecessor), and the `RegulatoryPermissionGuard`
port that `iam` implements. A platform maker proposes and a second platform person checks; #513
gave them the REST routes listed under "Partly built" below. `V59`'s grant leaves an approved
version's lifecycle columns writable by the application role and lets it insert parameter rows at a
new revision: values and citations are unchangeable, and the pointer to a revision is detected on
first load and daily (#510). From `V68` the lifecycle columns are not writable by it: the
application role writes them only through the `SECURITY DEFINER` functions of schema
`regulatory_lifecycle`, so it can no longer cancel an approved version or reopen its superseded
predecessor (ADR 0060 Q18). Those functions also refuse a predecessor that leaves a gap, a pack that
is not `ACTIVE`, and a version that starts on or before a bound tenant's business date. A stolen
role can still propose and approve a future-dated version. **A new regulatory parameter key is a
catalogue entry with its samples (`CatalogueSamples`) and a row in the ERD's "Parameter catalogue
v1" table, in the same change; a new value type also needs a migration widening
`chk_regulatory_parameter_value_type`.** #510 built the read path, with no migration:
`RegulatoryPolicy` (`regulatory::policy`, `forTenant` and `forPack`) returns immutable, typed
`PolicySnapshot`s that carry their `packVersionId`, cached per version id in the process (empty on
every start; only verified content is cached). The first load of a version recomputes its digest and
checks it against the version and its single `APPROVE` row. The daily `regulatory-content-check` job
repeats the check for every approved and superseded version. A finding is a meter and an `ERROR` log
line, never an audit row (`docs/operations/regulatory-content-check.md`;
`docs/database/regulatory-erd.md`, "As built (#510)"). `forTenant` refuses
`regulatory.binding_missing` for a tenant with no binding in force on the date (the binding is
#512's, below). A consumer depends on `regulatory::policy` (the base package holds the
permission port, `RegulatoryPermissionGuard`, and the binding port, `TenantRegulatoryBindings`),
and no string literal under `src/main` outside `regulatory` is a country or pack code
(`RegulatoryPolicyBoundaryRuleTests`, `MarketCodeLiteralRuleTests`). #511 seeded the four packs'
version 1 with `V64` (data only; see "Database and identifiers"). Its values are verified or
owner-decided, except the two identity facts, which the owner accepted as cited to ISO 4217 and
the IANA Time Zone Database (ADR 0060 Q15, amended). The owner signed the values off on
2026-12-23; later amendments to the regulations have not been checked (a go-live condition). #512
built the tenant binding (`V65`, `organisation_regulatory_binding`, and the three
`regulatory_policy.view`, `regulatory_binding.request` and `regulatory_binding.approve`
permissions): a tenant's draft names a pack (`regulatory_pack_code`), its own checker approves the
binding with the tenant and it takes effect on the opening business date, and a change is a
future-dated request that a second platform person approves. The draft's market guard reads
`finaxis.deployment.markets`, which production requires. #513 built the REST routes: the platform
pack and version routes (`/api/v1/platform/regulatory-packs`), the platform binding routes
(`/api/v1/platform/tenants/{tenant_id}/regulatory-bindings`) and the tenant profile (`GET
/api/v1/tenant/regulatory-profile`, under `regulatory_policy.view`). #514 built the start-up checks
(Q13: `finaxis.deployment.market-check`, default `FAIL`, and `finaxis.deployment.binding-check`,
default `WARN`; `docs/operations/country-deployments.md`) and the tenant-segregation suite
(`segregation.TenantSegregationSuiteTests`, its report under `build/reports/tenant-segregation`),
with no migration. Designs are `docs/adr/0060-regulatory-packs-and-market-policy.md` (Accepted with
the recommended options) and `docs/database/regulatory-erd.md` ("As built (#511)", "As built
(#512)", "As built (#513)" and "As built (#514)"). Treat the module as partly built, not as a
finished policy: no product module posts until E0's gate is passed. The gate (#515) is recorded in
`docs/architecture/regulatory-readiness-report.md`: GO since 2026-12-23 (recorded by #527), with its
go-live conditions open, among them the unchecked amendments of GN 675 and LN 82 and the unrecorded
operating facts of the deployment runbook; read its known limits before a product module reads
`RegulatoryPolicy`.

The **reference event pattern** (ADR 0063) needs no broker: a transition's `eventFactories` (or
`TransitionEventPublisher`) publishes a typed `OutboxEvent` inside the transaction → the Namastack
outbox stores it with the change → after the commit its `@OutboxHandler` queues a JobRunr job under
a deterministic id → the job calls the external service. `MembershipActivated` is the example to
copy; `docs/architecture/transactional-outbox.md` is the how-to.

Known follow-ups (do not treat as bugs): `config` intentionally does not declare an
`@ApplicationModule` because it is infrastructure wiring rather than a domain module; JaCoCo
coverage verification is scoped to `iam` and `accounting`, each with its own 95% task, since a
`BUNDLE` rule cannot be scoped by package; the 18 Spring Data JDBC entities in
`FoundationJdbcEntities.kt` are convention scaffolding, not live write paths (all production
writes use jOOQ) — see `docs/adr/0014-spring-data-jdbc-auditing.md`. `notifications` sends real
welcome and organisation-invite emails over SMTP. Email delivery is OFF by default
(`finaxis.email.enabled=false`), and a startup WARN says so while it is off; see
`docs/adr/0016-email-delivery-transport-and-retry-classification.md` and
`docs/architecture/email-delivery.md`.

## Fiscal calendar and period close

See `docs/architecture/accounting-dates-and-periods.md` (#363).

- A fiscal year is built from a `FiscalYearLayout` (calendar months from any start month, 4-4-5 or
  13 x 4-week patterns, or validated explicit boundaries), never from a start, an end and a count:
  its bounds are derived and a month is a calendar month. A year spans 1 to 371 days whatever its
  layout (`accounting.fiscal_year_too_long`, #394); each calendar write records one audit row of
  dates, counts and lengths (`fiscal_year.materialise`, `fiscal_year.create`,
  `fiscal_period.add`). `addPeriod` appends one contiguous period to a year that is not fully
  divided, under the year's row lock. A year's closure is **derived** from its periods, never
  stored; listings are bounded pages (`FiscalCalendarQueryService`).
- A new year must fit the tenant's pack's `financial_year_start` (#522, ADR 0061 A3), read through
  `RegulatoryPolicy` (`accounting.fiscal_year_not_statutory`); only `binding_missing` and
  `parameter_missing` leave the layout free. A short year starts the day after any earlier year,
  and no year may leave a gap before a later short one that no year could fill.
- A period close decides whether the books may close in `FiscalPeriodCloseReadinessPolicy`,
  **under the period's exclusive lock** and against the snapshot read under it; the lifecycle
  service keeps the lock protocol and the transition. A new close condition belongs in the policy,
  in both `requireReady` and `problemsOf` (the lock-free answer of `GET .../close-readiness`),
  and a guard that reads before the lock is the race ADR 0022 exists to prevent. The previous period
  is locked `FOR SHARE` after the period's own lock, never the reverse. The proof it computes is
  recorded on the `CLOSE` transition-log row (`closeProof`), not in `audit_event`, whose allow-list
  forbids amounts. `finaxis.accounting.close-requires-no-reconciliation-break` (default `false`)
  adds the optional guard.
- **Period-end FX revaluation** (#445, ADR 0055; schema `V54`). `FxRevaluationPlanner` is the one
  computation: per monetary foreign account and branch scope with a position at the period's last day
  `P` (the head-office series is the tenant total less the branches, read through
  `LedgerBalanceSnapshot`), `target = round(F x r, functional minor unit, HALF_EVEN)` at the approved
  `CLOSING` rate dated exactly `P` (`ExchangeRateStore.approvedOn`) and `adjustment = target - Φ`.
  `FxRevaluationService` (`fx_revaluation.run`, `MEDIUM`, an `@IdempotentMutation(SERIALIZABLE)` route
  `POST /api/v1/accounting/fx-revaluations`; preview, run list and detail are `@GatedRead` on
  `fx_revaluation.view`) holds the period `FOR SHARE`, refuses `CLOSED`, `LOCKED`, not-open and a
  last day after the business date, inserts the `fx_revaluation_run` row, posts **one `REVALUATION`
  journal per branch scope** with an adjustment dated `P` (the engine waives `journal.post_prior_period`
  and the session-branch match for that entry type alone, `PostingPeriodResolver.lockAndValidate`'s
  `priorPeriodAuthorisedByCaller`), then the `fx_revaluation_line` rows and one `fx_revaluation.run`
  audit row (ids and counts only). A repeat posts only the new difference. The close's guard
  `fx_revaluation_current` (`FxRevaluationCloseCheck`, in `FiscalPeriodCloseReadinessPolicy` under the
  period's exclusive lock) recomputes the same plan and refuses with `FX_REVALUATION_NOT_CURRENT` or
  `FX_REVALUATION_CLOSING_RATE_MISSING`; it passes for a tenant with no monetary foreign position, and
  the count of accounts it confirmed is `closeProof.accountsRevalued`. A new close condition still
  belongs in the policy.
- **The year-end close** (#370, ADR 0049 refreshed by ADR 0059; schema `V58`). A fiscal year has no
  status of its own: closing its **final period** (the one ending on the year's last day), directly
  or by ADR 0048's approval, **is** the year-end close, and `FiscalPeriodCloseReadinessPolicy`
  derives the position from the periods (`FiscalYearStructureStore`, read under the period's lock).
  For the final period it adds, after `fx_revaluation_current`: every other period of the year
  `CLOSED` or `LOCKED` (`fiscal_year_has_open_period`), an `ACTIVE` `RETAINED_EARNINGS` account
  (`retained_earnings_account_missing`), and no `close_before_period_end`. Then, in the same
  `SERIALIZABLE` transaction and before the `CLOSE` transition, `YearEndCloseService` posts, per
  branch scope (head office is the tenant total less the branches, as the revaluation reads it),
  **one functional `CLOSING` journal** dated the year's last day `E`: every `INCOME` and `EXPENSE`
  account with a non-zero balance at `E` cleared on the opposite side, balanced by one line on the
  retained-earnings account **only when the scope's net is not zero**. `YearEndClosePlanner` is the
  one computation (the close and `GET /api/v1/accounting/fiscal-years/{id}/close-preview`); a
  re-close after a reopen posts only the difference (`posting_request.source_reference` is
  `fiscal-year-close:<year>:<branch key>:<n>`, `n` the period's prior `CLOSE` rows plus one) and a
  scope above 2,000 accounts is refused. The `CLOSE` log row's metadata lists the journals (ids and
  counts) and the audit row carries only `journalsPosted`. Reopen is ordered
  (`fiscal_year_closed`, `fiscal_year_followed_by_closed_year`) and reverses nothing. The income
  statement never counts a `CLOSING` journal, and the trial balance is post-closing unless
  `exclude_closing_journals`. The proof is `docs/operations/sql/fiscal-year-close-zero-pnl.sql`
  (the sweep runs it for each tenant's newest closed year). Never add a second caller of
  `YearEndCloseService`.
- **A close may be a request and an approval** (#379, ADR 0048). `FiscalPeriodCloseRequestService`
  requests, rejects and withdraws (a request names an `OPEN` period, one `PENDING` per period), and
  `FiscalPeriodLifecycleService.approveCloseRequest` approves, which **is** the close (same
  readiness, log row and proof, plus `closeRequestId` and `requestedBy`). All use
  `fiscal_period.close`; the requester never approves or rejects and only the requester withdraws.
  The tenant setting `require_maker_checker_for_period_close` (on only for a stored `true`, the
  opposite of ADR 0032's switches) removes the direct close, read through the accounting port
  `AccountingCloseControls` under the organisation row `FOR SHARE`; whatever it says, a pending
  request refuses the direct close. Every act locks the period, then the request (then the
  organisation, for the direct close only); a new act on a request keeps that order.
- The business date meets the calendar through `AccountingCloseReadiness.postingPeriodAvailability`:
  the readiness check `next_business_date_period_open` is `BLOCKING`, and the scheduled advance
  stops with `NEXT_PERIOD_MISSING`, `NEXT_PERIOD_NOT_YET_OPEN` or `NEXT_PERIOD_CLOSED`, a `WARN`
  per blocked day being the alert hook for #53. A tenant with **an approved GL
  account (`ACTIVE` or `INACTIVE`) but no fiscal year** is blocked like any calendar gap
  (`MISSING`, #437); only a tenant with **neither** has not adopted accounting and is exempt
  (`PostingPeriodAvailability.NO_CALENDAR`: readiness passes the check as not applicable and the
  advance proceeds as before), since one that cannot post yet has nothing to protect.

## Configuration

- **Properties first.** Configure framework and library behaviour (Spring Boot, Spring Modulith,
  Namastack, JobRunr, springdoc, Resilience4j, ...) through properties in `application*.yaml`
  and the environment variables they name, whenever a property exists. Write a `@Bean`,
  customizer or configurer only when it is absolutely necessary, because no property exists or
  the one that does cannot express the requirement, and justify it with evidence: its KDoc names
  the property looked for and why it does not fit (the library's configuration metadata or
  reference documentation), and the same change adds it to the inventory in
  `docs/development/configuration-properties.md`. Every framework or library upgrade re-checks
  that inventory and replaces what a new property now covers.

## Database and identifiers

The greenfield window is **closed** — `V1`–`V3` are the frozen base and every further change is a
forward-only `V4+` migration. Never edit `V1`–`V3`.

- `V1__foundation_schema.sql` — all 23 application tables, constraints, indexes, comments
- `V2__platform_reference_data.sql` — 54-code permission catalogue, `PLATFORM` organisation, the
  two platform roles and their grants
- `V3__bootstrap_tenant_and_administrator.sql` — bootstrap tenant and first administrator
- `V4__grant_local_admin_invite_approve_and_seed_checker.sql` — grants `user.invite`/
  `user.approve`/`user.assign_branch` to the bootstrapped `local-admin` role, missing from `V3`,
  and seeds a second bootstrap actor (`local.checker`) holding the same role, since `local.admin`
  cannot approve its own invitations
- `V5__accounting_permission_catalogue.sql` — seeds the 26-code accounting permission catalogue
  under a new `accounting` module code in the `41000000-…` identifier block, grants them to
  `PLATFORM_SUPER_ADMIN`, and gives the bootstrap `local-admin` the tenant-configuration subset.
  Reference data only; see `docs/security/accounting-authorization.md`
- `V6__accounting_fiscal_calendar_and_chart_of_accounts.sql` — the first accounting schema:
  `accounting_fiscal_year`, `accounting_fiscal_period`, `gl_account` and the two transition logs,
  transcribed from `docs/database/accounting-erd.md`. Installs `btree_gist` into a dedicated
  `extensions` schema, because jOOQ codegen reads `inputSchema = "public"` and an extension there
  would be generated into `com.finaxis.platform.jooq` on every build
- `V7__accounting_journal_schema.sql` — the immutable double-entry kernel: `posting_request`,
  `journal_entry` and `journal_line`, transcribed from `docs/database/accounting-erd.md`, plus the
  `reference_sequence` backfill that gives the SQL-created `PLATFORM` and bootstrap organisations
  the `JOURNAL` counter gapless numbering locks on
- `V8__accounting_posting_rules.sql` — versioned, effective-dated posting rules: `posting_rule`,
  `posting_rule_version`, `posting_rule_leg`, their transition log, and the `posting_request`
  rule-version foreign key `V7` left for the table to exist. A rule has no status of its own (retire
  its head to disable it) and, since #365 and with no migration, resolves only while it has an
  approved version in force on the posting date; approving a successor that does not start strictly
  after the business date is refused (as is a version that closes no head but would take over dates
  another rule has governed), as is a version that ties another rule or can never balance, and
  submission previews the legs against sample facts: see
  `docs/architecture/accounting-module-boundary.md` ("Posting rules") and
  `docs/database/accounting-erd.md`
- `V9__accounting_control_accounts_and_reconciliation.sql` — `is_control_account` and
  `control_subledger_kind` on `gl_account`, the `control_account_reconciliation_run` evidence
  table, and `idx_journal_line_subledger`
- `V10__accounting_manual_journals.sql` — the manual-journal draft aggregate: `manual_journal`,
  `manual_journal_line` and their transition log; approval posts through the engine
- `V11__accounting_control_account_uniqueness.sql` — replaces `idx_gl_account_control` with the
  unique `uq_gl_account_control_kind`, so a tenant has at most one control account per sub-ledger
  class. `SubledgerProofQuery` names the class, not the account, so a second one of a class could
  only ever be proven against an aggregate that is not its own
- `V12__accounting_manual_journal_external_reference.sql` — `manual_journal.external_reference`:
  one bounded column, so a document number has somewhere to live other than inside the narrative
- `V13__accounting_journal_line_append_guard.sql` — `fn_journal_line_append_guard` and
  `trg_journal_line_append_guard`, the repository's first trigger, **dropped by `V50`** (#419: its
  join to `journal_entry` took a relation-level `SIREAD` lock over every tenant's headers, so
  postings in different tenants aborted each other under `SERIALIZABLE`; `V50` holds the same rule
  declaratively, ADR 0052): an
  `AFTER INSERT … FOR EACH STATEMENT` guard on `journal_line` refusing any statement that leaves a
  journal holding more lines than its header's `line_count` declares. It closes the late append
  `REVOKE UPDATE, DELETE` cannot reach; because `line_count` is itself mutable, it is complete only
  against a role that cannot `UPDATE journal_entry`, which `V42` makes the application role (the
  owner stays unbound; `V42`'s header supersedes `V13`'s "once #54 lands"). A trigger is admitted
  here only against the five conditions in
  `docs/adr/0024-journal-line-append-guard-and-trigger-policy.md` — the old "this repository has
  zero triggers" rule is withdrawn, and `V7`'s frozen header comment saying otherwise is superseded
  by `V13`'s own header
- `V14__accounting_gl_account_daily_balance.sql` — `gl_account_daily_balance`, the **one** derived
  balance projection the accounting foundation approves, plus `idx_journal_entry_business_date`
  (which its incremental build enumerates through, and which carries `posting_date` in `INCLUDE`
  for the reader) and `idx_gl_account_daily_balance_watermark`. Sparse (written only for an account,
  branch, currency and posting date that moved) and carrying an opening balance forward, so an
  as-of balance is a checkpoint plus a bounded journal delta rather than a scan from inception.
  The checkpoint is taken strictly **before** the earliest posting date any journal recorded since
  the build's re-scan start touches (the watermark less `daily-balance-trailing-days`, so the reader
  distrusts exactly what the build re-reads; `ProjectionCheckpointRule` is the one implementation,
  shared by the per-account reader and the trial balance and statements; a build rule admits two
  callers of the journal-side read it takes (the rule and the projection proof's frontier) and fails
  on a third, and only the oracle tests (`LedgerBalanceSnapshotIntegrationTests`) would catch a
  second implementation written in SQL), never at the latest projected posting date: a posting
  backdated onto an already-projected day would otherwise be invisible to both halves of the read.
  Never authoritative: it is rebuildable from `journal_line` by a documented query, and when the two
  disagree the journal wins. Built by the business-date **advance**, not by close-of-business
  completing, since a backdated posting is legal while the date is `CLOSED` — see
  `docs/adr/0027-derived-balance-projection-and-its-build-trigger.md`

- `V15__accounting_branch_trial_balance_index.sql` — `idx_journal_line_branch_account_date`
  `(organisation_id, branch_id, posting_date, gl_account_id) INCLUDE (direction,
  functional_amount)`: the branch-scoped trial balance's own aggregate. The account-leading
  `idx_journal_line_account_date` answers a *tenant-wide* report, and asked for one branch it has
  to scan every account's whole window and discard the other branches; this one leads with the
  branch, so the report is a single index-only range scan of exactly that branch's rows
- `V16__accounting_posting_request_fingerprint_comment.sql` — one `COMMENT ON COLUMN`, no schema
  change: restates `posting_request.request_fingerprint` as the ADR 0023 digest of the caller's
  asserted inputs, never the resolved legs, superseding `V7`'s frozen comment that listed the legs
- `V17__accounting_posting_rule_version_cancelled.sql` — widens `chk_posting_rule_version_status`
  for `CANCELLED`, the terminal state a withdrawn draft moves to, so a draft whose author can no
  longer act on it does not block its rule's next version for good
- `V18__branch_opened_closed_on_backfill.sql` — a **data-only, best-effort backfill** of
  `branch.opened_on` and `branch.closed_on` for branches that predate the release that began
  stamping them on transition (#165). Where the column is still `NULL` it derives the date from the
  earliest `branch_transition_log` row entering `ACTIVE` / `CLOSED`, as that row's `created_at`
  converted to a date in the **organisation's** timezone (a zone not in the IANA list falls back to
  UTC; this includes offset ids such as `+03:00`, `UTC+03:00` or `GMT+3`, which can be a day off).
  The dates are **approximate** — a wall-clock day, not the business date at that moment — and a
  branch with no matching log row stays `NULL`. A derived `closed_on` earlier than `opened_on` is
  clamped up to it (and a derived `opened_on` later than a stored `closed_on` down to it) so
  `chk_branch_dates` can never fail the upgrade. Idempotent; writes no other column, not even
  `updated_at` or `row_version`
- `V19__branch_update_permission.sql` — **reference data only, no schema** (#203): seeds the
  `branch.update` permission (module `branch`, risk `HIGH`, id `40000000-…-000000000064`, the next
  free id after the highest the frozen `V2` foundation block uses) that now gates
  `PATCH /api/v1/branches/{id}` and `BranchProvisioningService.update` in place of `branch.create`,
  so a custom maker-only role can no longer edit a live branch with no checker. The grant-copy
  rule: `PLATFORM_SUPER_ADMIN` is granted it, and **every role (and every direct
  `membership_permission` override, with the same `ALLOW`/`DENY` effect) that holds `branch.create`
  at migration time is given it too**, so nobody who could `PATCH` before silently loses the
  ability; a role without `branch.create` receives nothing, and the bootstrap `local-admin` (which
  never held `branch.create`) and `PLATFORM_SUPPORT` are unchanged. After it runs the two codes are
  independent: to take `PATCH` away from a role, revoke `branch.update`; revoking `branch.create`
  no longer does. New organisations get it through `OrganisationBootstrapDefaults` on
  `TENANT_ADMIN` and `BRANCH_MANAGER` only. The new code takes `branch.create`'s status, not a
  literal `ACTIVE`, so a non-active `branch.create` cannot be widened by the copy. Idempotent
  (`ON CONFLICT DO NOTHING`), asserts its preconditions and post-conditions in-file, and
  supersedes the #165 docs' "reuses `branch.create`" — see `docs/security/authorization-model.md`
  ("Branch update"). A permission migration bypasses the Redis `iam.effective-permissions` cache
  (whose 5-minute TTL is only a backstop), so from `V19` that cache is **namespaced by the applied
  schema version**
  (`iam.effective-permissions:v<N>::…`, so an old rolling-deploy instance never feeds a stale set
  to a new one) **and cleared on every start** (`EffectivePermissionCacheStartupClearer`, after
  Flyway, before traffic; a Redis outage then is a logged warning, not a failed boot): the new
  permission is effective on a new instance's first request with no operator action. SQL run
  outside Flyway needs the cache flushed (restart, or delete `iam.effective-permissions:*`)
- `V20__platform_organisation_stays_active.sql` — **one table CHECK, no data** (#205):
  `chk_organisation_platform_always_active` on `organisation`,
  `id <> '00000000-…-000000000000' OR status = 'ACTIVE'`, so the reserved `PLATFORM` organisation
  can never leave `ACTIVE` (a suspended or deprovisioned platform organisation refuses every
  platform principal, and deprovisioning revokes every platform membership; recovery would be only
  by SQL). It is the database layer of three: `OrganisationProvisioningService` refuses the
  platform organisation on every tenant-id method with a 409
  `lifecycle.platform_organisation_protected`, after recording a durable `DENIED` audit row
  (`AuditService.recordIndependently`, so the rollback cannot take it), and the organisation
  transition graph carries a guard on every edge, so each holds without the others. It
  constrains one row and nothing else (every tenant keeps the full lifecycle), asserts in-file
  that the platform row exists and is `ACTIVE` before adding the constraint (which validates
  existing rows), and fails an offending
  `UPDATE` with SQLSTATE 23514 naming the constraint. It is a declarative CHECK, not a trigger, so
  ADR 0024 does not apply, and it does not cover `DELETE`, which no code performs and the foreign
  keys refuse while the seeded platform roles exist. Supersedes nothing — see
  `docs/security/authorization-model.md` and `docs/architecture/lifecycle-fsm.md`
- `V21__branch_approve_permission.sql` — **reference data only, no schema** (#208):
  `branch.approve` is now THE permission that approves a pending branch (tenant and platform
  `/activate`, and the checker's half of `/return`; a maker's withdraw stays `branch.create`,
  reactivating a suspended branch `branch.reactivate`), and `branch.activate` is
  **DEPRECATED**: runtime honours only `ACTIVE` permissions and no route checks it. It adds no
  code, so no id is allocated. Approval authority is **rebuilt from `branch.activate`**: while
  it is `ACTIVE`, every pre-existing `branch.approve` row, which conferred nothing because
  nothing checked it, is **discarded** (role grants and membership overrides, `ALLOW` and `DENY`
  alike, that have no `branch.activate` counterpart), then every `role_permission` row (system
  roles of existing tenants included) and every `membership_permission` override of
  `branch.activate` is copied with the same effect, and `branch.approve` is repaired to `ACTIVE`.
  Every principal's effective approval ability is therefore identical before and after: nobody
  widened, nobody narrowed, and an admin who composed an approver role around the dead code must
  re-grant it knowingly. While it rebuilds, V21 takes `LOCK TABLE role_permission,
  membership_permission IN SHARE ROW EXCLUSIVE MODE`, so grant writes by instances of the old
  release wait for the commit instead of being copied stale. A `DISABLED` source disables
  `branch.approve` and discards nothing. A `DEPRECATED` source with `branch.approve` `ACTIVE`
  **raises whatever the rows say** (the old runtime authorized nobody through a deprecated
  code, and matching rows cannot prove V21 completed earlier, so accepting them would open
  approval to every holder at once; the message says to disable `branch.approve` by hand or
  re-activate `branch.activate` and run again), which also makes a hand re-run refuse. The
  `branch.activate` rows are left in place, harmless. The effective-permission cache is
  namespaced by schema version and cleared at start by the mechanism introduced with V19.
  During a rolling deploy, old instances check the deprecated `branch.activate` and refuse
  approvals until replaced: fail-safe. The readiness
  check behind tenant reactivation counts only the codes of the current bundle and ignores
  extra rows, so `branch.activate` simply leaves `OrganisationBootstrapDefaults` (new tenants
  get `branch.approve` and not the deprecated code) and existing tenants stay ready. Asserts its
  preconditions and post-conditions in-file; supersedes the docs that named `branch.activate`
  as the checker's permission — see `docs/security/authorization-model.md` ("Branch approval")
  and ADRs 0028 and 0029
- `V22__permission_catalogue_metadata.sql` — **catalogue metadata, no grant changes** (ADR 0030
  decisions 7 and 8): adds `permission.kind` (`VIEW`, `MUTATION` or `CONTEXT`: 18 views, 3 context
  codes, 60 mutations), `permission.grant_scope` (`TENANT`, or `PLATFORM` for the 14 codes only ever
  evaluated in the PLATFORM organisation) and the join table `permission_view_requirement`
  (`permission_id` → `required_view_permission_id`, both `permission (id)`, unique pair, never
  equal; a join table because `user.invite` needs `membership.view` **and** `user.view`), and
  seeds all of them for the 81 live codes. **Both columns are `NOT NULL`, so a future permission
  migration must insert `kind`, `grant_scope` and, for a `MUTATION`, its
  `permission_view_requirement` rows in the same file, or it fails to apply**;
  `PermissionCatalogueMetadataTests` also fails until every mutation is paired with a view, every
  required code is a `VIEW`, and an `ACTIVE` mutation requires only `ACTIVE` views. A kind cannot
  be a cross-table `CHECK` and no trigger is allowed (ADR 0024), so the migration and that test
  are the enforcement. **No data backfill**: no `role_permission` or `membership_permission` row
  is touched, nothing about who can do what changes; the rule itself (role composition,
  `missing_view_permissions`, then the named 403) is enforced by the changes that read these rows,
  see "Authorization" and ADR 0030. The
  catalogue API (`GET /api/v1/tenant/permissions`) publishes `kind`, `grant_scope` and
  `required_view_permissions`. Re-runnable, with pre- and post-condition asserts in-file; it
  raises, naming the codes, if the catalogue holds a permission it cannot classify — see
  `docs/security/authorization-model.md` ("Catalogue metadata") and ADR 0030
- `V23__seeded_admin_roles_hold_every_permission_of_their_scope.sql` — **data only, no schema**:
  the owner's rule that an administrator role holds EVERYTHING in its scope. Every
  existing tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` (organisation
  `FINAXIS-LOCAL`, pinned by organisation, code and `system_role`) are granted every `ACTIVE`
  `grant_scope = 'TENANT'` code they lack (accounting maker and checker and the two break-glass
  codes included) and lose the platform-only `tenant.*` codes, the file's only deletion
  (access-neutral: they are evaluated only in the PLATFORM organisation);
  `PLATFORM_SUPER_ADMIN` is topped up to every `ACTIVE` code; `PLATFORM_SUPPORT` gains
  `auth.select_organisation`, `iam.profile.read` and the platform reads (still no accounting);
  `IAM_ADMIN` + `branch.view`, `BRANCH_MANAGER` + `user.revoke_branch` and `user.view`,
  `BRANCH_OPERATOR` + `branch.view` in every tenant. A seeded role is `system_role` plus its seeded
  code; a tenant-customised (`system_role = FALSE`) role is never touched, and the API cannot edit
  a seeded one. `local.admin` and `local.checker` become full tenant administrators: rotate or
  deactivate them in production. Idempotent, with pre- and post-condition asserts in-file; the
  effective-permission cache is cleared on every start, so it applies on the first request. **A
  later migration that adds an `ACTIVE` permission must grant it to the administrators it belongs
  to**, copying `V23`'s step 1a and step 2 for every tenant's `TENANT_ADMIN` (the drift test sees
  only `PLATFORM_SUPER_ADMIN` and `local-admin`) — see `docs/security/authorization-model.md` and
  ADR 0030
- `V24__bootstrap_failure_code_closed_set.sql` — **data plus one declarative CHECK, no new
  column**: `organisation_initial_administrator_bootstrap.last_failure_code` is now a **closed
  set** (`IDENTITY_PROVIDER_FAILED`, `CONFLICT`, `NOT_FOUND`, `INVALID_STATE`, `DATABASE_ERROR`,
  `UNEXPECTED`; `InitialAdministratorBootstrapFailureCode`, chosen from the exception's type, never
  its message) or `NULL`. Until now the failure recorder stored the raw exception message
  (truncated to 100 characters), which `GET /api/v1/tenant` and the platform tenant routes returned
  to every `tenant.view` holder and which could carry SQL, Keycloak output or an email address.
  **The rewrite is one-way and on purpose**: V24 sets every non-`NULL` value outside the set to
  `UNEXPECTED` (a member is left alone; no other column, not even `updated_at` or `row_version`,
  is written), destroying the stored raw text, then adds `chk_bootstrap_failure_code`, so no write
  path can store free text again. A CHECK, not a trigger, so ADR 0024 does not apply. **No
  exception message leaves the failure recorder, a job handler or `ApiExceptionHandler`**: each logs
  the exception and root-cause class names with message-free frames (`toMessageFreeStackTrace`; the
  throwable is never passed to the logger, so Sentry never sees it either), and a job handler throws
  only a `JobFailureException`, whose text is a closed code or a class name (ADR 0063), so
  `jobrunr_jobs` holds no message. `identity_dispatch_log.last_error` holds the code and the class
  or failure kind; rows written before that rule keep the raw message (database only; no API returns
  it). **A new failure kind needs a new enum member and a
  forward migration that widens the CHECK in the same change.** Idempotent, with pre- and
  post-condition asserts in-file — see `docs/operations/tenant-provisioning.md` ("Failed
  initial-administrator bootstrap") and `docs/security/authorization-model.md`
  ("Bootstrap failure code")
- `V25__audit_event_branch_index.sql`, `V26__audit_event_actor_subject_index.sql`,
  `V27__audit_event_outcome_index.sql`, `V28__audit_event_severity_index.sql` — **one partial
  index each, no data, no trigger** (#183): the audit search filters that would otherwise count
  by scanning a tenant's whole log. `idx_audit_event_organisation_branch_time`
  (`branch_id IS NOT NULL`), `..._subject_time` (`actor_external_subject IS NOT NULL`),
  `..._outcome_time` (`outcome <> 'SUCCESS'`) and `..._severity_time` (`severity <> 'INFO'`),
  each `(organisation_id, <column>, event_time DESC)`. The unselective filters (`actor_type`,
  `action_prefix`, `SUCCESS`, `INFO`) stay on V1's `idx_audit_event_organisation_time`, and the
  free-text `q` is bounded in the application (31-day window, `occurred_from` required) instead of
  by a trigram index. `JooqAuditEventQueries` inlines the outcome and severity literals so the
  partial predicates hold in generic plans (`AuditQueryPlanTests`).
  **This is the repository's convention for an index on a big, hot table** (owner ruling):
  `CREATE INDEX CONCURRENTLY IF NOT EXISTS`, one index per migration, the migration made
  non-transactional by a `V<N>__….sql.conf` holding `executeInTransaction=false` next to it, and
  an invalid-index guard first (a `DO` block that raises, with the operator step, when an
  `INVALID` index of that name exists, since `IF NOT EXISTS` would skip it and
  `DROP INDEX CONCURRENTLY` cannot run inside the block). Flyway therefore runs with
  `spring.flyway.postgresql.transactional-lock: false` (and the jOOQ codegen Flyway likewise): a
  concurrent build never finishes under the transactional advisory lock. `AuditIndexMigrationTests`
  proves all of it on PostgreSQL. A failed concurrent build needs the operator step in
  `docs/operations/audit-index-migrations.md`. It adds no trigger, so it does not touch ADR 0024
- `V29__audit_event_subject_user.sql` — the one column: nullable
  `audit_event.subject_user_id UUID`, no default, no data change, no trigger, **no foreign key**
  (#186). It holds the user an event is ABOUT, set by the writer at write time from a typed field,
  never parsed from metadata. It is not a foreign key because an audit row must outlive the user it
  names; the neighbouring `actor_user_id` carries one (V1), and V29's header records why this column
  does not. Transactional, with `SET LOCAL lock_timeout = '5s'` before its `ACCESS EXCLUSIVE` ALTER
  so a lock held on `audit_event` cannot stall audit writes indefinitely. Rows written before V29
  keep a `NULL`: there is no backfill, and the cut-over is in
  `docs/operations/audit-index-migrations.md`.
- `V30__audit_event_subject_user_index.sql` (+ `.sql.conf`, `executeInTransaction=false`) — the
  one index, `idx_audit_event_organisation_subject_user_time` on
  `(organisation_id, subject_user_id, event_time DESC) WHERE subject_user_id IS NOT NULL`, built
  under the V25-V28 convention above:
  `CONCURRENTLY`, one index, the invalid-index guard, and `AuditIndexMigrationTests` proving it. The
  name is distinct from V26's `idx_audit_event_organisation_subject_time` (actor subject). jOOQ
  regenerates `AUDIT_EVENT.SUBJECT_USER_ID` and the index from V29 and V30 at build; never hand-edit
  generated code.
- `V31__retire_legacy_setting_rows.sql` — **data only** (#272): closes (`effective_to`, no delete) the
  current `organisation_setting` rows keyed `base_currency` (a read-only mirror of
  `organisation.base_currency_code`) and `business-date.timezone` (seeded once by `V3`), which
  nothing reads, and any current `false` of the two maker-checker switches (a saved default from
  when nothing read them, which the release would otherwise turn into an opt-out). Idempotent, writes only `effective_to` and `updated_at`, asserts in-file that none
  stays current; see `docs/operations/tenant-settings.md`.
- `V32__user_and_membership_update_permissions.sql` — **reference data only** (#161, ADR 0033):
  `user.update` (`MUTATION`, `PLATFORM` scope, `HIGH`, requires `user.view`, id `…065`) gates
  `PATCH /api/v1/platform/users/{id}`, and `membership.update` (`MUTATION`, `TENANT` scope, `HIGH`,
  requires `membership.view`, id `…066`) gates `PATCH /api/v1/memberships/{id}`. Both go to
  `PLATFORM_SUPER_ADMIN`; `membership.update` also to every tenant's seeded `TENANT_ADMIN` and the
  bootstrap `local-admin` (the V23 rule). It writes `kind`, `grant_scope` and the view requirements
  in the same file, asserts its pre- and post-conditions in-file, and is idempotent. The catalogue
  was then 83 codes, 82 `ACTIVE`.
- `V33__role_archive.sql` — **one table and one permission** (#297, ADR 0035):
  `role_transition_log` (the role status FSM's log: `ACTIVATE`, `DEACTIVATE`, `ARCHIVE`,
  `ARCHIVE_DISABLED`; composite foreign key `(organisation_id, entity_id)` to `role`) and
  `role.archive` (`MUTATION`, `TENANT` scope, `HIGH`, requires `role.view`, id `…067`). `ARCHIVED`
  (always allowed by `chk_role_status`) is now a **terminal** state, reachable from `ACTIVE` or
  `DISABLED`, refused with a 409 naming the count while the role has an `ACTIVE` assignment, and
  never for a system role; an archived role is hidden from the default role list, not edited, not
  assigned and **keeps its code** (no partial unique index). `PLATFORM_SUPER_ADMIN`, every tenant's
  seeded `TENANT_ADMIN` and the bootstrap `local-admin` get the code (V23's rule); no other role
  does. It writes `kind`, `grant_scope` and the view requirement in the same file, asserts its
  pre- and post-conditions in-file, and is idempotent (`IF NOT EXISTS`, `ON CONFLICT DO NOTHING`).
  No trigger. The catalogue was then 84 codes, 83 `ACTIVE`. ADR 0035 supersedes ADR 0034 decisions 1
  and 2: see "Authorization" for the lock every assignment path must take.
- `V34__audit_export_permission.sql` — **reference data only, no schema** (#167, ADR 0039):
  `audit.export` (`MUTATION`, `TENANT` scope, `HIGH`, module `audit`, requires `audit.view`, id
  `…068`) gates `GET /api/v1/tenant/audit-events/export`, the streamed CSV of the audit search
  filters (`occurred_from` required, window at most 31 days, more than 10,000 rows refused with 400
  `audit.export_too_large`, fixed columns without personal data). `PLATFORM_SUPER_ADMIN`, every
  tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` get it (V23's rule); **no other
  role does: `TENANT_AUDITOR` holds `audit.view` and cannot export**, and no non-admin default
  bundle may name it. It writes `kind`, `grant_scope` and the view requirement in the same file,
  asserts its pre- and post-conditions in-file, and is idempotent. No trigger. The catalogue was
  then 85 codes, 84 `ACTIVE`. `AuditPermissionGuardAdapter` now uses `requirePermissionWithViews`;
  each export request writes one `audit.export` audit row (`q` and `actor_subject` stored as
  `[redacted]`), the one read-like route that audits — see `docs/architecture/audit-logging.md`.
- `V35__membership_member_number.sql` — **one column, two constraints and a backfill** (#287,
  ADR 0040, superseding ADR 0033 decision 6): nullable `user_organisation_membership.member_number
  BIGINT`, `CHECK (member_number > 0)` and `UNIQUE (organisation_id, member_number)` (a person in
  two tenants has two numbers). The number comes from the organisation's `MEMBER`
  `reference_sequence` counter, taken by `JooqFoundationLifecyclePersistence.saveMembership` in the
  transaction that first makes a membership `ACTIVE` (`ReferenceSequences.next`, an upsert that
  row-locks the counter, so a rollback hands it back and the numbers stay gapless); the same write
  stamps `joined_at` while it is null. Kept through suspension, revocation and re-invite, never
  edited; `null` until first activated. The backfill numbers every membership ever active in the
  order it first became active and moves each counter past the highest number, under
  `LOCK TABLE ... IN SHARE ROW EXCLUSIVE MODE` (the V21 precedent) with a 5 s lock timeout; it
  writes only `member_number`. No CHECK that an `ACTIVE` membership has a number, because an old
  instance activates without one during a rolling deploy; `V38` adds it, a release later. **A new
  path that makes a membership `ACTIVE` must go through
  `saveMembership`** (or take a number with `ReferenceSequences.next` itself, as
  `LocalPlatformSmokeMembershipSeeder` does). Asserts its pre- and post-conditions in-file; no
  trigger.
- `V36__audit_event_retention_comment.sql` — **one `COMMENT ON TABLE`, no schema, no data** (#278,
  ADR 0042, amending ADR 0007): restates `audit_event` as append-only **except the retention job**,
  superseding V1's comment, as V16 restated a column. The job (`AuditRetention`, recurring JobRunr
  `audit-retention`, **`finaxis.audit.retention.mode` `OFF` by default**, `DRY_RUN` counts, `ON`
  deletes) deletes, for each tenant that stores `audit_retention_days`, only rows older than
  `max(stored, 2555)` days that are `INFO` **and** `SUCCESS` and not an amendment the maker-checker
  rules still read (`branch.update` of a `DRAFT`/`PENDING_APPROVAL`/`SUSPENDED` branch,
  `organisation.amend_draft` of a `DRAFT`/`PENDING_APPROVAL`/`PROVISIONING` tenant, #255), in
  batches under a bounded lock wait and a per-tenant advisory lock, each re-reading the period under
  the settings writers' lock and writing its own `HIGH` `audit.retention_purge` row in the same
  transaction as the delete. **`JooqAuditRetentionStore.deleteBatch` is the only code
  that may delete from `audit_event`, and nothing may update it** (`AuditRetentionDeletePathTests`).
  The catalogue now bounds `audit_retention_days` to 2555-36500 on every write path. The
  application still connects as the table owner; a separate deletion role is later work.
- `V37__normalise_offset_time_zones.sql` — **data only, no schema** (#331): every
  `organisation.timezone` and `branch.timezone` that spells a whole-hour UTC offset in a layout
  `ZoneId.of` reads (`+3`, `+03:00`, `UTC+3`, `GMT-05:00`, `Z`, ...; accepted before #276's
  `TimeZoneRule`) becomes the IANA id of the same fixed offset: `UTC` for zero, `Etc/GMT-3` for
  `+03:00` (the `Etc` names invert the sign; `Etc/GMT-14` to `Etc/GMT+12`). Every local date is
  unchanged and SQL's `AT TIME ZONE` now agrees with Kotlin. It writes only `timezone` (not
  `updated_at` or `row_version`), never guesses a region, leaves minute offsets (`+05:30`),
  out-of-range offsets and misspelt ids alone, and uses one session-local `pg_temp` function it
  drops at the end (no trigger, nothing persists). Idempotent, with pre- and post-conditions
  in-file. What it leaves is reported at every start by `StoredTimeZoneStartupWarning` (counts and
  up to ten ids per table, never the stored text; a database error is logged by class name and does
  not stop the boot); the fixes are in `docs/operations/tenant-settings.md` ("Time zones stored
  before the rule").
- `V38__membership_active_requires_member_number.sql` — **one declarative CHECK, after a backfill**
  (#332, ADR 0040 decision 7): `chk_membership_active_has_member_number`,
  `CHECK (membership_status NOT IN ('ACTIVE', 'SUSPENDED') OR member_number IS NOT NULL)`, the
  check `V35` deferred. Under `V35`'s table lock and lock timeout it first numbers, by `V35`'s rules
  and order, any membership ever active that still has no number (one an instance older than #287
  activated after `V35` ran), moves each `MEMBER` counter past the highest number, then adds the
  CHECK (validating every row) and restates the column comment. Writes only `member_number`; no
  trigger (ADR 0024 does not apply); idempotent, with pre- and post-conditions in-file. **Deploy it
  only once no instance older than #287 runs**: such an instance's activation now fails with
  SQLSTATE 23514 (a 500) until it is replaced. **A test fixture that inserts an `ACTIVE` or
  `SUSPENDED` membership directly takes its number from `TestMemberNumbers`** (the organisation's
  `MEMBER` counter, as the application does), or the insert fails.
- `V39__user_assign_self_permission.sql` — **reference data only, no schema** (#342, ADR 0044):
  `user.assign_self` (`MUTATION`, `TENANT` scope, `HIGH`, module `iam`, requires `user.view`, id
  `…069`), which `POST /api/v1/tenant/role-assignments` and `POST /api/v1/tenant/branch-assignments`
  require, tenant-wide, when the user being assigned is the caller (and
  `POST /api/v1/tenant/roles/{role_id}/permissions` and `.../activate` when the caller holds the
  role).
  `PLATFORM_SUPER_ADMIN`, every tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` get
  it (V23's rule); **no other role does**, no non-admin default bundle may name it, and the API
  refuses to grant it to any role (422). It writes `kind`, `grant_scope` and the view requirement
  in the same file, asserts its pre- and post-conditions in-file, and is idempotent. No trigger.
  The catalogue was then 86 codes, 85 `ACTIVE`.
- `V40__accounting_journal_line_header_agreement.sql` — **declarative only, no trigger, no data**
  (#360; ADR 0024 does not apply): a `journal_line` now agrees with its `journal_entry` on period,
  posting date, both currency codes and branch, and a line in the functional currency converts at
  par. It adds `branch_key`, a NOT NULL `STORED` generated column on **both** journal tables
  (`COALESCE(branch_id, <all-zero UUID>)`, because a composite foreign key skips a row with a NULL
  in it and so would exempt every branchless line), `uq_journal_entry_line_agreement` on
  `journal_entry (organisation_id, id, fiscal_period_id, posting_date, currency_code,
  functional_currency_code, branch_key)` and `fk_journal_line_entry_agreement` over the same seven
  columns, which **replaces** V7's `fk_journal_line_entry` (a violation it used to report under that
  name is now reported under the new one). `chk_journal_entry_branch_not_nil` and
  `chk_journal_line_branch_not_nil` keep the all-zero UUID from also being a real branch, and
  `chk_journal_line_same_currency_identity` is `currency_code <> functional_currency_code OR (amount
  = functional_amount AND exchange_rate = 1)`, **relaxed deliberately by #122** for foreign-currency
  lines. A header's period, date, currency pair or branch can no longer be updated under its lines,
  nor a line's own copy, as a consequence of the key. **It does not enforce that the lines sum to
  the header or that a journal holds exactly `line_count` lines (both `V46`'s, at commit),
  immutability (#359, `V42`), that `posting_date` lies in the period,
  or that a journal agrees with its `posting_request`**: the ERD lists each with what detects it.
  The detectors are three read-only proof queries under `docs/operations/sql/`
  (`journal-header-vs-lines.sql`, `journal-numbering-counter.sql`, `journal-numbering-gaps.sql`, see
  `docs/operations/journal-integrity-proofs.md`), each tested with an injected violation by
  `JournalProofQueriesIntegrationTests`, and `JournalIntegrityAttackTests` pins every scenario as
  refused or reported. `ADD COLUMN ... STORED` rewrites both tables under `ACCESS EXCLUSIVE`
  (`lock_timeout` 5 s), so it is meant for small or empty tables; it refuses, naming the first row,
  to constrain a ledger that already breaks a constraint (a repair is an accounting decision),
  asserts its shape in-file, and is **not** idempotent (one transaction, applied once). **A test
  fixture that writes a line takes the period, posting date, currency pair and branch from its
  header**, or the insert fails with `fk_journal_line_entry_agreement`.
- `V41__accounting_fiscal_period_lock_permission.sql` — **reference data only, no schema** (#364):
  `fiscal_period.lock` (`MUTATION`, `TENANT` scope, `HIGH`, module `accounting`, requires
  `fiscal_period.view`, id `41000000-…-027`, the next free id of the accounting block), which
  `FiscalPeriodLifecycleService.lock` now checks through the **break-glass** path (no system-actor
  exemption, a mandatory reason, an actor other than the latest closer, each refusal audited
  `DENIED`) in place of `fiscal_period.close`. `PLATFORM_SUPER_ADMIN`, every tenant's seeded
  `TENANT_ADMIN` and the bootstrap `local-admin` get it (V23's rule); **no other role does**: the
  default `ACCOUNTING_APPROVER` keeps `fiscal_period.close` and cannot lock, and the code is in
  `AccountingPermissions.BREAK_GLASS`, so no non-admin default bundle may name it. It writes `kind`,
  `grant_scope` and the view requirement in the same file, asserts its pre- and post-conditions
  in-file (including that no seeded `ACCOUNTING_APPROVER` holds it), and is idempotent. No trigger.
  The catalogue was then 87 codes, 86 `ACTIVE`; the accounting block was `…01`–`…27`.
- `V42__accounting_application_role_and_ledger_privileges.sql` — **roles and grants, no table, no
  data, no trigger** (#359, delivering #54): the application no longer connects as the schema
  owner, whom PostgreSQL never binds by a `REVOKE`. It creates the NOLOGIN group role named by the
  Flyway placeholder `app-role` (`spring.flyway.placeholders.app-role`,
  `FINAXIS_DATABASE_APP_ROLE`, default `finaxis_app`) when absent (an owner without `CREATEROLE`
  fails with the operator step), grants it `USAGE` but **no `CREATE`** on `public` (revoked from
  `PUBLIC` too: an object it could create there would sit on the owner's search path, where a
  planted overload runs with the owner's rights) and `USAGE, CREATE` on the owner-owned schema
  `platform_runtime`, where the starters (JobRunr, the Namastack outbox, Modulith's
  `event_publication`) create their tables through the pool, whose search path is
  `platform_runtime, public` (`spring.datasource.hikari.data-source-properties[currentSchema]`); and
  `SELECT, INSERT, UPDATE, DELETE` on every owner table in `public`, by `ALTER DEFAULT PRIVILEGES`
  on every later one too, and then narrows:
  `journal_entry`/`journal_line` `SELECT, INSERT` only; `posting_request` and
  `control_account_reconciliation_run` `SELECT, INSERT` plus a **column-level** `UPDATE` on exactly
  the columns `markPosted` (six) and resolving a break (seven) write, so the identity
  (`source_reference`, `request_fingerprint`) and the evidence cannot be rewritten; the four
  accounting transition logs `SELECT, INSERT`; `gl_account` no `DELETE`; `audit_event` no `UPDATE`
  (it keeps `DELETE` for the retention job, ADR 0042); `flyway_schema_history` `SELECT`. No
  `TRUNCATE`, `REFERENCES` or `TRIGGER` anywhere. `UPDATE` stays on every table the engine
  row-locks, because a locking read needs it. Flyway migrates as the owner (`spring.flyway.user`,
  `FINAXIS_FLYWAY_USERNAME`) and the pool connects as a LOGIN member of the group role
  (`FINAXIS_DATASOURCE_USERNAME`, default `finaxis_app_login`; `compose.yaml` ignores its postgres
  for connection details and `docker/postgres/initdb` creates both roles), still with
  `transactional-lock: false`. `DatabaseApplicationRoleCheck` refuses to start a pool whose role
  owns `journal_line`, is a member of its owner, is a superuser, or holds on a narrowed table more
  than `V42` leaves it (`UPDATE`, `DELETE` or `TRUNCATE`, `journal_entry` included, or a
  column-level `UPDATE` beyond the two documented column sets; one list, `NarrowedTablePrivileges`,
  which `ApplicationRolePrivilegesTests` also reads; #391,
  `finaxis.database.application-role-check`: `FAIL` default, `WARN`, `OFF`), and logs at `ERROR`,
  never refusing, starter-managed tables left in `public`. The application role may still `DELETE`
  any `audit_event` row (the retention bound is code).
  Supersedes `V13`'s "complete only once #54 lands"; asserts pre- and post-conditions in-file;
  idempotent. See `docs/database/accounting-erd.md` ("Database
  privileges") and `docs/operations/coolify-deployment.md` ("Database roles").
- `V43__accounting_rebuild_evidence_and_manual_journal_revisions.sql` — **two append-only tables,
  no data, no trigger** (#387): the free text #366 took off `audit_event` gets an accounting home.
  `gl_account_daily_balance_rebuild` holds one row per accepted `DailyBalanceProjectionService
  .rebuild` (actor, account, branch scope, `from_date`, the reason, 1-500 characters and not blank,
  series rebuilt, the stamped business date), written in the rebuild's transaction and read by
  `DailyBalanceRebuildHistoryService.list` under `reconciliation.view`; a reason over 500
  characters is refused (`accounting.daily_balance_rebuild_reason_too_long`, audited `DENIED`
  like a missing one), and so, before the build lock and unaudited, is an account or branch the
  tenant does not have
  (`accounting.gl_account_not_found`, `accounting.branch_not_in_organisation`; another tenant's id
  reads as unknown), which would otherwise fail the evidence row's foreign keys.
  `manual_journal_revision` holds each draft version an amendment **replaced** (revision number,
  the replaced `row_version`, title, narrative, external reference, branch, dates, and the lines as
  a `lines_jsonb` array with decimal-string amounts), written by `ManualJournalService.amend` under
  the header lock before it overwrites the draft, and read by `ManualJournalService.revisions`
  under `journal.view`. The audit rows keep only lengths and `amendedFromRowVersion`. **The
  application role holds `SELECT, INSERT` on both**, granted explicitly after a `REVOKE ALL` (so
  the grant holds whichever owner runs it), asserted in-file; both are in
  `ApplicationRolePrivilegesTests`' map. `CREATE TABLE` without `IF NOT EXISTS`, on purpose: a
  pre-existing table of either name fails the precondition. See `docs/database/accounting-erd.md`
  ("Column definitions for the issue #387 tables").
- `V44__platform_runtime_owned_by_migrating_role.sql` — **one in-file assertion, no table, no data,
  no grant, no trigger** (#391): schema `platform_runtime` exists and is owned by the role Flyway
  migrates as, or it raises with the operator step (`ALTER SCHEMA platform_runtime OWNER TO` that
  role). A schema's owner may grant on it and drop what is in it, so `V42`'s protection holds only
  while the owner owns it, and `V42`'s `IF NOT EXISTS` accepts a schema someone else created first;
  until now only a test pinned it. Read-only, so idempotent
  (`PlatformRuntimeOwnershipMigrationTests` runs the file). Not accounting. The hand-written SQL
  that reads application tables
  (`JooqGlAccountStore`, `JooqReportingAdapters`, `JooqDailyBalanceStore`) names `public.` for the
  same reason: `platform_runtime` leads the pool's search path, so an unqualified name could be
  shadowed from there (`RawSqlSchemaQualificationIntegrationTests`). **New hand-written SQL
  qualifies every application table with `public.`, and schema-qualifies every function it calls
  (normally `pg_catalog.`)** (#405): `pg_catalog` is searched first, but an exact-match overload
  planted in `platform_runtime` (a `hashtextextended(text, integer)` for `hashtextextended(x, 0)`)
  still wins over a built-in that needs a cast. `RawSqlSchemaQualificationIntegrationTests` scans
  production hand-written SQL for an unqualified call and proves the planted overload. The scan is
  lexical, not a parser: it accepts any schema qualifier, and SQL words that precede a `(`
  (`COALESCE`, `IN`, a CTE's column list) are allow-listed in the test. SQL jOOQ's DSL renders is
  out of scope.
- `V45__accounting_stranded_draft_cancellation.sql` — **one permission, one widened CHECK and one
  rebuilt unique index, no data, no table, no trigger** (#390): `accounting_draft.cancel`
  (`MUTATION`, `TENANT` scope, `HIGH`, module `accounting`, requires `gl_account.view` **and**
  `journal.view`, id `41000000-…-028`), which `GlAccountLifecycleService.cancelStranded` and
  `ManualJournalService.cancelStranded` check through the **break-glass** path
  (`AccountingControls.requireStrandedDraftCancellation`: no system-actor exemption, a person, a
  mandatory reason of at most 500 characters, each refusal audited `DENIED`) so an administrator
  can cancel a `DRAFT` whose author can no longer act; `PLATFORM_SUPER_ADMIN`, every tenant's seeded
  `TENANT_ADMIN` and the bootstrap `local-admin` get it (V23's rule), **no other role does**, and it
  is in `AccountingPermissions.BREAK_GLASS`. `chk_gl_account_status` admits `CANCELLED` (a new
  `CANCEL` transition, `DRAFT` only; the manual journal has had `CANCELLED` since `V10`), and
  `uq_gl_account_organisation_code` becomes a **partial unique index `WHERE status <>
  'CANCELLED'`** (same name), so a cancelled draft frees its code; the chart listing and
  `findByCode` skip `CANCELLED` rows, the cancel releases a control classification in the same
  write, and a `CANCELLED` child is not live for its parent's deactivation. The author's own rules
  are unchanged. Built in-transaction under a 5 s lock timeout (`gl_account` is a small
  configuration table, not a hot one). Re-runnable, asserts its pre- and post-conditions in-file
  (`StrandedDraftCancelPermissionMigrationTests` runs the file). The catalogue is now 88 codes, 87
  `ACTIVE`; the accounting block is `…01`–`…28`. See `docs/database/accounting-erd.md` ("A stranded
  draft is cancelled by an administrator").
- `V46__accounting_journal_entry_balanced_at_commit.sql` — **one function and one deferred
  constraint trigger, no table, no data, no grant** (#361, ADR 0047, after #119 measured its cost):
  `fn_journal_entry_balanced` and `trg_journal_entry_balanced`, `CONSTRAINT TRIGGER ... AFTER INSERT
  ON journal_entry DEFERRABLE INITIALLY DEFERRED FOR EACH ROW`, **the repository's only trigger
  since `V50` dropped `V13`'s** (the second when it was added). At commit it refuses (`23514`,
  naming the journal, never an amount) any journal inserted in the transaction whose lines do not
  number `line_count` or do not sum to `total_debit_functional`/`total_credit_functional`; so an
  empty or under-count header no longer commits. Deferred because a journal is whole only at the end
  of its transaction, which is why ADR 0047 amends ADR 0024's condition four (and ADR 0020's
  rejection of a deferred trigger on cost). The engine's verification read refuses the same journal
  first, so through the posting path it never fires. `SECURITY INVOKER` with `search_path =
  pg_catalog, public, pg_temp`; `SET CONSTRAINTS ... IMMEDIATE` only moves the check earlier. It
  fires on a new header, not on a line (a line added later to an earlier journal is for `V50`'s key
  to refuse and the proof to report), and binds the application role, not the owner or a superuser,
  so the scheduled header-versus-lines proof stays. Proves the existing ledger with the same
  predicate first and refuses to install over a violation (a repair is an accounting decision);
  asserts its shape in-file; one transaction, `lock_timeout` 5 s. **A test fixture writes a
  journal's header and lines in one transaction** (`JournalSchemaFixture.inTransaction` or
  `insertBalancedJournal`); an incomplete journal is asserted inside `inRolledBackTransaction`, and
  a defect a proof must report is committed as the owner with
  `JournalSchemaFixture.plantBypassingTriggers` (every trigger skipped). Such plants are committed
  into the context's shared database, so a ledger-wide assertion is narrowed to the test's tenant.
- `V47__accounting_fiscal_period_close_request.sql` — **one table, no data, no trigger** (#379,
  ADR 0048): `fiscal_period_close_request`, a request to close one period that a second person
  approves or rejects and only its requester withdraws (`PENDING`, `APPROVED`, `REJECTED`,
  `WITHDRAWN`). Its CHECKs carry the rules the service enforces first: a decision is recorded whole
  (`decided_by` and `decided_at`) exactly when the request is no longer `PENDING`, the requester
  never approves or rejects, a withdrawal is the requester's, a rejection and only a rejection has
  a reason, and both reasons are 1-500 characters with one that is not whitespace. The partial
  unique index `uq_fiscal_period_close_request_pending` allows one `PENDING` request per period, and
  `fk_fiscal_period_close_request_period` pins the period to the request's tenant. The actor
  columns have no foreign key (an actor's record outlives them, as `audit_event`'s does). **The
  application role holds `SELECT, INSERT` and a column-level `UPDATE` on the decision columns
  only** (`status`, `decided_by`, `decided_at`, `decision_reason`, `updated_at`, `updated_by`,
  `row_version`), granted after a `REVOKE ALL` and listed in `NarrowedTablePrivileges`, so who
  asked, for which period and why cannot be rewritten. `JooqFiscalPeriodCloseRequestStore` writes
  it, for `FiscalPeriodCloseRequestService` and `FiscalPeriodLifecycleService.approveCloseRequest`
  (see "Fiscal calendar and period close"). Asserts its pre- and post-conditions in-file;
  `CREATE TABLE` without `IF NOT EXISTS`, on purpose (`V43`'s precedent).
- `V48__accounting_account_currency_and_designation.sql` — **columns, constraints and backfills,
  no table, no grant, no trigger** (#122, ADR 0050, `docs/database/accounting-erd.md` "Per-account
  currency and declared rates"): a GL account holds **one currency** and a journal may hold lines in
  several. `gl_account.currency_code` (`CHAR(3) NOT NULL`, no default, `chk_gl_account_currency`)
  is backfilled from the organisation's base currency, and `uq_gl_account_currency_key` lets
  `fk_journal_line_account_currency` (`organisation_id, gl_account_id, currency_code`) **replace**
  `V7`'s `fk_journal_line_account`: a line is in its account's currency, and an account's currency
  cannot be updated under a line (`23503`). `V40`'s agreement key
  (`uq_journal_entry_line_agreement`, `fk_journal_line_entry_agreement`, same names) is rebuilt
  **without** `currency_code`: a line still
  agrees with its header on period, posting date, functional currency and branch, and the header's
  `currency_code` is the currency every line shares, or the functional one when they are mixed.
  `gl_account.designation`
  (`chk_gl_account_designation`: `FX_ROUNDING` only; `chk_gl_account_designation_fx_rounding`: a
  postable, manual-posting `INCOME` or `EXPENSE` account that is not a control account) with
  `uq_gl_account_designation` (one live account per designation per tenant, `CANCELLED` not
  counted). `manual_journal_line` gains a nullable conversion pair (`exchange_rate`,
  `functional_amount`, both or neither, both positive), backfilled to `(1, amount)` for every line
  in its tenant's functional currency. The rules no `CHECK` can state are the chart's
  (`ChartOfAccountsService`): an omitted currency is the functional one, an explicit one a
  settlement currency, it changes only while `DRAFT`; a control account, an `INCOME` or `EXPENSE`
  account (a year-end close could not clear a foreign one) and the `FX_ROUNDING` account are
  functional (`accounting.control_account_currency_not_functional`,
  `accounting.profit_and_loss_account_currency_not_functional`,
  `accounting.gl_account_designation_invalid`), a second holder is a 409
  `accounting.gl_account_designation_taken`, and the `FX_ROUNDING` account is never deactivated
  (`accounting.fx_rounding_account_in_use`). It **refuses, naming the first `journal_line`, to
  migrate a ledger holding a line outside its organisation's base currency** (a repair is an
  accounting decision). The engine half followed with no migration (ADR 0050, Accepted; see
  `docs/architecture/accounting-foundation.md` "Posting Across Currencies"): a leg is in its
  account's currency, a foreign leg declares its rate (functional units per one unit) and functional
  amount, a manual journal's are recomputed and a rule's residual takes the remainder, a rounding
  residue is one `FX_ROUNDING` line, admitted only while the other lines balance before rounding
  (`|Σ ±amount × rate|` under half a minor unit; a reversal and #370's `CLOSING` journal exempt,
  `LegConversionPolicy.boundsFxRoundingLine`), a reversal mirrors the conversion, a fact's rate
  joins the fingerprint without changing a rate-less digest, and the verification read and the
  header-versus-lines proof hold a foreign header to its own currency and admit any mix under a
  functional one. One transaction, `lock_timeout` 5 s; asserts its
  pre- and post-conditions in-file; not idempotent. **A test fixture that inserts a `gl_account`
  sets `currency_code`**, and a line takes its account's currency, or the insert fails.
- `V49__accounting_manual_journal_posting_date_index.sql` — **one partial index, no data, no
  table, no trigger** (#438): `idx_manual_journal_organisation_posting_date` on `manual_journal
  (organisation_id, posting_date) WHERE posting_date IS NOT NULL`, which backs the manual-journal
  list's `from`/`to` filter on `posting_date` (inclusive, either bound alone; a draft with no
  posting date is excluded once either is given; `to` before `from` is 422
  `accounting.report_range_invalid`). Built in-transaction under `SET LOCAL lock_timeout = '5s'`
  (a low-volume table, V45's precedent); asserts its pre- and post-conditions in-file (the
  index definition included). Not idempotent, on purpose (V43/V47's precedent): an index of that
  name already present fails the precondition.
- `V50__accounting_journal_line_count_constraint.sql` — **one column, one CHECK, a rebuilt key and
  the drop of `V13`'s trigger, no table, no grant** (#419, ADR 0052):
  `journal_line.entry_line_count` (`INTEGER NOT NULL`, no default, backfilled from the header's
  `line_count`), `chk_journal_line_number_within_count` (`line_number BETWEEN 1 AND
  entry_line_count`), and `uq_journal_entry_line_agreement` / `fk_journal_line_entry_agreement`
  rebuilt **with the same names** over seven columns, the header's `line_count` and the line's
  `entry_line_count` last. With `uq_journal_line_entry_number` a journal can never hold more lines
  than it declares: the next number fails the CHECK (`23514`), a repeated one the unique (`23505`),
  a line claiming a count of its own the key (`23503`), and the header's `line_count` cannot be
  updated under its lines (`23503`, the owner included), which closes `V13`'s limit (a) for every
  role. `V46` still holds the exact count and the sums at commit. `trg_journal_line_append_guard`
  and `fn_journal_line_append_guard` are **dropped**: a trigger that reads `journal_entry` takes a
  relation-level `SIREAD` lock over every tenant's headers under `SERIALIZABLE` (ADR 0052's
  evidence), and **after `V50` the repository has exactly one trigger, `V46`'s**; a new ledger rule
  is a key or a CHECK first (ADR 0024's condition one). The engine's line insert sets the column
  from the header's count (`NewJournalLine.entryLineCount`); **a test fixture that inserts a
  `journal_line` sets `entry_line_count`** (`JournalSchemaFixture.insertJournalLine` reads the
  header's unless told otherwise), or the insert fails the key. No grant: `INSERT` on `journal_line`
  covers the column. The journal-number allocator's `UPDATE reference_sequence` is **left to the
  optimiser** (owner decision, ADR 0052): while the table is a few pages it is seq-scanned, which is
  a relation-level lock, so two tenants posting at once can still conflict until the table grows; no
  planner override. Backfills and rebuilds under `ACCESS EXCLUSIVE` with `lock_timeout` 5 s
  (V40/V48's precedent, for a small ledger); refuses, naming the first `journal_line`, a ledger
  holding a line numbered above its header's count; asserts its pre- and post-conditions in-file;
  not idempotent.
- `V51__accounting_daily_balance_account_currency.sql` — **columns, constraints and a backfill, no
  table, no grant, no trigger** (#443, ADR 0053): `gl_account_daily_balance` keeps
  `currency_code` as the functional currency and gains `account_currency_code`,
  `opening_signed_account_currency`, `debit_account_currency` and `credit_account_currency` (all
  `NOT NULL`) and the generated `movement_signed_account_currency` and
  `closing_signed_account_currency`, so a foreign-currency
  account's balance is kept in its own currency. A functional account stores them too, equal to its
  functional figures, which `chk_gl_account_daily_balance_same_currency_identity` pins (so a test
  cannot corrupt only the functional columns of a functional account's row: corrupt both).
  `fk_gl_account_daily_balance_account_currency` **replaces** `fk_gl_account_daily_balance_account`
  over `V48`'s `uq_gl_account_currency_key`, and four CHECKs (`..._account_currency`, `..._debit`,
  `..._credit`, `..._movement`) mirror the functional ones. The build copies a functional account's
  sums (so its index-only plan stays) and sums `amount` only for a foreign account (a heap fetch per
  line, bounded by the account: `AccountingQueryPlanTests`); the rebuild, the drift proof and the
  opening-chain proof read both sets, and the sweep proves every live foreign account's projection
  as its own step with its own counts and window (`ControlAccountScheduledProof.proveProjection`,
  `finaxis.accounting.proof-sweep.max-foreign-accounts-per-run`). The migration **refuses**, naming
  account, branch and date, a foreign account's row that disagrees with the journal on
  `line_count`, the functional sums or the functional opening, and a foreign journal day behind a
  later projected row that has no row of its own (the remedy is the operator rebuild of that
  account), and a ledger whose projection is not in the base currency. Not idempotent, one
  transaction, `lock_timeout` 5 s. A rolling deploy's old instance fails its build with `23502`
  (accepted). The reads followed with no migration (ADR 0053, Accepted): the account ledger, trial
  balance (and its CSV), balance sheet and `GET /api/v1/accounting/gl-accounts/{id}/balance` show
  an account's own-currency figure beside the functional one (`account_currency_*`, always
  present, equal to the functional figure for a functional account; totals stay functional), the
  ledger cursor is `v2`, and the income statement and roll-up are unchanged.
- `V53__accounting_exchange_rates_and_tolerance.sql` — **two tables and five permissions, no data
  beyond the seed, no trigger** (#444, ADR 0054; `V52` is #446's control-account rekey):
  `exchange_rate` (a reference rate for a foreign currency, a `DAILY` or `CLOSING` type and a date,
  functional units per one unit, `NUMERIC(20, 10)`) and `exchange_rate_tolerance` (the approved band
  in basis points and the oldest rate age in days, per currency or `NULL` for the tenant default),
  each a request a second person approves or rejects and only the proposer withdraws (`PENDING`,
  `APPROVED`, `REJECTED`, `WITHDRAWN`, then `SUPERSEDED` for a rate and `RETIRED` for a tolerance).
  CHECKs carry the second-actor, withdrawal and reason rules; partial unique indexes allow one
  `PENDING` and one `APPROVED` row per key. The application role holds `SELECT, INSERT` and a
  column-level `UPDATE` on the decision (and retirement) columns, listed in
  `NarrowedTablePrivileges`. Seeds `exchange_rate.view`/`.propose`/`.approve` and
  `exchange_rate_tolerance.propose`/`.approve` (ids `…029`-`…033`, the accounting block is now
  `…01`-`…33`; 93 codes, 92 `ACTIVE`) with kind, scope and view requirements; the administrators
  get all five (V23's rule), `ACCOUNTING_OPERATOR` the rate view and propose,
  `ACCOUNTING_APPROVER` the rate view and approve, **no non-admin bundle a tolerance code**.
  `ExchangeRateService` and `ExchangeRateToleranceService` (package `accounting.application.rates`,
  stores `JooqExchangeRateStore` and `JooqExchangeRateToleranceStore`) run the lifecycle: a batch of
  at most 100 rates is proposed all or none; approving a rate supersedes the one in force and
  approving a tolerance retires the one in force, which its own approver may not replace
  (`accounting.exchange_rate_tolerance_retirer_is_approver`); every lock is the row's `FOR UPDATE`.
  Their audit rows add the fact keys `currencyCode`, `rateType` and `rateDate` and hold no rate,
  band or reason. **Routes exist** (`ExchangeRateController`, `ExchangeRateToleranceController`:
  `/api/v1/accounting/exchange-rates` and `/exchange-rate-tolerances`, propose, approve, reject,
  withdraw, retire (tolerance only), paginated list and detail, each mutation a `SERIALIZABLE`
  idempotent route and each read a `@GatedRead` service method; ADR 0054 decision 8), as do the
  engine check and the `ExchangeRateReference` read port (decisions 4-7). A rate is not a
  balance-bearing write, so the atomicity fixture does not apply. `CREATE TABLE` without
  `IF NOT EXISTS`, on purpose (`V43`'s precedent); asserts its pre- and post-conditions in-file.

- `V54__accounting_fx_revaluation_schema.sql` — **one column, three relaxed or widened CHECKs, two
  evidence tables and two permissions, no trigger** (#445, ADR 0055, Accepted in part,
  decision 9 open; `docs/database/accounting-erd.md` "#445: period-end revaluation"): `gl_account.is_monetary`
  (`BOOLEAN NOT NULL`, no default, backfilled `account_class IN ('ASSET', 'LIABILITY')`, which is a
  guess the operator reviews with `docs/operations/sql/fx-revaluation-monetary-flag-review.sql`;
  `chk_gl_account_monetary_class` holds it `false` for equity, income and expense), shown on the
  chart API as `is_monetary` and correctable on an `ACTIVE` account until a `fx_revaluation_line`
  references it (409 `accounting.gl_account_monetary_flag_fixed`). The `FX_REVALUATION` designation
  joins `FX_ROUNDING` in `chk_gl_account_designation` with its own shape CHECK (an income or
  expense, postable, not control, **not** `manual_posting_allowed`; functional by the chart
  service); only a `REVALUATION` journal and a `REVERSAL` may post to it
  (`GlAccountPostingPolicy.requireAdmitsEntryType`, 422
  `accounting.fx_revaluation_account_restricted`, also refusing a posting rule that names it at
  create, amend, submit and approve), and it is never deactivated (409
  `accounting.fx_revaluation_account_in_use`). `chk_journal_line_amount` admits `amount = 0` for a
  foreign line (added `NOT VALID`, validated); the engine admits one only for a `REVALUATION`
  journal and the reversal of one (`LegConversion.REVALUATION`, `settleRevaluationReversal`; the
  declared rate and a positive functional amount are required, no FX-rounding bound, no
  reference-rate check), and `chk_journal_entry_type` admits `REVALUATION`
  (`JournalEntryType.REVALUATION`; source-module CHECKs are patterns and need no widening).
  **`V51`'s own-currency movement CHECK is relaxed** to `... OR account_currency_code <>
  currency_code` so a day holding only a zero-amount line projects (a functional account's row still
  cannot). `fx_revaluation_run` and `fx_revaluation_line` are the run's evidence (amounts live in
  the aggregates, never `audit_event`), **`SELECT, INSERT` only** for the application role and in
  `NarrowedTablePrivileges`. `fx_revaluation.view` (`LOW`, `…034`) and `fx_revaluation.run`
  (`MUTATION`, **`MEDIUM`**, `…035`, requires `fx_revaluation.view`, `gl_account.view` and
  `journal.view`) go to the administrators (V23's rule) and the seeded `ACCOUNTING_APPROVER`, no
  other bundle; `MEDIUM` because `HighRiskOperationAuditCoverageTests` failed a `HIGH` code with no
  audit call site (the run service has one now; raising it is a forward migration and an owner
  decision). The catalogue is now 95 codes, 94 `ACTIVE`; the accounting block `…01`-`…35`. **The run,
  its readiness check and its routes are built** with no further migration (ADR 0055): see "Period-end
  FX revaluation" under "Fiscal calendar and period close". A test fixture that inserts a
  `gl_account` sets `is_monetary`. One transaction, `lock_timeout` 5 s (its `NOT VALID` steps do not
  shorten the lock inside it); asserts its pre- and post-conditions in-file; not idempotent.

- `V55__accounting_posting_rule_rounding_leg.sql` — **one column, one CHECK, one partial unique
  index and two nullable columns, no table, no grant, no permission, no trigger** (#447, ADR 0057,
  Accepted): `posting_rule_leg.is_rounding` (`BOOLEAN NOT NULL`, backfilled `FALSE`),
  `amount_source` and `direction` now nullable, `chk_posting_rule_leg_rounding_shape` (a rounding
  leg has no fact, no side, no residual flag and the whole share; an ordinary leg is what it was)
  and `uq_posting_rule_leg_rounding` (at most one per version). A rounding leg
  (`PostingRuleLeg.isRounding`; **every reader of a leg treats a null fact and a null side as one**)
  is the one line `PostingRulePolicy.allocate` derives: after every other leg converts, the
  functional difference between the sides, on the side that restores balance, **no line at all when
  it is zero** (and none while a foreign leg declares no rate: that is refused where the legs
  settle), in the functional currency, on the tenant's `FX_ROUNDING` account, which the rule service
  requires at submission and approval (`accounting.posting_rule_legs_invalid` otherwise). It is
  **not** a plug: the engine's existing FX-rounding bound (`LegConversionPolicy.requireFxRoundingLine`,
  `accounting.fx_rounding_line_invalid`) judges every posting and dry run, so a gap of half a minor
  unit or more, which is a real difference, is refused. A margin is a fact the product supplies, never
  a derived leg (ADR 0057 decision 4). The same change adds the submission and approval check
  `accounting.posting_rule_fact_currency_conflict` (422,
  `ExchangeRulePolicy.requireExchangeShape`): the legs of one fact must sit on accounts of
  one currency, though a version may span several (an exchange). The leg response carries
  `is_rounding` and a null `side`/`amount_source`, and the request DTO declares a rounding leg as
  `"rounding": true` with an `account_id` only (a side, fact, share or residual flag with it, or a
  second rounding leg, is a 422 `accounting.posting_rule_legs_invalid`; the account is checked at
  submission and approval). The worked exchange rule is in
  `docs/architecture/accounting-foundation.md`; the rounding line is exempt from ADR 0054's
  reference check (it is functional) and is never hashed, so a retry replays. `JournalEntryType`
  is unchanged. One transaction, `lock_timeout` 5 s, asserts its pre- and post-conditions in-file, not
  idempotent. No new table, so `ApplicationRolePrivilegesTests` is unaffected.

- `V56__accounting_balance_watch.sql` — **one column, two CHECKs, one table and two permissions, no
  trigger** (#449): `gl_account.balance_watch` (`SUSPENSE` or `CLEARING`, nullable; a **tag**, not
  a `V48` designation, which allows one live account per tenant), limited by
  `chk_gl_account_balance_watch_shape` to a postable, non-control `ASSET` or `LIABILITY`) and
  `balance_watch_threshold`, a maker-checker request (as `V53`'s tolerance: `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`,
  `SUPERSEDED`; approving a successor supersedes the one in force; no retire) for the amount, in
  the functional currency, above which a tagged account's tenant-wide balance is counted by the
  sweep's step 11 (`BalanceWatchSweep`, strictly greater, per kind; no approved threshold, no
  measure). `SELECT, INSERT` and a column-level `UPDATE` on the decision columns for the
  application role (`NarrowedTablePrivileges`). Seeds `balance_watch_threshold.propose` and
  `.approve` (`MUTATION`, `MEDIUM`, requiring `gl_account.view`, ids `…036`, `…037`; the accounting
  block is now `…01`-`…37`; 97 codes, 96 `ACTIVE`) for the administrators only (V23's rule),
  and no non-admin bundle. Thresholds are tenant data, not application properties. Asserts its
  pre- and post-conditions in-file; one transaction, `lock_timeout` 5 s; not idempotent.
- `V57__accounting_realised_fx_at_settlement.sql` — **columns, constraints and backfills, no table,
  no grant, no permission, no trigger** (#489, ADR 0058, Accepted with every recommended option;
  `V56` is #452's balance-watch migration): the `FX_REALISED` designation joins `chk_gl_account_
  designation` with `chk_gl_account_designation_fx_realised` (income or expense, postable, not
  control, not `manual_posting_allowed`; functional by the chart service), shown beside the other
  two (one live holder per tenant); only the engine's derived line and a `REVERSAL` post to it
  (`GlAccountPostingPolicy.requireAdmitsEntryType`, 422 `accounting.fx_realised_account_restricted`;
  never deactivated, 409 `accounting.fx_realised_account_in_use`).
  `journal_line.market_functional_amount` (`NUMERIC(23, 6)`, null; `chk_journal_line_market_amount`,
  foreign and positive and within half a unit of `amount x exchange_rate`) keeps the market value
  `M` of a restated line, whose `functional_amount` is the carried value `C`; and
  `manual_journal_line.settles_at_carrying` / `posting_rule_leg.settles_at_carrying` (`BOOLEAN NOT
  NULL`, backfilled `FALSE`; `chk_posting_rule_leg_settles_not_rounding`). A flagged line is a
  reduction of a foreign monetary balance within its account and branch scope, never above it
  (`accounting.settlement_not_reducing`), alone for its account in the journal
  (`accounting.settlement_lines_not_combined`), with a carried value that does not round to zero
  (`accounting.settlement_carrying_value_zero`) and a live `FX_REALISED` account
  (`accounting.fx_realised_account_missing`). `SettlementCarrying` restates it inside the SETTLE
  stage from `CarryingBalanceReader` (series-keyed checkpoint plus delta as of the posting date, in
  the posting transaction, the `FX_REALISED` account joining the ascending-id lock set) and writes
  one realised line `|M - C|`; a reversal mirrors `C` and the line with no market amount. The rule
  leg's and the manual line's flags stay out of the fingerprint. The proof is
  `docs/operations/sql/journal-realised-fx.sql`, which the sweep runs; ADR 0058 decision 10's #119
  measurement is open. One transaction, `lock_timeout` 5 s, asserts its pre- and post-conditions
  in-file, not idempotent. **A test fixture that inserts a `gl_account` designated `FX_REALISED`
  follows `V54`'s shape; one that inserts a `journal_line` may set `marketFunctionalAmount`.**

- `V58__accounting_year_end_close.sql` — **two widened CHECKs and one shape CHECK, no table, no
  grant, no permission, no trigger** (#370, ADR 0049 as refreshed by ADR 0059, Accepted with the
  recommended options; non-transactional, `V58__….sql.conf` with `executeInTransaction=false`, the
  `V25` convention, because `journal_entry` is hot): `chk_gl_account_designation` admits
  `RETAINED_EARNINGS` beside `FX_ROUNDING`, `FX_REVALUATION` and `FX_REALISED`, with
  `chk_gl_account_designation_retained_earnings` (`EQUITY`, postable, not contra, not control; one
  live holder per tenant by `V48`'s `uq_gl_account_designation`; functional currency is the chart
  service's rule; it is never deactivated, 409 `accounting.retained_earnings_account_in_use`), and
  `chk_journal_entry_type` admits `CLOSING` (added `NOT VALID`, then `VALIDATE`d after a commit under
  `SHARE UPDATE EXCLUSIVE`). The ADR's `chk_journal_entry_closing_source` is **not built**
  (`journal_entry` has no `source_module`): `PostingEngine.requireClosingFromAccounting` refuses a
  `CLOSING` request from any module but `accounting`, and `YearEndCloseRuleTests` keeps
  `YearEndCloseService` to one caller. A `CLOSING` journal is never reversed
  (`accounting.closing_journal_not_reversible`) and posts, like `REVALUATION`, without the backdate
  break-glass, the session-branch match or branch postability (`postsOnItsOwnAuthority`), with no
  FX-rounding bound or declared-rate check. See "Fiscal calendar and period close". Asserts its pre-
  and post-conditions in-file. **A test fixture that designates `RETAINED_EARNINGS` follows that
  shape; one that closes a year's final period needs such an account and runs inside the
  accounting boundary (`PostingTransactionBoundary.execute`), as the close routes do.**
- `V59__regulatory_pack_schema.sql` — **four tables, one exclusion constraint, one partial unique
  index, grants, three permissions and no trigger** (#503, ADR 0060 D1, D2 as amended by Q10, D3,
  D13, Q1; the first `regulatory` migration). The four tables are global platform reference data
  with no `organisation_id` (D1): `regulatory_pack` (market, regulator and licence class, whose code
  the database checks against its parts), `regulatory_pack_version` (an effective-dated version with
  W1's six states, its version number unique per pack), `regulatory_parameter` (the cited values per
  `parameter_revision`) and `regulatory_pack_version_transition_log` (the FSM log the shared
  executor writes, from #509). `ex_regulatory_pack_version_no_overlap` keeps approved and superseded
  versions of one pack off each other's dates (an inclusive daterange, `extensions.gist_uuid_ops`),
  and `uq_regulatory_pack_version_open` allows one version in preparation per pack. Grants, after a
  `REVOKE ALL` from the application role: the pack `SELECT` and an `UPDATE` of its status columns
  only (no `INSERT`, no `DELETE`: packs are seeded by migration, #511); the version `SELECT, INSERT`
  and an `UPDATE` of its lifecycle columns only, never its identity, dates or proposer; the
  parameter and the log `SELECT, INSERT`. `NarrowedTablePrivileges` and
  `ApplicationRolePrivilegesTests` hold the four. One transaction, `lock_timeout` 5 s, asserts its
  pre- and post-conditions in-file, not idempotent, no trigger (ADR 0024 does not apply). **A test
  fixture that inserts a `regulatory_pack` does it as the owner**
  (`IsolatedPostgresDatabase.ownerDsl`): the application role has no `INSERT` on it. It also seeds
  three permissions in the E0 block `42000000-…`: `regulatory_pack.view` (`VIEW`, `LOW`, `…001`),
  `regulatory_pack.propose` and `regulatory_pack.approve` (`MUTATION`, `HIGH`, `…002`, `…003`, each
  requiring `regulatory_pack.view`), all `PLATFORM` scope, module `regulatory`, held by
  `PLATFORM_SUPER_ADMIN` only; the catalogue was then 100 codes, 99 `ACTIVE`. The two HIGH
  codes were in `HighRiskOperationAuditCoverageTests`' `pendingEnforcement` (ceiling 2) until #509,
  which audited them and lowered the ceiling to 0.
- `V60__configuration_change_log.sql` — **one table and one permission, no trigger** (#504,
  ADR 0060 D9, W4): `configuration_change`, one row per changed column of a configuration write
  with its old and new values as `JSONB` (SQL `NULL` means no side, JSON `null` a `NULL` value),
  `ADD`/`MODIFY`/`DELETE`, the actor, an approver, the request id and `value_masked`. It is written
  only through `ConfigurationChangeRecorder`, in the transaction of the write it records; the
  application role holds **`SELECT, INSERT` only** (`NarrowedTablePrivileges`), and there is no
  retention path. A global write records under the `PLATFORM` organisation (Q4). One transaction,
  `lock_timeout` 5 s; not idempotent. The permission `config_change.view` (`VIEW`, `MEDIUM`,
  `…004`, module `audit`) goes to the administrators only (V23's rule); the catalogue was then 101
  codes, 100 `ACTIVE`, and the E0 block is `…001`-`…004`.
- `V61__tenant_data_keys.sql` — **one table and two permissions, no trigger** (#505, ADR 0060
  D11/W6/Q9):
  `tenant_data_key`, one data-encryption key per tenant per version, stored **only wrapped** by the
  deployment key-encryption key (`kek_reference`), `ACTIVE`/`DECRYPT_ONLY`/`DESTROYED`.
  `wrapped_key` is `NULL` exactly when destroyed (`chk_tenant_data_key_material`), lifecycle dates
  are held by `chk_tenant_data_key_dates`, and one `ACTIVE` version per tenant is
  `uq_tenant_data_key_active`. The application role holds `SELECT, INSERT` and a column-level
  `UPDATE` on `status`, `wrapped_key`, `kek_reference`, `retired_at`, `destroyed_at`, `updated_at`,
  `updated_by` and `row_version` (Q9, wider than the epic's status-only grant;
  `NarrowedTablePrivileges`), and no `DELETE`: a destroyed version stays as evidence. One
  transaction, `lock_timeout` 5 s; not idempotent. The permissions `tenant_data_key.view` (`VIEW`,
  `LOW`, `…005`) and `tenant_data_key.rotate` (`MUTATION`, `CRITICAL`, requires the view, `…006`),
  both `PLATFORM` scope and module `regulatory`, go to `PLATFORM_SUPER_ADMIN` only; the catalogue
  was then 103 codes, 102 `ACTIVE`, and the E0 block was `…001`-`…006`.
- `V62__business_calendar.sql` — **two tables, four permissions, no trigger** (#507, ADR 0060 D13,
  Q7, Q8): `market_public_holiday` (platform-owned, global; `ACTIVE` or `CANCELLED`, never deleted,
  with the `source_citation` that makes the day a holiday) and `business_calendar_closure` (a tenant
  or one branch closed on a date: proposed by one person, approved, rejected or withdrawn in `V53`'s
  shape, and cancelled by a second person before its date once approved). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on `market_public_holiday` (`status`, `name`,
  `updated_at`, `updated_by`, `row_version`) and on `business_calendar_closure` (its decision and
  cancellation columns, `updated_at`, `updated_by`, `row_version`), and no `DELETE`
  (`NarrowedTablePrivileges`). The permissions `market_holiday.manage` (`MUTATION`, `PLATFORM`,
  `MEDIUM`, requires the view, `…007`), `business_calendar.view` (`VIEW`, `TENANT`, `LOW`, `…008`),
  `business_calendar.propose` and `business_calendar.approve` (`MUTATION`, `TENANT`, `MEDIUM`,
  requiring the view, `…009` and `…010`) go to `PLATFORM_SUPER_ADMIN` (all four) and to every seeded
  `TENANT_ADMIN` and the bootstrap `local-admin` (the three tenant codes) only; no non-admin bundle
  holds one. The catalogue was then 107 codes, 106 `ACTIVE`, and the E0 block `…001`-`…010`. The
  port's market and weekend are the tenant's bound pack's: `RegulatoryCalendarProfileSource` reads
  the tenant's facts (`JooqCalendarTenantFacts`) and, once a binding is in force on the business
  date, the market from the binding and `weekend_days` from `RegulatoryPolicy`. Saturday and Sunday
  with the organisation's country are the stand-in only for an undated or unbound tenant, and for a
  version that omits `weekend_days` (every version 1, before 2027-01-01); any other policy refusal
  fails the calendar closed. The business date is not moved by it. One transaction under
  `lock_timeout` 5 s; not idempotent except its permission section (`ON CONFLICT DO NOTHING`). The
  `BusinessCalendar` port has no web caller, and `lifecycle` already depends on `accounting`, so
  `accounting` can never use it. Calendar dates are bounded to years 1 to 9999 (a query 400
  `invalid_parameter`, a body 422 `lifecycle.business_calendar_date_out_of_range`). The first
  outside consumer must expose `BusinessCalendarErrors.NO_BUSINESS_DAY` through the API package or a
  named interface, and a route that passes client dates to the port must bound the year first.
- `V63__authority_limits.sql` — **one table and three permissions, no trigger** (#508, ADR 0060
  D10, W5, Q11, Q12): `authority_limit`, the largest amount a `ROLE` or a `USER` may approve
  (`JOURNAL_APPROVE`) or reverse (`JOURNAL_REVERSE`) in the tenant's functional currency,
  proposed by one person and decided by another in `V53`'s shape. A change is a successor, never
  an update: `ex_authority_limit_no_overlap` (a `btree_gist` exclusion over the operator classes in
  schema `extensions`, `V6`) admits one approved window per subject, class and currency. The
  application role holds **`SELECT, INSERT` and a column-level `UPDATE` on eight columns**
  (`status`, `effective_to`, `decided_by`, `decided_at`, `decision_reason`, `updated_at`,
  `updated_by`, `row_version`), no `DELETE`, listed in `NarrowedTablePrivileges`. The permissions
  `authority_limit.view` (`VIEW`, `LOW`, `…011`), `authority_limit.propose` and
  `authority_limit.approve` (`MUTATION`, `HIGH`, each requiring the view, `…012` and `…013`), all
  `TENANT` scope and module `iam`, go to `PLATFORM_SUPER_ADMIN`, every seeded `TENANT_ADMIN` and the
  bootstrap `local-admin` only: **not `ACCOUNTING_APPROVER`**, which may approve journals but not
  set the limits that govern them (Q12). The catalogue is now 110 codes, 109 `ACTIVE`, and the E0
  block is `…001`-`…013`. The resolution (`AuthorityLimitRule`) is Q11's: a `USER` limit replaces
  every `ROLE` limit, otherwise the **highest** `ROLE` limit held at the act's scope governs, and
  with no limit in force the answer is `NONE_CONFIGURED` and the act proceeds. A refusal is
  `accounting.authority_limit_exceeded` (403), recorded as a `DENIED` `journal.approve` or
  `journal.reverse` row whose `operationClass` fact names the class and never the amount, the limit
  or the currency. Part 1 (the table) is not re-runnable; part 2 (the permissions) is idempotent.
  One transaction, `lock_timeout` 5 s; asserts its pre- and post-conditions in-file.
- `V64__regulatory_seed_packs_v1.sql` — **data only: no table, grant, permission or trigger**
  (#511, ADR 0060 D2 as amended by Q10, Q1, Q15). It seeds the four packs `TZ-TCDC-TIER3A`,
  `TZ-TCDC-TIER3B`, `KE-SASRA-DT` and `KE-SASRA-NWDT`, each with one `APPROVED` version 1 from
  `2026-01-01`, `parameter_revision` 1, the `content_digest` that `PackVersionDigest.of` gives,
  and 36 parameter rows in all (11, 11, 4 and 10). Each version has its `PROPOSE`, `SUBMIT` and
  `APPROVE` log rows in #509's shape, and the approval's `ADD` change rows under `PLATFORM`
  (`actor_type` `MIGRATION`). The actors are the sentinels `00000000-0000-0000-0511-000000000001`
  (author) and `…0511-000000000002` (approver) of Q1, never a user, and the service never writes
  them. Only `VERIFIED` values (GN 675 of 2019 and LN 82 of 2020, as made) and W7's languages are
  seeded. `market_currency` and `market_timezone` are cited to ISO 4217 and the IANA database,
  which the owner accepted as verification (ADR 0060 Q15, amended 2026-12-23); Q15 otherwise
  leaves out every `GAP` and `UNVERIFIED`
  key: so `KE-SASRA-DT` holds the languages, currency and time zone only (LN 95 is unread), and
  its prudential accessors refuse `regulatory.parameter_missing`. **The owner signed
  the values off on 2026-12-23** (ADR 0060 Q15). The values are `RegulatoryPackSeedV1` (test code),
  pinned to the rows, the digests and the ERD's "As built (#511)" lists by three tests. A
  re-run is refused before any write (a precondition names the pack, or a bound tenant's binding
  row).
  **Merge order is a preference:** `V64` refuses to run only once `organisation_regulatory_binding`
  holds a row, and #512 creates that table empty; merge `V64` first, so that no binding can exist
  before the packs. Follow-ups: #509 writes `effective_from` as ISO, not
  `dd-MM-yyyy` (#509); the seeded versions have no `content_digest` change row; and `row_version`
  is 0. A later version is proposed through the lifecycle, never by migration (D7). **A test never
  commits a change to a seeded row.**
- `V65__organisation_regulatory_binding.sql` — **one table, three permissions, no trigger** (#512,
  ADR 0060 D4, D8, W2, Q5, Q6; `docs/database/regulatory-erd.md`, "As built (#512)"). It creates
  `organisation_regulatory_binding`, one pack a tenant is bound to over an inclusive window of
  business dates (`status` `PENDING_APPROVAL`, `ACTIVE`, `ENDED`, `REJECTED` or `WITHDRAWN`). The
  exclusion constraint `ex_organisation_regulatory_binding_in_force` (`daterange(..., '[]')`, the
  `extensions.gist_uuid_ops` operator class from `V6`) keeps one binding in force per date; the
  partial unique index `uq_organisation_regulatory_binding_pending` allows one pending row per
  tenant. The application role holds `SELECT, INSERT` and a column-level `UPDATE` on the lifecycle
  and decision columns; the tenant, the pack and the requester are never rewritten, and nothing is
  deleted. It seeds `regulatory_policy.view` (`TENANT`, `LOW`, `…014`), `regulatory_binding.request`
  and `regulatory_binding.approve` (`PLATFORM`, `HIGH`, `…015`, `…016`, each requiring
  `regulatory_pack.view`), and grants all three to `PLATFORM_SUPER_ADMIN`, and the view to every
  seeded `TENANT_ADMIN` and the bootstrap `local-admin` (V23's rule; the binding codes stay with the
  platform super administrator, ADR 0060 Q12). The catalogue is 113 codes, 112 `ACTIVE`; the E0
  block `…001`-`…016` is fully allocated. **It binds no tenant (ADR 0060 Q6):** the bootstrap
  tenant `FINAXIS-LOCAL` is bound by `V67`, not here (ADR 0060 Q17). A test fixture that approves a
  tenant names a pack (`TestRegulatoryPacks.KENYA`, the seeded `KE-SASRA-NWDT`), because approval
  activates a binding. `V64`'s refusal to run once a binding row exists is tested against the shared
  test table, so its binding tests are rewritten, and fixture tenants bound to a seeded pack move
  that pack's current date in a shared test context (`PackVersionCurrentDate`).
- `V66__regulatory_seed_weekend_days_v2.sql` — **data only: no table, grant, permission or trigger**
  (readiness follow-up 3, ADR 0060 Q16). It seeds version 2 of the four packs, APPROVED from
  `2027-01-01` with no end, `parameter_revision` 1 and the `content_digest` of
  `RegulatoryPackSeedV2`, with version 1's parameters unchanged plus `weekend_days` `["SATURDAY",
  "SUNDAY"]` cited `ADR 0060 Q16`, and supersedes version 1 on `2026-12-31`. The log and change rows
  are #509's shape, under the sentinels `…0511-000000000001` and `…0511-000000000002`, and the file
  writes no `audit_event` row. **Fail-safe, all or nothing:** a damaged seed (a pack missing,
  version 1 not as `V64` left it, a weekend already on version 1) raises, but a pack that holds a
  version other than version 1, or a tenant bound to a seeded pack whose business date has reached
  `2027-01-01`, makes the whole migration **skip** with a `WARNING` and writes nothing (the
  transaction-local `finaxis.v66_skip`); the calendar then keeps its Saturday-Sunday stand-in until
  `weekend_days` is proposed through the platform routes
  (`docs/operations/regulatory-weekend-seed.md`). Pre- and post-conditions are asserted in-file, and
  every block after the skip returns at once.
- `V67__bind_bootstrap_tenant_to_nwdt.sql` — **data only: no table, grant, permission or trigger**
  (readiness follow-up 4, ADR 0060 Q17). It binds the bootstrap tenant `FINAXIS-LOCAL` (organisation
  `22222222-2222-2222-2222-222222222222`, seeded by `V3`) to `KE-SASRA-NWDT` from its business date,
  `2026-07-04`, as one `ACTIVE` binding with the change rows the binding service writes for an
  initial binding, requested and approved by the `…0511` sentinels. It is the one binding Q6 allows
  the data to make, and it runs in any database where `V3` created the tenant. Idempotent: a second
  run finds the tenant bound and writes nothing. A `PENDING_APPROVAL` initial request left by an
  earlier smoke run is rejected first.
- `V68__regulatory_pack_version_lifecycle_functions.sql` — **one schema, two `SECURITY DEFINER`
  functions and grants, no table, no data, no trigger** (readiness follow-up 11, ADR 0060 Q18).
  Schema `regulatory_lifecycle` (not `public`, so jOOQ generates nothing for it) holds
  `prepare_pack_version` (the preparation acts: amend, submit, withdraw, return, reject) and
  `approve_pack_version` (approval and the supersession of the open predecessor, in one call). Both
  pin `search_path = pg_catalog, public, pg_temp` and write the row only; the services keep the
  transition log, the audit row and the change rows. The application role loses `UPDATE` on the nine
  lifecycle columns of `regulatory_pack_version` and keeps column `UPDATE` only on `updated_at`,
  `updated_by` and `row_version` (the row locks), plus `SELECT, INSERT` (the insert is unchanged;
  task 11.6 is not built). ADR 0024 governs triggers and does not forbid a definer function. **A new
  rule: a lifecycle write goes only through `regulatory_lifecycle.*`**; a test that re-points a
  version does it as the owner through `PolicyTamper` and restores the row in `@AfterEach`.
- `V71__accounting_opening_balances.sql` — **three tables, four permissions, the `OPENING` entry
  type, no trigger** (#520, ADR 0061 D4, D5, W3, B4, B6; `docs/database/accounting-erd.md`,
  "opening_balance_batch" and "opening_balance_line"): `opening_balance_batch` (one open batch per
  tenant; `DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED`, `REVERSED`, with the maker, checker and
  reverser rules as CHECKs), `opening_balance_line` (one line per account and branch, in the
  account's currency through `uq_gl_account_currency_key`) and the batch's append-only transition
  log. The application role updates the batch's mutable columns only (never its organisation,
  identifier or creator) and deletes a draft's lines. The permissions `opening_balance.approve`
  (`…042`), `.prepare` (`…043`), `.reverse` (`…044`) and `.view` (`…045`); `.reverse` is
  break-glass, held by the administrators only. `journal_entry.entry_type` admits `OPENING` (rebuilt
  `NOT VALID`, then `VALIDATE`). An opening takes no amount limit (ADR 0061 B4).
- `V69__accounting_account_mapping_sets.sql` — **three tables, one column pair, two CHECKs and three
  permissions, no trigger** (#518, ADR 0061 D2, A6, B3, R1–R8; `docs/database/accounting-erd.md`,
  "E1 (ADR 0061)"): `gl_account_mapping_set` (a named set, `DRAFT` to `APPROVED` to `RETIRED`,
  maker-checker, immutable once approved), its transition log, and `gl_account_mapping` (one account
  per `AccountRole` name, written only while its set is a draft). `posting_rule_leg` gains
  `account_role`, `gl_account_id` loses its `NOT NULL`, and `chk_posting_rule_leg_resolution` admits
  `ROLE` beside `FIXED_ACCOUNT`; `posting_request` gains `gl_account_mapping_set_id`, which the
  claim writes. The application role holds column-level `UPDATE` on the set's name, description
  and lifecycle columns only, and `DELETE` on mappings only. The permissions `account_mapping.view` (`VIEW`, `LOW`, `…038`),
  `account_mapping.propose` and `account_mapping.approve` (`MUTATION`, `…039`, `…040`, each
  requiring the view and `gl_account.view`) go to the administrators, `ACCOUNTING_OPERATOR` (view,
  propose) and `ACCOUNTING_APPROVER` (view, approve). The catalogue is 116 codes, 115 `ACTIVE`; the
  accounting block is `…01`-`…40`. One transaction, `lock_timeout` 5 s; asserts its pre- and
  post-conditions in-file; not idempotent.

- `V70__accounting_inter_branch_journals.sql` — **one designation, one permission, one key
  swapped, no table, no trigger** (#519, ADR 0061 D3, A1, B1, B2; non-transactional,
  `V70__….sql.conf` with `executeInTransaction=false`, because the key is built `CONCURRENTLY` on
  the hot `journal_entry`): `chk_gl_account_designation` admits `INTER_BRANCH` with its shape CHECK
  (a postable, unwatched, non-monetary, non-manual ASSET or LIABILITY, not control or contra), and
  `uq_journal_entry_posting_request` (`V7`) is replaced by `uq_journal_entry_posting_request_branch`
  over `(organisation_id, posting_request_id, branch_key)`, so one posting request writes one
  journal per branch. The permission `journal.post_inter_branch` (`MUTATION`,
  `MEDIUM`, `…041`, requires
  `journal.view`) goes to the administrators only (V23's rule). The invalid-index guard and the
  operator step are as in `V25`. No application-role grant changes. The catalogue is 117 codes,
  116 `ACTIVE`, 87 mutations and 94 `TENANT`-scope codes (`PermissionCatalogueMetadataTests`); the
  accounting block is `…01`-`…41`.

- `V72__accounting_reporting_lines_and_classification.sql` — **two tables, grants, no data, no
  permission, no trigger** (#521, ADR 0061 D6, D7, B6). `reporting_line` is global reference data
  keyed to a `regulatory_pack`, `effective_from`/`effective_to` dated, with an exclusion constraint
  on overlapping windows of one code; the application role may only `SELECT` it (lines are seeded
  by migration, #525). `gl_account_classification` holds one current row per account, scheme and
  return form (`CASH_FLOW`, `EQUITY_COMPONENT`, `RETURN_LINE`), with `SELECT, INSERT, DELETE` and a
  column-level `UPDATE` (`NarrowedTablePrivileges`). A pack names the schemes it requires with
  `required_classification_schemes`; a submission or approval then refuses an account that lacks
  one. Which classes a scheme takes is `ClassificationScheme.appliesTo`, not SQL. The routes are
  under `/accounting/gl-accounts/{id}/classifications` and `/accounting/classifications`, and use
  `gl_account.view` and `gl_account.update`. See `docs/architecture/accounting-foundation.md`
  ("Reporting lines and classification"). **An account follows a replaced line**: a
  classification is resolved at read time to the same-code row in force, so a migration that
  changes or merges line codes repoints the classifications itself.
- `V73__accounting_chart_templates.sql` — **four tables and two permissions, no data, no trigger**
  (#523, ADR 0061 D8, B8; `docs/database/accounting-erd.md`, "As built (V73)"). `chart_template`
  and `chart_template_account` are global reference data keyed to a `regulatory_pack` (seeded by
  migration; the application role may only `SELECT` them; `V75` seeds them).
  `chart_template_adoption` is a tenant's maker-checker request (`PENDING_APPROVAL`, `APPROVED`,
  `REJECTED`, `WITHDRAWN`; one pending or approved per tenant), with its append-only transition
  log; the application role holds `SELECT, INSERT` and a column-level `UPDATE` on the lifecycle
  columns and `account_count` (`NarrowedTablePrivileges`). Seeds `chart_template.adopt`
  (`MEDIUM`, `…046`) and `chart_template.approve` (`HIGH`, `…047`), each requiring
  `gl_account.view`, for the administrators, `ACCOUNTING_OPERATOR` (adopt) and
  `ACCOUNTING_APPROVER` (approve). The catalogue is 123 codes, 122 `ACTIVE`; the accounting block
  is `…01`-`…47`. One transaction, `lock_timeout` 5 s; asserts its pre- and post-conditions
  in-file; not idempotent except its permission section. **The approval creates the accounts
  through `createForAdoption`, `submitForAdoption` and `approveForAdoption`, which check no
  permission: only `ChartTemplateAdoptionService` calls them** (`ChartTemplateAdoptionRuleTests`).
- `V74__accounting_surplus_appropriation.sql` — **three tables, three permissions, one
  designation, the `APPROPRIATION` entry type, no data, no trigger** (#524, ADR 0061 D11, W5, B7;
  `docs/database/accounting-erd.md`, "As built (V74)"; `docs/operations/surplus-appropriation.md`).
  `surplus_appropriation` (`DRAFT`, `PENDING_APPROVAL`, `POSTED`, `CANCELLED`, `REVERSED`; one
  `POSTED` per tenant and year end; maker, checker and reverser rules as CHECKs),
  `surplus_appropriation_line` (at most one `STATUTORY_RESERVE`) and the append-only transition
  log. The application role updates the header's mutable columns only and deletes a draft's lines
  (`NarrowedTablePrivileges`). `chk_gl_account_designation` admits `STATUTORY_RESERVE` (postable,
  non-contra, non-control, non-manual `EQUITY`), and `journal_entry.entry_type` admits
  `APPROPRIATION` (rebuilt `NOT VALID`, then `VALIDATE`). Retained earnings and the statutory
  reserve take no manual journal or rule posting. The permissions `appropriation.view`,
  `.prepare` and `.approve` (`…048`-`…050`) go to the administrators, `ACCOUNTING_OPERATOR` (view,
  prepare) and `ACCOUNTING_APPROVER` (view, approve). The catalogue is 126 codes, 125 `ACTIVE`,
  94 mutations and 103 `TENANT`-scope codes; the accounting block is `…01`-`…50`. **The minimum
  transfer is the pack's `reserve_transfer_min_of_surplus` read on the posting date; without the
  value the act is refused, and no code invents one.** One transaction, `lock_timeout` 5 s.
- `V75__accounting_seed_chart_templates.sql` — **data only: no table, grant, permission or
  trigger** (#525, ADR 0061 D7, D8; `docs/database/accounting-erd.md`, "As built (#525)"). It seeds
  20 reporting lines and one template, `SACCO-GENERIC` version 1, per seeded pack: 190 accounts for
  each Tanzanian pack, 154 for each Kenyan one. **The codes and the hierarchy are provisional**:
  the Tanzanian codes come from an unofficial reference copy of the TCDC reporting codes, what is
  marked "inferred" is ours, and the Kenyan codes are placeholders. A second run is refused by the
  pre-conditions. A test never changes a seeded row; `ChartTemplateSeedV1` (test code) holds the
  values and pins the rows and the ERD. **A migration that adds a pack seeds its lines, and one
  that ends a line leaves a replacement of the same code. One that changes or merges line codes
  also rewrites `chart_template_account.classifications` of the pack's templates**
  (`docs/operations/publish-classification-schemes.md` holds the recipe).
- `V76__member_register.sql` — **four tables, three permissions, no trigger** (#532, ADR 0062):
  `member` (one aggregate from application to exit; `member_number`, admitted and exited dates are
  set exactly for their states, unique per tenant; the home branch is the tenant's), `member_person`
  (keyed on `member_id`, no `id`), `member_address` and the append-only `member_transition_log`;
  `mandate_rule` is #541's and `erased_at` #542's. The application role holds `SELECT, INSERT,
  UPDATE` on the first three and `SELECT, INSERT` on the log (`NarrowedTablePrivileges`). Backfills
  a `SACCO_MEMBER` `reference_sequence` row for every organisation; new tenants get it with the
  default counters. `member.view` (`VIEW`, `LOW`, `43000000-…-001`), `member.capture` (`MEDIUM`,
  `…002`) and `member.approve` (`HIGH`, `…003`), `TENANT` scope, the mutations requiring the view,
  held by the administrators only (V23's rule). The catalogue is now 129 codes, 128 `ACTIVE`.
  Numbers: prefix, `<branch code>-` if included, zero-padded counter (tenant settings
  `member_number_prefix`, `member_number_padding`, `member_number_includes_branch_code`).
  `MemberPermissionMigrationTests` re-runs the permission section.
- `V77__member_bylaws.sql` — **two tables, three permissions, no trigger** (#534, ADR 0062 D6,
  P13): `bylaw_policy_version` (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED`; one
  `PENDING` per tenant; an exclusion keeps `APPROVED` and `SUPERSEDED` windows apart; the decision,
  second-person and withdrawal rules are CHECKs) and `bylaw_parameter`. The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on the decision and supersession columns of the
  version only. `bylaw.view` (`LOW`, `43000000-…-004`), `bylaw.propose` and `bylaw.approve` (`HIGH`,
  `…005`, `…006`), `TENANT` scope, held by the administrators only. The catalogue is now 132 codes,
  131 `ACTIVE`. A successor supersedes its predecessor **before** it is approved (the exclusion is
  not deferrable), and a start is checked against the business date at proposal and at approval.
  `BylawPermissionMigrationTests` re-runs the permission section.
- `V78__stored_object.sql` — **one table, no permission, no trigger** (#535, ADR 0062 P2):
  `stored_object`, the metadata of a document held in S3-compatible storage (`common.documents`,
  named interface `documents`: `DocumentStore`). Each object has its own AES-256-GCM key, sealed by
  the tenant data key (`object_key_enc`, ciphertext source `stored_object`, every status). `PENDING`
  commits before the upload, `STORED` in the caller's transaction (**call `store` first, before any
  row lock**), a purge request destroys the key (`PURGING`) and the `document-purge` job deletes the
  object (`PURGED`), with `PENDING` rows older than an hour. JPEG, PNG and PDF of at most 5 MiB; no
  malware scanning (#725). Every call goes through `ExternalIntegration` as `documentStore` (#747):
  while the store is down a caller gets `503 document_store.unavailable`. The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` (`object_key_enc`, `status`, stamps).
  `finaxis.documents.*` configures the store, with no default for endpoint, region, bucket or keys
  in `production`; document tests alone import `DocumentStorageTestConfiguration` (SeaweedFS).
- `V79__background_job_permissions.sql` — **reference data only, no schema, no trigger** (ADR 0063,
  D13): `background_job.view` (`VIEW`, `PLATFORM`, `LOW`, id `40000000-…-070`) and
  `background_job.rerun` (`MUTATION`, `PLATFORM`, `HIGH`, requires the view, `…071`), module
  `lifecycle`, for `/api/v1/platform/failed-jobs`: the jobs whose retries have ended, and running
  them again. `PLATFORM_SUPER_ADMIN` only. The list never shows a job's data. Idempotent; asserts
  its pre- and post-conditions in-file. The catalogue is 134 codes,
  133 `ACTIVE`.
- `V80__notification_templates.sql` — **two tables, seed templates, two permissions, no trigger**
  (#536, ADR 0062): `notification_template` (platform rows with a NULL tenant, seeded in `en` and
  `sw`, and tenant overrides) and `notification_dispatch` (written by the send path). The
  application role holds `SELECT, INSERT` and a column-level `UPDATE` of a template's `subject`,
  `body`, `active` and stamps and of a dispatch's outcome columns. `notification_template.view`
  (`LOW`, `43000000-…-007`) and `.manage` (`HIGH`, `…008`) are `TENANT` scope, administrators only.
  The catalogue is now 136 codes, 135 `ACTIVE`. Template text is substituted by `TemplateText`
  only (a closed `{placeholder}` set per `NotificationEvent`), never a template engine.
  `NotificationTemplatePermissionMigrationTests` re-runs the permission section.
- `V81__member_identifiers.sql` — **two tables, no permission, no trigger** (#537, ADR 0062 D4,
  P1): `tenant_blind_index_key` (one random HMAC key per tenant, sealed by the data key, created on
  first use, never replaced; read only through `common::data-keys`' `TenantBlindIndex`, `mac` and
  `macIfKeyed`) and `member_identifier` (envelope plus 32-byte blind index; live values unique per
  tenant and type except email; one current per member and type). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` (the envelope, and for an identifier its index and
  state), no `DELETE`. Both envelope columns are `TenantCiphertextSource`s. Normalisation and type
  rules are `member` domain code, phone numbers included (libphonenumber); the member search reads
  the index through `macIfKeyed`; a search by identifier writes one audit row, any other search
  writes nothing.
- `V82__member_identity_verification.sql` — **one table, one permission, no trigger** (#538,
  ADR 0062 D8, P15): `identity_verification`, append-only evidence of a check of a member
  identifier (source `MANUAL`, `NIDA` or `IPRS`; a `MANUAL` check names the document seen; a
  fallback reason only with `MANUAL`; an opaque bounded `external_reference`, never a raw response).
  The application role holds `SELECT, INSERT`. `member_identity.verify` (`MEDIUM`,
  `43000000-…-009`, requires `member.view`), `TENANT` scope, held by the administrators only. The
  catalogue is now 137 codes, 136 `ACTIVE`. The verification routes (no migration) write the table
  under that code, a check taking only the document that proves the identifier
  (`IdentifierType.provingDocument`). `MemberIdentityPermissionMigrationTests` re-runs the permission section.
- `V83__member_related_parties.sql` — **one table, no permission, no trigger** (#539, ADR 0062
  P16): `member_related_party` (next of kin, nominees, beneficiaries; contact, date of birth,
  guardian contact and identification number as envelopes, one `TenantCiphertextSource`; a change
  or removal ends the row). A share exactly for a `NOMINEE`; guardian and identification each
  whole or absent. The application role holds `SELECT, INSERT, UPDATE`, no `DELETE`.

- `V84__member_employers.sql` — **two tables, three permissions, no trigger** (#540, ADR 0062 P15;
  `V83` is #539's): `employer` (code unique among rows not rejected or withdrawn; `proposed_name`,
  `proposed_check_off_code` and `proposed_status` hold what waits for a second person, one at a
  time; `proposal_withdrawn` marks one its proposer took back) and `member_employment` (the payroll
  number as an envelope and blind index; `ended_at` marks a removed or replaced row; no overlap per
  member and employer; a payroll number is one employment's per employer on each day, by exclusion).
  The application role holds `SELECT, INSERT` and a column-level `UPDATE` on both. `employer.view`
  (at any branch reads; `LOW`, `43000000-…-010`), `.manage` (`MEDIUM`, `…011`) and `.approve`
  (`HIGH`, `…012`), `TENANT` scope, administrators only; the catalogue is now 140 codes, 139
  `ACTIVE`. The envelope is a `TenantCiphertextSource` (`member_employment`).
  `EmployerPermissionMigrationTests` re-runs the permission section.

- `V85__member_signatories.sql` — **one column and one table, no permission, no trigger** (#541):
  `member.mandate_rule` (`ANY_ONE`, `ANY_TWO`, `ALL`; null for an individual) and
  `member_signatory` (ended, never deleted; one current row per pair; whether a signatory has left
  is derived from their status). The application role holds `SELECT, INSERT, UPDATE`.
- `V86__member_consent_and_data_subject_requests.sql` — **two tables, one column, four permissions,
  no trigger** (#542, ADR 0062 D14, P15): `member_consent` (`SELECT, INSERT` only),
  `data_subject_request` (`SELECT, INSERT` and a column-level `UPDATE` of its answer; an erasure's
  approver is never its recorder, a CHECK) and `member.erased_at`. It also grants `UPDATE
  (payroll_blind_index)` on `member_employment` for erasure. `member_consent.record` (`MEDIUM`,
  `43000000-…-013`), `data_subject_request.view` (`LOW`, `…014`), `.manage` and `.approve` (`HIGH`,
  `…015`, `…016`), `TENANT` scope, held by the administrators only. The catalogue is now 144 codes,
  143 `ACTIVE`. `MemberPrivacyPermissionMigrationTests` re-runs the permission section.
- `V87__member_documents.sql` — **one table, one permission, no trigger** (#543): `member_document`
  (one row per stored object; `CURRENT`, `SUPERSEDED` or `REMOVED`; a payment reference only on a
  proof of payment). The application role holds `SELECT, INSERT` and a column-level `UPDATE`
  (status, expiry date, reference, stamps), no `DELETE`. `member_document.view` (`VIEW`, `MEDIUM`,
  `43000000-…-017`), `TENANT` scope, held by the administrators only. The catalogue is now 145
  codes, 144 `ACTIVE`. `MemberDocumentPermissionMigrationTests` re-runs the permission section.
- `V88__member_revision.sql` — **one table, one column, one permission, no trigger** (#545):
  `member_revision` (a proposed change to an admitted member; one `PENDING` per member; the
  decision, second-person and withdrawal rules are CHECKs), `member_document.member_revision_id`
  with the `PROPOSED` status, and the `member.contact.changed` SMS templates. The application role
  holds `SELECT, INSERT` and a column-level `UPDATE` (decision columns, `payload_enc`, stamps), no
  `DELETE`. `member_change.approve` (`HIGH`, `43000000-…-018`, requires `member.view`), `TENANT`
  scope, held by the administrators only. The catalogue is now 146 codes, 145 `ACTIVE`.
  `MemberChangePermissionMigrationTests` re-runs the permission section.

- `V89__member_kyc_review.sql` — **one table, no permission, no trigger** (#546): `kyc_review`
  (`DUE`, `PENDING_APPROVAL`, `COMPLETED`, `CANCELLED`; one open per member; the decision and
  second-person rules are CHECKs). The application role holds `SELECT, INSERT` and a column-level
  `UPDATE` on the progress columns, no `DELETE`.
- `V90__member_transition_reason.sql` — **one table, no permission, no trigger** (owner decision):
  `member_transition_reason`, the reason of one `member_transition_log` row, written by
  `JooqMemberTransitionLogWriter` in the act's transaction, so every history entry keeps its own
  reason (`member.status_reason` still holds the latest). Plain text like `status_reason`, personal
  data: exported, and nulled by erasure. The application role holds `SELECT, INSERT` and a
  column-level `UPDATE` (`reason`, stamps), no `DELETE`. Backfills only the latest reason, where
  one log row can take it.
- `V91__default_template_permission.sql` — **reference data only, no schema, no trigger** (owner
  decision): `notification_default_template.manage` (`MUTATION`, `PLATFORM`, `HIGH`, requires
  `notification_template.view`, `43000000-…-019`), `PLATFORM_SUPER_ADMIN` only, for the platform
  default message templates. No grant change: the application role already writes a template's text
  (`V80`). The catalogue is now 147 codes, 146 `ACTIVE`.
  `NotificationTemplatePermissionMigrationTests` re-runs it.
- `V92__maker_checker_switch_requests.sql` — **one table, one permission, no trigger** (#550,
  ADR 0066): `maker_checker_switch_request`, a request to turn a switch off, decided by a second
  person or withdrawn by its requester; one `PENDING` per switch. The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on the decision columns.
  `maker_checker_switch.disable` (`MUTATION`, `TENANT`, `HIGH`, `40000000-…-072`, requires
  `settings.view`) is held by the administrators only (V23's rule).
  `MakerCheckerSwitchPermissionMigrationTests` re-runs the permission section.
- `V93__member_status_and_exit.sql` — **two tables, one unique constraint, two permissions, no
  trigger** (#547): `member_status_request` (`SELECT, INSERT` and a column-level `UPDATE`; one
  `PENDING` per member; the second-person rule is the service's, behind the switch) and `member_exit` (one `REQUESTED` per
  member; evidence is required to complete, not to request; documents must be the member's own),
  `uq_member_document_member`, the `member.deceased.nominee` templates, and `member_status.change`
  (`MEDIUM`, `43000000-…-020`) and `member_status.approve` (`HIGH`, `…021`), `TENANT` scope,
  administrators only (`member_exit.approve` is #547c's migration). The catalogue is now 150 codes,
  149 `ACTIVE`.
- `V94__member_acknowledgement.sql` — **one table, a widened CHECK and two reworded default
  messages, no permission, no trigger** (#548a): `member_acknowledgement` (`PENDING`, `CONFIRMED`,
  `DECLINED`, `EXPIRED`, `CANCELLED`; one `PENDING` per member, purpose and subject; the `code_*`
  columns are #548b's). `member_document` admits `GUARANTOR_FORM`. The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` of the progress columns, no `DELETE`.
- `V95__member_exit_dropped_cancellation.sql` — **one table, no permission, no trigger** (#547,
  owner decision): `member_exit_dropped_cancellation`, a late cancellation of an exit that was
  rejected or taken back, with both reasons (a rejection needs one). Personal data: exported, and
  overwritten by erasure. The application role holds `SELECT, INSERT` and a column-level `UPDATE`
  (the reasons, stamps), no `DELETE`.

- `V96__member_import_batch.sql` — **one table, one column, two permissions, no trigger** (#549):
  `member_import_batch` (one open batch per tenant; no member data, only counts and findings) and
  `member.import_batch_id`. The application role holds `SELECT, INSERT` and a column-level
  `UPDATE` of the outcome and decision columns. `member.import` and `member.import_approve`
  (`HIGH`, `43000000-…-023`, `…024`, requiring `member.view`), `TENANT` scope, administrators only.
  The catalogue is now 152 codes, 151 `ACTIVE`. `MemberImportPermissionMigrationTests` re-runs the
  permission section.

- `V97__member_exit_completion.sql` — **one column, one permission, no table, no trigger** (#547c):
  `member_exit.resolution_recorded_by` (the application role may update it),
  `member_exit.approve` (`MUTATION`, `TENANT`, `HIGH`, requires `member.view`,
  `43000000-…-022`), administrators only, and the wording of the default `member.exit.requested`
  templates, which must also read for an expulsion (a rewritten default is left alone). An open
  exit's `resolution_recorded_by` is backfilled from its `member.exit_resolution` audit event. The
  catalogue is now 153 codes, 152 `ACTIVE`. `MemberExitPermissionMigrationTests` re-runs the
  permission section.
- `V98__member_consent_given_on.sql` — **one column, no grant, no trigger** (#549): the date a
  legacy import states for a consent.
- `V99__member_admission_permission_document.sql` — **one widened CHECK, no table, no grant, no
  permission, no trigger** (owner decision): `chk_member_document_type` admits
  `ADMISSION_PERMISSION`, the permission that lets a group or company join (the Registrar's or the
  general meeting's). The pack's `entity_required_documents` says whether a market asks for it, at
  submission only: a KYC review does not. `V100` publishes it for Kenya.
- `V100__regulatory_seed_kenyan_member_limits.sql` — **data only: no table, grant, permission or
  trigger** (ADR 0060 Q19, owner decision): the next version of the two Kenyan packs, with
  `max_exit_notice_days`, `min_dormancy_months` and `entity_required_documents`
  (`ADMISSION_PERMISSION`). It succeeds whatever version is open and keeps the values already
  published. **Live tenants are included, never skipped**: it works out its start date when it runs,
  the day after the latest business date of any bound tenant and at the earliest 2027-01-02, and so
  computes the content digest in SQL. A pack whose stored digest it cannot reproduce is left alone
  with a `WARNING`. Re-running writes nothing. **A later pack migration follows this pattern, not
  `V66`'s fixed date.**
- `V101__share_products.sql` — **two tables, three permissions, no trigger** (#553, ADR 0064 D3, S3,
  S11): `share_product` (code, name, class and currency, none of which changes; no status) and
  `share_product_version` (par value, minimum, transferability, refund rule, seizability, mapping
  set and the regulator's approval reference; `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`,
  `SUPERSEDED`; one `PENDING` per product; an exclusion keeps `APPROVED` and `SUPERSEDED` windows
  apart; the decision rules are CHECKs, `V77`'s shape). The application role holds
  `SELECT, INSERT` on both, a column-level `UPDATE` on the product's bookkeeping columns (its row
  lock) and on the version's decision and supersession columns: approved terms are never rewritten.
  `share_product.view` (`LOW`, `44000000-…-001`), `share_product.propose` (`MEDIUM`, `…002`) and
  `share_product.approve` (`HIGH`, `…003`), `TENANT` scope, held by the administrators only. The
  catalogue is now 156 codes, 155 `ACTIVE`. `ShareProductPermissionMigrationTests` re-runs the
  permission section.
- `V102__share_accounts.sql` — **five tables, three permissions, no trigger** (#554, ADR 0064 D1, S2,
  S12, S17, S19): `share_account` (one per member and product, in the branch it opened in),
  `share_movement` (append-only, one per posting and account), `share_balance`,
  `share_capital_total` (one row per tenant and currency, locked by every movement) and
  `share_reversal` (one `PENDING` per movement; the decision rules are CHECKs). The application
  role holds `SELECT, INSERT` and a column-level `UPDATE` on all five: on a movement only its
  `reason`, which erasure overwrites. `share_account.view` (`LOW`, `44000000-…-004`),
  `share_movement.post` and `share_movement.reverse` (`HIGH`, `…005`, `…006`, requiring the view),
  `TENANT` scope, held by the administrators only. The catalogue is now 159 codes, 158 `ACTIVE`.
  `ShareAccountPermissionMigrationTests` re-runs the permission section.
- `V103__share_transfers.sql` — **one table, two permissions, no trigger** (#556, ADR 0064 D8, S16,
  S17, S19, S20): `share_transfer` (a request to give shares to another member and its decision; the
  receiving account and the committee's minute exactly when `APPROVED`; the decision rules are
  CHECKs). The application role holds `SELECT, INSERT` and a column-level `UPDATE` on the decision
  and on `request_reason`, which erasure overwrites. `share_transfer.request` (`MEDIUM`,
  `44000000-…-007`) and `share_transfer.approve` (`HIGH`, `…008`), requiring `share_account.view`,
  `TENANT` scope, held by the administrators only. The catalogue is now 161 codes, 160 `ACTIVE`.
  `ShareTransferPermissionMigrationTests` re-runs the permission section.
- `V104__share_opening_lines.sql` — **one table, no permission, no trigger** (#557, ADR 0064 S7):
  `share_opening_line`, what each member had paid for shares as one opening batch states it. The
  application role holds `SELECT, INSERT, DELETE` and a column-level `UPDATE` of the stamps.
- `V105__share_offsets.sql` — **one table, two permissions, no trigger** (#558, ADR 0064 S5, S10):
  `share_offset` (a request to pay a member's loan with their shares and its decision; the three
  parts exactly when `APPROVED`; the decision rules are CHECKs). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on the decision and on `request_reason`.
  `share_offset.request` and `share_offset.approve` (`HIGH`, `44000000-…-009`, `…010`), requiring
  `share_account.view`, `TENANT` scope, held by the administrators only. The catalogue is now 163
  codes, 162 `ACTIVE`. `ShareOffsetPermissionMigrationTests` re-runs the permission section.
- `V106__dividend_declarations.sql` — **three tables, one widened CHECK, two permissions, no
  trigger** (#559, ADR 0064 S6, S9, S21): `dividend_declaration` (one live per appropriation),
  `dividend_product_rate`, `dividend_allocation` (one row per account and run) and the `DIVIDEND`
  appropriation line. The application role holds `SELECT, INSERT` and a column-level `UPDATE` on
  all three and `DELETE` on the rates only. `dividend.view` (`LOW`, `44000000-…-011`) and
  `dividend.prepare` (`MEDIUM`, `…012`), `TENANT` scope, held by the administrators only. The
  catalogue is now 165 codes, 164 `ACTIVE`. `DividendPermissionMigrationTests` re-runs the
  permission section.
- `V107__share_buildup_message.sql` — **data only, no permission, no trigger** (#560): the default
  templates of `member.shares.overdue`, SMS and email, in `en` and `sw`. They name no amount.
- `V108__dividend_approval.sql` — **four columns, CHECKs, grants and one permission, no table, no
  trigger** (#562, ADR 0064 S6, S9, S19, S21): `dividend_declaration.return_reason`,
  `.deducts_share_arrears` and the evidence's foreign key to `stored_object`;
  `chk_dividend_declaration_gates` (an approved dividend holds its evidence, tax, pack version and
  arrears rule); `dividend_allocation.tax_journal_entry_id`. The application role gets a
  column-level `UPDATE` of the three. `dividend.approve` (`HIGH`, `44000000-…-013`, requires
  `dividend.view`), `TENANT` scope, held by the administrators only. The catalogue is now 166
  codes, 165 `ACTIVE`. `DividendApprovalPermissionMigrationTests` re-runs the permission section.
- `V109__retire_unapproved_maker_checker_switch_offs.sql` — **data only** (#550, ADR 0066): closes
  every current `false` of `require_maker_checker_for_user_invites` and
  `..._branch_creation` (no second person approved it), so the control is on again until two people
  turn it off. Period close is off by default and left alone. Idempotent.
- `V110__switchable_member_second_actor_checks.sql` — **constraints only** (#550, ADR 0066): drops
  the second-actor `CHECK` of by-laws (`V77`), member changes (`V88`) and KYC reviews (`V89`) and
  replaces the employer one (`V84`) by `chk_employer_withdrawn_by_proposer`. The services enforce
  the second person while the tenant's switch is on. Erasure's (`V86`) stays: it has no switch.
  The switches are declared by their flows, with no migration: by-laws and employers, then
  `..._identity_verification` and `..._member_applications` (the application's checks and
  decisions), `..._member_changes` and `..._kyc_reviews`; erasure has none.
- `V111__member_imported_exit_reason.sql` — **one column and one CHECK, no grant, no trigger**
  (#550): `member.imported_exit_reason`, why a member a legacy import brought in as `EXITED` had
  left. Personal data: exported, and nulled by erasure.
- `V112__retire_unapproved_share_reversal_switch_offs.sql` — **data only** (ADR 0064 S19, amended
  2026-12-26): closes every current `false` of `require_maker_checker_for_share_reversals`, which
  became a declared switch, on by default. Idempotent.
- `V113__settlement_accounts.sql` — **two tables, three GL designations, four permissions, no
  trigger** (#568, ADR 0067 M2, M3, M9, M18): `file_profile` (one file layout; only its status
  changes) and `settlement_account` (`PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `CLOSED`; one
  live row per GL account; the account number is an envelope, a `TenantCiphertextSource`; the
  decision rules are CHECKs). `chk_gl_account_designation` admits `RECEIPTS_CLEARING`,
  `PAYOUTS_CLEARING` (postable, non-manual asset or liability under the `CLEARING` watch) and
  `CASH_OVER_SHORT` (postable, non-manual income or expense). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on both. `settlement_account.view` (`LOW`,
  `45000000-…-001`), `.propose` (`MEDIUM`, `…002`), `.approve` (`HIGH`, `…003`) and
  `file_profile.manage` (`MEDIUM`, `…004`), `TENANT` scope, held by the administrators only. The
  catalogue is now 170 codes, 169 `ACTIVE`. `SettlementAccountPermissionMigrationTests` re-runs the
  permission section.
- `V114__tills_and_cash_transfers.sql` — **four tables, six permissions, no trigger** (#570, ADR 0067
  M10): `till` (one active vault per branch and currency), `till_session` (one per person and
  business date, one not closed per till), `till_movement` (append-only) and `cash_transfer` (its
  settlement-account ends are used since #576). The application role holds `SELECT, INSERT` and, but
  for the movement, a column-level `UPDATE`. `till.view` (`LOW`, `45000000-…-005`), `till.manage`,
  `till_session.operate`, `cash_transfer.request` (`MEDIUM`, `…006`, `…007`, `…009`),
  `till_session.supervise` and `cash_transfer.approve` (`HIGH`, `…008`, `…010`), `TENANT` scope,
  held by the administrators only. The catalogue is now 176 codes, 175 `ACTIVE`.
  `TillPermissionMigrationTests` re-runs the permission section.
- `V115__statements.sql` — **two tables, two permissions, no trigger** (#571, ADR 0067 M9):
  `statement_import` (`UPLOADED`, `PARSED`, `REFUSED`, `MATCHED`; one file once per account unless
  refused) and `statement_line` (`uq_statement_line_identity`, `NULLS NOT DISTINCT`; its envelope is
  a `TenantCiphertextSource`). The application role holds `SELECT, INSERT` and a column-level
  `UPDATE` of an import's outcome and of a line's match, envelope and payer index. `statement.view`
  and `statement.import` (`MEDIUM`, `45000000-…-011`, `…012`), `TENANT` scope, held by the
  administrators only. The catalogue is now 178 codes, 177 `ACTIVE`.
  `StatementPermissionMigrationTests` re-runs the permission section.
- `V116__payouts.sql` — **three tables, one key, five permissions, no trigger** (#572, ADR 0067 M1,
  M4, M7): `member_payout_account` (one `PENDING` and one `APPROVED` per member and channel, one
  preferred), `payout_batch` (its file is made once) and `payout_instruction` (once per source
  module and reference; `payout_number`, from the counter `PAYOUT`), and `statement_line`'s key to
  it. Both envelopes are `TenantCiphertextSource`s. The application role holds `SELECT, INSERT` and
  a column-level `UPDATE` of what an act decides. `payout.view` (`LOW`, `45000000-…-013`),
  `payout.prepare` (`MEDIUM`, `…014`), `payout.approve` (`HIGH`, `…015`),
  `member_payout_account.propose` (`MEDIUM`, `…016`) and `.approve` (`HIGH`, `…017`), `TENANT`
  scope, held by the administrators only. The catalogue is now 183 codes, 182 `ACTIVE`.
  `PayoutPermissionMigrationTests` re-runs the permission section.
- `V117__receipts.sql` — **three tables, one key, four permissions, no trigger** (#573, ADR 0067 M5
  to M7): `receipt` (once for each reference of its account, session, parent or, for held money,
  tenant; `receipt_number` from the counter `RECEIPT`), `receipt_allocation` (what each part paid)
  and `receipt_reversal` (one `PENDING` per receipt), and `statement_line`'s key to a receipt.
  `payer_reference_enc` is a `TenantCiphertextSource`. The application role holds `SELECT, INSERT`
  and a column-level `UPDATE` that reaches no amount, account or reference. `receipt.view` (`LOW`,
  `45000000-…-018`), `receipt.record` (`MEDIUM`, `…019`), `receipt.request_reversal` (`MEDIUM`,
  `…020`) and `receipt.approve_reversal` (`HIGH`, `…021`), `TENANT` scope, held by the
  administrators only. The catalogue is now 187 codes, 186 `ACTIVE`.
  `ReceiptPermissionMigrationTests` re-runs the permission section.
- `V118__checkoff_schedules.sql` — **two tables, two permissions, no trigger** (#575, ADR 0067 M15):
  `checkoff_cycle` (one per employer and month; `BUILDING` while its schedule is made;
  `schedule_run` counts the requests and only the lines of the last one count) and
  `checkoff_schedule_line` (what a member should pay to one obligation, or why they are left out).
  The application role holds `SELECT, INSERT` on both and a column-level `UPDATE` on the cycle's
  status, schedule and stamps, never its employer or month. `checkoff.view` (`LOW`,
  `45000000-…-022`) and `checkoff.prepare` (`MEDIUM`, `…023`), `TENANT` scope, held by the
  administrators only. The catalogue is now 189 codes, 188 `ACTIVE`.
  `CheckoffPermissionMigrationTests` re-runs the permission section.
- `V119__payment_suspense.sql` — **two tables, two permissions, no trigger** (#577, ADR 0067 M8):
  `suspense_item` (the money of a receipt while nobody is known to own it; one `OPEN` per receipt;
  escalation is a mark, not a state) and `suspense_resolution` (what somebody says of it and the
  decision; one `PENDING` per item; the decision rules are CHECKs). The application role holds
  `SELECT, INSERT` on both and a column-level `UPDATE` on the item's progress and on the
  resolution's decision and `request_reason`, which erasure overwrites. `suspense.resolve`
  (`MEDIUM`, `45000000-…-024`) and `suspense.approve` (`HIGH`, `…025`), requiring `receipt.view`,
  `TENANT` scope, held by the administrators only. The catalogue is now 191 codes, 190 `ACTIVE`.
  `SuspensePermissionMigrationTests` re-runs the permission section.
- `V120__teller_approval.sql` — **one table, one permission, no trigger** (#578, ADR 0067 M11):
  `teller_approval`, cash a teller asks to take or pay above their own limit, the decision and the
  receipt it was used for (`PENDING`, `APPROVED`, `USED`, `REJECTED`, `WITHDRAWN`, `EXPIRED`; one
  live request per payout; the decision rules are CHECKs). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` on the decision and `receipt_id`.
  `teller_transaction.approve` (`HIGH`, `45000000-…-026`, requires `till.view`), `TENANT` scope,
  held by the administrators only. The catalogue is now 192 codes, 191 `ACTIVE`.
  `TellerPermissionMigrationTests` re-runs the permission section.
- `V121__reconciliation_exceptions.sql` — **one table, two columns, one widened CHECK, one
  permission, no trigger** (#579, ADR 0067 M8, M9, M13): `reconciliation_exception` (`OPEN`,
  `RESOLVED`; one open for each line, subject and account's balance; the reason fixes what it is
  about; one journal settles one), `settlement_account.reconciled_from` (backfilled from the
  approval) and `statement_line.payout_batch_id`. A record is shown once each way. The application
  role holds `SELECT, INSERT` and a column-level `UPDATE` on the settlement and the escalation.
  `reconciliation_exception.resolve` (`HIGH`, `45000000-…-027`, requires `statement.view`),
  `TENANT` scope, held by the administrators only. The catalogue is now 193 codes, 192 `ACTIVE`.
  `ReconciliationPermissionMigrationTests` re-runs the permission section.
- `V122__cheques.sql` — **one table, one loosened CHECK, two grants, no permission, no trigger**
  (#580, ADR 0067 M12): `cheque` (`IN`: `RECEIVED`, `CLEARED`, `BOUNCED`; `OUT`: `ISSUED`,
  `PRESENTED`, `CANCELLED`; one for each receipt and one live for each payout; an issued number is
  used once). A cheque's receipt may have a value date after its posting date, and the application
  role may update `receipt.settlement_account_id` and `.value_date`, which clearing moves to the
  bank. On `cheque` it holds `SELECT, INSERT` and a column-level `UPDATE` of what became of it, its
  fee and the drawer, which erasure removes.
- `V123__checkoff_remittances.sql` — **two tables, one column, two loosened CHECKs, one permission,
  no trigger** (#581, ADR 0067 M15): `checkoff_remittance` (an employer's file, the payment it
  explains and the decision when that is short; one at work per cycle; a payment explains one file;
  the decision rules are CHECKs) and `checkoff_remittance_line` (a person of it, how they differ and
  their receipt). `suspense_resolution.employer_id` and its kind `EMPLOYER`, and an `UPDATE` of
  `receipt.employer_id`. The application role holds `SELECT, INSERT` and a column-level `UPDATE`
  that reaches nothing the file says. `checkoff.approve` (`HIGH`, `45000000-…-028`, requires
  `checkoff.view`), `TENANT` scope, held by the administrators only. The catalogue is now 194 codes,
  193 `ACTIVE`. `CheckoffApprovalPermissionMigrationTests` re-runs the permission section.
- `V124__end_of_day_gate.sql` — **two tables, one column, two permissions, no trigger** (#582,
  ADR 0067 M14): `day_end_carry_forward` (why a statement, unidentified money or an exception stays
  open for one day; `SELECT, INSERT` only), `business_date_override` (`PENDING`, `APPROVED`, `USED`,
  `REJECTED`, `WITHDRAWN`; one `PENDING` per day; the decision rules are CHECKs; a column-level
  `UPDATE` of the decision and `used_at`) and `business_date_history.business_date_override_id`.
  `day_end.carry_forward` (`MEDIUM`, `45000000-…-029`, requires `statement.view`) and
  `business_date.override` (`HIGH`, `40000000-…-073`, requires `business_date.view`), `TENANT`
  scope, held by the administrators only. The catalogue is now 196 codes, 195 `ACTIVE`.
  `DayEndPermissionMigrationTests` re-runs the permission section.
- `V125__accounting_exchange_rate_revocation.sql` — **five columns, CHECKs and grants, no table, no
  permission, no trigger** (ADR 0054, amended): `exchange_rate` admits `REVOKED` with `revoked_by`,
  `revoked_at` and `revocation_reason` (set together; never the approver) and
  `superseded_by_rate_id` (its own tenant's rate, a `SUPERSEDED` row only), and
  `exchange_rate_tolerance.retirement_reason`. The application role may update the five. Revoking is
  `exchange_rate.approve`'s, and `POST /exchange-rates/{approve,reject}` decide up to 100 at once.
- `V126__deposit_products.sql` — **two tables, one control class, version 2 of the four seeded
  charts, six permissions, no trigger** (#587, ADR 0068 D3, N1, N2): `deposit_product` (code, name,
  family, type and currency, none of which changes) and `deposit_product_version` (its terms;
  `V101`'s states, one `PENDING` per product, an exclusion keeps windows apart, the family and type
  copied under a key so the CHECKs can say what each type states). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` of the product's bookkeeping and the version's
  decision columns. `chk_gl_account_control_kind` admits `MEMBER_DEPOSITS`. **No tenant's chart
  changes** (`docs/operations/bosa-control-account.md`); version 1 of each chart is `RETIRED`.
  `bosa_product.view` (`LOW`, `46000000-…-001`), `.propose` (`MEDIUM`, `…002`), `.approve` (`HIGH`,
  `…003`) and the same three `savings_product.*` (`…004` to `…006`), `TENANT` scope, held by the
  administrators only. The catalogue is now 202 codes, 201 `ACTIVE`.
  `DepositProductPermissionMigrationTests` re-runs the permission section.
- `V127__deposit_accounts.sql` — **five tables, seven permissions, no trigger** (#588, ADR 0068 D4,
  D5, N3, N4, N13, N16): `deposit_account` (one per member and BOSA product, any number of savings
  accounts, in the branch it opened in; the family copied under a key; the child's name and birth
  date are envelopes, a `TenantCiphertextSource`), `deposit_movement` (append-only, one per posting
  and account; no BOSA withdrawal, a CHECK), `deposit_balance`, `deposit_contribution_plan`
  (append-only) and `deposit_account_request` (one `PENDING` per account). The application role
  holds `SELECT, INSERT` on all five and a column-level `UPDATE` on the account, the balance and the
  request. `bosa_deposit.view` (`LOW`, `46000000-…-007`), `.maintain` (`MEDIUM`, `…008`), `.approve`
  (`HIGH`, `…009`), the same three `savings.*` (`…010` to `…012`) and `savings.transfer` (`HIGH`,
  `…013`), `TENANT` scope, held by the administrators only. The catalogue is now 209 codes, 208
  `ACTIVE`. `DepositAccountPermissionMigrationTests` re-runs the permission section.
- `V128__deposit_holds.sql` — **one table, three columns, no permission, no trigger** (#590,
  ADR 0068 D7, N9): `deposit_hold` (`ACTIVE`, `RELEASED`, `OFFSET`; one active pledge for each kind
  and obligation in the tenant, one active legal hold for each order and account) and the kinds
  `PLACE_HOLD` and `RELEASE_HOLD` of `deposit_account_request`, with the order's amount, its
  reference and the hold. The application role holds `SELECT, INSERT` and a column-level `UPDATE`
  of what an act changes and of the order's reference, which erasure overwrites.
- `V129__deposit_opening_lines.sql` — **one table, no permission, no trigger** (#591, ADR 0068 N14):
  `deposit_opening_line`, what each deposit account held as one opening batch states it, both
  families in one table, the family copied under a key. The application role holds
  `SELECT, INSERT, DELETE` and a column-level `UPDATE` of the stamps.
- `V130__savings_interest.sql` — **one table, two columns, the `ACCRUAL` entry type, no permission,
  no trigger** (#592, ADR 0068 N5): `interest_accrual_run` (one day of one product in one branch;
  one `RUNNING` at a time), `deposit_movement.accrued_interest_change` and
  `deposit_opening_line.accrued_interest`. The application role holds `SELECT, INSERT` on the run
  and a column-level `UPDATE` of what it changes. `chk_journal_entry_type` is rebuilt `NOT VALID`,
  then validated.
- `V131__bosa_interest_declarations.sql` — **three tables, one widened CHECK, two permissions, no
  trigger** (#593, ADR 0068 N6): `rebate_declaration` (`YEAR` or `INTERIM`; one live per product and
  year, one `INTERIM` waiting per product; the stage, decision and reversal rules are CHECKs),
  `rebate_allocation` (one row per account), `rebate_payment_return` (append-only, a payout that
  came back) and the `DEPOSIT_INTEREST` appropriation line. The application role holds `SELECT,
  INSERT` on all three and a column-level `UPDATE` on the first two.
  `bosa_interest.prepare` (`MEDIUM`, `46000000-…-014`) and `.approve` (`HIGH`, `…015`), requiring
  `bosa_deposit.view`, `TENANT` scope, held by the administrators only. The catalogue is now 211
  codes, 210 `ACTIVE`. `BosaInterestPermissionMigrationTests` re-runs the permission section.
- `V132__savings_withdrawals.sql` — **one table, one column, one permission, no trigger** (#595,
  ADR 0068 N8): `savings_withdrawal` (`NOTICE`, `POSTED`, `RETURNED`, `CANCELLED`; savings accounts
  only) and `payout_instruction.teller_decides` (false for every earlier payout; written once). The
  application role holds `SELECT, INSERT` and a column-level `UPDATE` of the outcome.
  `savings.withdraw` (`HIGH`, `46000000-…-016`, requires `savings.view`), `TENANT` scope, held by
  the administrators only. The catalogue is now 212 codes, 211 `ACTIVE`.
  `SavingsWithdrawPermissionMigrationTests` re-runs the permission section.
- `V133__deposit_terms.sql` — **one table, five columns, default templates, no permission, no
  trigger** (#596, ADR 0068 N7): `deposit_term` (`RUNNING`, `MATURED`, `ROLLED`, `ENDED`,
  `ENDED_EARLY`; one running per account; a rollover is a new row), `deposit_opening_line.term_*`
  and the messages of `member.deposit.matured`. The application role holds `SELECT, INSERT` and a
  column-level `UPDATE` of the calling, the instruction and the ending, never the principal or rate.
- `V134__standing_instructions.sql` — **three tables, default templates, no permission, no trigger**
  (#597, ADR 0068 N8): `standing_instruction` (`ACTIVE`, `PAUSED`, `ENDED`) and
  `standing_instruction_run` (one row a due date), `deposit_charge_run` (how far a month's charges
  are, so nobody is charged a past month again), and the messages of
  `member.standing_instruction.failed` and `member.deposits.behind` (#598). The application role
  holds `SELECT, INSERT` and a column-level `UPDATE` of an instruction's next date and status and of
  what the two runs came to.
- `V135__unclaimed_savings.sql` — **one table, default templates, a version of the Tanzanian packs,
  two permissions, no trigger** (#599, ADR 0068 N10, O7): `unclaimed_asset_case` (one open case an
  account; the rule is copied from the pack version that opened it) and the messages of
  `member.savings.dormant` and `member.savings.unclaimed`. The next version of the two Tanzanian
  packs states the six keys of GN 496 reg 62, in `V100`'s way; the Kenyan packs are left alone. The
  application role holds `SELECT, INSERT` and a column-level `UPDATE` of the progress and the end,
  never the account or the rule. `unclaimed_asset.manage` (`MEDIUM`, `46000000-…-017`) and
  `.approve` (`HIGH`, `…018`), requiring `savings.view`, `TENANT` scope, held by the administrators
  only. The catalogue is now 214 codes, 213 `ACTIVE`. `UnclaimedAssetPermissionMigrationTests`
  re-runs the permission section.
- `V136__deposit_refunds_and_offsets.sql` — **two tables, one column, two permissions, no trigger**
  (#600, ADR 0068 N11): `deposit_refund` (what one person was sent of a leaver's account, once for
  each; `SENT` or `OWED`), `deposit_offset` (a request to pay a loan and its decision; the three
  parts exactly when `APPROVED`; the decision rules are CHECKs) and
  `payout_instruction.member_related_party_id` (cash or cheque only). The application role holds
  `SELECT, INSERT` and a column-level `UPDATE` of a refund's progress and of an offset's decision
  and `request_reason`. `bosa_deposit.offset` and `savings.offset` (`HIGH`, `46000000-…-019`,
  `…020`, requiring the family's view), `TENANT` scope, held by the administrators only. The
  catalogue is now 216 codes, 215 `ACTIVE`. `DepositOffsetPermissionMigrationTests` re-runs the
  permission section.
- `V137__payment_file_sizes.sql` — **two widened CHECKs, no table, no grant, no trigger** (#584):
  `chk_stored_object_size` admits 10 MiB for `application/octet-stream` (statements, payment and
  check-off files; `DocumentContentType.maximumSizeBytes`); every other type keeps 5 MiB.
  `chk_payout_batch_payout_count` admits 2,000.
- `V138__loan_approval_policies.sql` — **four tables, 17 permissions, no trigger** (#606, ADR 0069 N2,
  N3, N5): `approval_policy` (a version of a policy; `V101`'s states, one `PENDING` per code, an
  exclusion keeps windows apart), `approval_policy_stage` (append-only), `loan_insider` (its end is
  asked and agreed too; one login belongs to one member, a service rule) and `core_capital_figure`.
  The application role holds `SELECT, INSERT` on all four and a column-level `UPDATE` of the
  decision columns, an entry's end and its `relationship`, which erasure overwrites; none on a stage.
  `loan_policy.*`, `loan_insider.*` and `core_capital.*` (`47000000-…-001` to `…009`) and the stage
  and payout codes `loan.*` and `loan_finances.view` (`…010` to `…017`), `TENANT` scope, held by the
  administrators only. The catalogue is now 233 codes, 232 `ACTIVE`.
  `LoanPolicyPermissionMigrationTests` re-runs the permission section.
- `V139__loan_products.sql` — **three tables, three permissions, no trigger** (#605, ADR 0069 N1):
  `loan_product` (code, name and currency; no status), `loan_product_version` (its terms; `V101`'s
  states, one `PENDING` per product, an exclusion keeps windows apart) and `loan_charge`
  (append-only). The application role holds `SELECT, INSERT` and a column-level `UPDATE` of the
  product's bookkeeping and the version's decision columns. `loan_product.view` (`LOW`,
  `47000000-…-018`), `.propose` (`MEDIUM`, `…019`) and `.approve` (`HIGH`, `…020`), `TENANT` scope,
  held by the administrators only. The catalogue is now 236 codes, 235 `ACTIVE`.
  `LoanProductPermissionMigrationTests` re-runs the permission section.
- `V140__loan_applications.sql` — **five tables, one permission, no trigger** (#608, ADR 0069 N3 to
  N5): `loan_application` (origin `STAFF` and kind `NEW` only so far; the finances and the
  appraisal's figures are envelopes, a `TenantCiphertextSource`; what each state needs are CHECKs),
  `loan_application_stage` (the route, one row for each stage of a round; one `OPEN` at a time),
  `loan_decision` (append-only, once for each person and stage), `loan_document` and the append-only
  transition log. The application role holds `SELECT, INSERT` on all five and a column-level
  `UPDATE` that reaches no number, origin, kind, member, branch or captor, only a decision's
  `reason`, which erasure overwrites, and nothing of the log. `loan_application.capture` (`MEDIUM`,
  `47000000-…-021`, requires `loan.view` and `member.view`), `TENANT` scope, held by the
  administrators only. The catalogue is now 237 codes, 236 `ACTIVE`.
  `LoanApplicationPermissionMigrationTests` re-runs the permission section.
- `V141__loan_accounts.sql` — **four tables, no permission, no trigger** (#609, ADR 0069 N7, N9,
  N16): `loan_account` (one loan of one member in its branch; its number, product version, rate and
  approved principal never change), `loan_schedule_line` (the instalments of one version of its
  schedule), `loan_movement` (what one posting did to each part of the debt, signed; the signs of
  each type are a CHECK) and `loan_balance` (what is owed and how late it is). The application role
  holds `SELECT, INSERT` on all four, a column-level `UPDATE` of how far a loan is and of its
  running schedule, and `UPDATE` on the balance; a schedule line and a movement are append-only.
- `V142__loan_disbursements.sql` — **one table, no permission, no trigger** (#610, ADR 0069 N13):
  `loan_disbursement`, one payout of a loan (`PAID` or `RETURNED`), what was held back from it and
  the one way it went: a savings account or a payout. The application role holds `SELECT, INSERT`
  and a column-level `UPDATE` of the status, the day it came back and the stamps.
- `V143__loan_repayments.sql` — **one column, one CHECK, one permission, no trigger** (#611, ADR 0069
  N10, N12): `loan_movement.made_schedule_version`, the schedule an early repayment gave the loan.
  `loan.offset` (`HIGH`, `47000000-…-022`, requires `loan.view`), `TENANT` scope, held by the
  administrators only. The catalogue is now 238 codes, 237 `ACTIVE`.
  `LoanOffsetPermissionMigrationTests` re-runs the permission section.
- `V144__loan_accrual.sql` — **one table, two columns, no permission, no trigger** (#612, ADR 0069
  N7, N8): `loan_accrual_run` (one day of one product version in one branch; one `RUNNING` at a
  time), `loan_balance.accrued_ahead` and `.fees_charged_to`. The application role holds
  `SELECT, INSERT` on the run and a column-level `UPDATE` of what it changes, never its day.
- `V145__loan_waivers.sql` — **one table, one column, one widened CHECK, two permissions, no trigger**
  (#614, ADR 0069 N8, N10): `loan_adjustment` (a request to waive part of a loan and its decision; one
  `PENDING` for each loan and kind; the decision rules are CHECKs), `loan_balance.penalised_to`, and a
  `WAIVER` movement may clear a loan. The application role holds `SELECT, INSERT` and a column-level
  `UPDATE` on the decision and `request_reason`, which erasure overwrites. `loan_waiver.request`
  (`MEDIUM`, `47000000-…-023`) and `.approve` (`HIGH`, `…024`), requiring `loan.view`, `TENANT` scope,
  held by the administrators only. The catalogue is now 240 codes, 239 `ACTIVE`.
  `LoanWaiverPermissionMigrationTests` re-runs the permission section.
- `V146__loan_restructure.sql` — **one table, one column, one widened CHECK, no permission, no
  trigger** (#615, ADR 0069 N13): `loan_application.changes_loan_id` (set exactly when the kind is
  not `NEW`; one open application for each loan) and `loan_restructure` (a schedule that a decision
  replaced). The application role holds `SELECT, INSERT` on it and updates neither the kind nor the
  loan of an application.
- `V147__loan_messages.sql` — **data only, no permission, no trigger** (#617): the default templates
  of the six `member.loan.*` events, SMS and email, in `en` and `sw`. They name no amount.
- `V148__loan_opening_lines.sql` — **one table, one unique constraint replaced by a partial index, no
  permission, no trigger** (#618, ADR 0069 N17): `loan_opening_line`, what each running loan was as one
  opening batch states it (a loan gets the id of its line), and `uq_loan_account_number`, which now
  leaves out cancelled loans. The application role holds `SELECT, INSERT, DELETE` and a column-level
  `UPDATE` of the stamps.
- `V149__credit_risk_vocabulary.sql` — **one widened CHECK, one permission, no table, no trigger**
  (#623, ADR 0070 N1): `chk_gl_account_control_kind` admits `LOAN_LOSS_PROVISION` and
  `INTEREST_IN_SUSPENSE`. `credit_risk.view` (`LOW`, `48000000-…-001`), `TENANT` scope, held by the
  administrators only. The catalogue is now 241 codes, 240 `ACTIVE`.
  `CreditRiskPermissionMigrationTests` re-runs the permission section.
- `V150__guarantees.sql` — **three tables, one column, three permissions, no trigger** (#625, ADR
  0070 N2): `guarantee` (`REQUESTED`, `ACTIVE`, `RELEASED`, `CANCELLED`; one live row for each
  guarantor and loan; its decision columns are a change of guarantor's), `guarantee_lien` (what it
  holds of one deposit account), `guarantee_movement` (append-only; the exposure is their sum) and
  `loan_product_version.guarantee_release_rule` (`PRO_RATA` for every earlier version). The
  application role holds `SELECT, INSERT` on all three, a column-level `UPDATE` of a guarantee's
  progress, never its members, amount or rule, and of a lien's amount. `guarantee.view` and
  `.capture` (`MEDIUM`, `48000000-…-002`, `…003`) and `.approve` (`HIGH`, `…004`), `TENANT` scope,
  held by the administrators only. The catalogue is now 244 codes, 243 `ACTIVE`.
  `GuaranteePermissionMigrationTests` re-runs the permission section.

**A migration that adds a table decides what the application role may do to it.**
`ALTER DEFAULT PRIVILEGES` (`V42`) gives a new owner-created table `SELECT, INSERT, UPDATE,
DELETE`; narrow it in the same migration if it must be (an append-only log, an immutable record),
and add it to `ApplicationRolePrivilegesTests`' expected map, which fails the build for any table in
`public` it does not list. `ALTER DEFAULT PRIVILEGES` binds only the role that ran `V42`, so a
later migration run as a different owner role gets no default grants and must grant explicitly.
Never revoke `UPDATE` from a table the engine row-locks: a locking read needs it. Never connect the
application as the owner, never grant it `CREATE` on `public` (or any schema on the owner's search
path), and never put `platform_runtime` on the owner's search path.

Identifier rules, enforced by `IdentifierGenerationRuleTests`:

- `id` is the primary key, `UUID PRIMARY KEY DEFAULT uuidv7()`. **The application owns generation;
  clients never supply it.** Prefer the database default and read it back with
  `.returning(TABLE.ID).fetchOne()?.id`. Where an id is genuinely needed before the insert, use
  `uuidV7()` from `common.id` and say why in a comment.
- **Not every table has an `id`.** `api_idempotency_record` keys on
  `(scope_organisation_id, idempotency_key)` and `organisation_initial_administrator_bootstrap`
  keys on `organisation_id`. Neither has a `TABLE.ID` field to return; both still carry `guid`.
- `guid` is a unique alternate key, `UUID NOT NULL DEFAULT uuidv7()`, present on every application
  table. Clients **may** supply it; the default fills it when omitted. No API accepts one yet.
- **`UUID.randomUUID()` is banned in production code** — it is v4 and scatters index writes. Use
  `uuidV7()`.
- Never add an `id` field to a `*Request` DTO.
- jOOQ sources are generated from the migrations at build time; never hand-edit generated code.
- `outbox_record`, `event_publication`, and JobRunr tables are starter-managed, outside Flyway,
  and get no `guid`.

See `docs/database/foundation-schema.md`, `docs/adr/0010-...`, and `docs/adr/0015-...`.
`docs/database/accounting-erd.md` is the design authority every accounting migration implements,
and `docs/architecture/accounting-foundation.md` holds the invariants. `V6` created the fiscal
calendar and the chart of accounts from it, `V7` the journal tables, `V8` the posting-rule tables,
`V9` control accounts and their reconciliation evidence, `V10` manual-journal drafts, `V11` the
one-control-account-per-class uniqueness, `V12` the manual-journal external reference, `V13`
the journal-line append guard, `V14` the daily-balance projection, `V15` the branch
trial-balance index, `V16` the corrected fingerprint comment, and `V17` the cancelled draft
state. `V18` is a data backfill of the branch lifecycle dates, `V19` a foundation permission
seed (`branch.update`), `V20` a foundation CHECK pinning the platform organisation to `ACTIVE`,
`V21` the move of branch approval to `branch.approve` (deprecating `branch.activate`), `V22`
the permission catalogue's kind, grant scope and view requirements, `V23` the seeded
administrator roles' grants, `V24` the closed bootstrap failure-code set, `V25`-`V28` the
audit search indexes, `V29`-`V30` the audit subject user (column and index), and `V31` the
retired legacy setting rows, `V32` the user and membership edit permissions, `V33` the role
transition log and `role.archive`, `V34` the `audit.export` permission, `V35` the
membership's member number, `V36` the audit table's retention comment, `V37` the
normalised offset time zones, `V38` the member-number CHECK, and `V39` the `user.assign_self`
permission; none of `V18`-`V39` is accounting. `V40` is: the journal line-to-header agreement key.
`V41` is the `fiscal_period.lock` permission (reference data, no schema). `V42` is the application
role and the ledger's privileges (grants, no table). `V43` is the rebuild evidence and the
manual-journal revision tables (append-only). `V44` asserts that the migrating role owns
`platform_runtime` (no schema change). `V45` is the stranded-draft cancellation (the
`accounting_draft.cancel` permission, the `CANCELLED` GL account status and the partial code index).
`V46` is the commit-time journal balance check (one deferred constraint trigger).
`V47` is the fiscal-period close request (one table).
`V48` is the per-account currency and the `FX_ROUNDING` designation (columns, no table).
`V49` is the manual-journal posting-date index (one index).
`V50` is the journal line-count key replacing `V13`'s trigger (a column, a CHECK, the rebuilt key).
`V51` is the daily-balance projection's own-currency columns (columns, CHECKs, a replaced key).
`V52` is #446's control-account key over class and currency.
`V53` is the reference exchange rates and the tolerance (two tables, five permissions).
`V54` is the revaluation schema (the monetary flag, the `FX_REVALUATION` designation, a zero
foreign line, two evidence tables, two permissions).
`V55` is the exchange rule's rounding leg (a column, a shape CHECK, a unique index).
`V56` is the balance watch. `V57` is the realised FX at settlement (a designation, a market amount
on a line, two settlement flags).
`V56` is the balance watch (the `balance_watch` tag, the threshold table, two permissions).
`V58` is the year-end close (the `RETAINED_EARNINGS` designation and the `CLOSING` entry type).
`V59` is the regulatory pack schema (four tables, the first `regulatory` migration).
`V60` is the configuration change log (one table, one permission).
`V61` is the tenant data keys (one table, two permissions).
`V62` is the business calendar (two tables, four permissions).
`V63` is the authority limits (one table, three permissions).
`V64` is the four regulatory packs' version 1 (data only; signed off 2026-12-23).
`V65` is the tenant regulatory binding (one table, three permissions).
`V66` is the weekend-days version 2 of the four packs (data only, fail-safe skip, no table).
`V67` is the bootstrap tenant's binding to `KE-SASRA-NWDT` (data only, idempotent).
`V68` is the lifecycle write path of pack versions (a schema, two definer functions, grants).
`V71` is the opening-balance batch (three tables, four permissions, the `OPENING` entry type).
`V69` is the account-role mapping sets (three tables, a column pair, two CHECKs, three permissions).
`V70` is the inter-branch journals (a designation, a per-branch journal key, one permission).
`V72` is the reporting lines and account classifications (two tables).
`V73` is the chart-of-accounts templates and their adoption (four tables, two permissions).
`V74` is the surplus appropriation (three tables, three permissions, the `APPROPRIATION` type).
`V75` is the seeded reporting lines and chart templates (data only).
`V76` is the member register (four tables, three permissions).
`V77` is the by-laws (two tables, three permissions).
`V78` is the document store's metadata (one table).
`V79` is the failed-job permissions (reference data; not accounting).
`V80` is the member message templates and dispatches (two tables, two permissions).
`V81` is the blind index key and the member identifiers (two tables).
`V82` is the identity verification evidence (one table, one permission).
`V83` is the members' related parties (one table).
`V84` is the employer register and employments (two tables, three permissions).
`V85` is the member signatories (one table, one column).
`V86` is the consent register and data-subject requests (two tables, a column, four permissions).
`V87` is the member documents (one table, one permission).
`V92` is the maker-checker switch requests (one table, one permission).
`V93` is the status requests and exits (two tables, two permissions).
`V88` is the changes to admitted members (one table, a column, one permission).
`V89` is the KYC reviews (one table).
`V90` is the reason of each member history entry (one table).
`V91` is the default message template permission (reference data).
`V94` is the member acknowledgements (one table).
`V95` is the dropped cancellations of an exit (one table).
`V96` is the legacy member import batch (one table, one column, two permissions).
`V97` is the exit completion (a column, one permission).
`V98` is a legacy consent's stated date (one column).
`V99` is the admission permission document type (one CHECK).
`V100` is the Kenyan packs' member values (data only).
`V101` is the share products and their versioned terms (two tables, three permissions).
`V102` is the share accounts, movements and reversals (five tables, three permissions).
`V103` is the share transfers (one table, two permissions).
`V104` is the opening detail of the members' shares (one table).
`V105` is the share offsets (one table, two permissions).
`V106` is the draft dividends (three tables, two permissions).
`V107` is the message to members behind with their shares (data only).
`V108` is the dividend approval (four columns, one permission).
`V109` retires the unapproved `false` of the two older maker-checker switches (data only).
`V110` relaxes the second-actor CHECKs that a maker-checker switch now governs.
`V111` is the exit reason of an imported member (one column).
`V112` retires the unapproved `false` of the share-reversal switch (data only).
`V113` is the file profiles and settlement accounts (two tables, three designations, four
permissions).
`V114` is the tills, their sessions and the cash transfers (four tables, six permissions).
`V115` is the statement imports and their lines (two tables, two permissions).
`V116` is the payout accounts, batches and payouts (three tables, five permissions).
`V117` is the receipts, their parts and reversals (three tables, four permissions).
`V118` is the check-off cycles and their deduction schedules (two tables, two permissions).
`V119` is the money in suspense and what is said of it (two tables, two permissions).
`V120` is the approvals of cash above a teller's limit (one table, one permission).
`V121` is the exceptions of the statements (one table, two columns, one permission).
`V122` is the cheques (one table, one CHECK).
`V123` is the employers' payments for deductions (two tables, one column, one permission).
`V124` is the end-of-day gate (two tables, one column, two permissions).
`V125` is the revocation of a reference rate and the reason of a retired tolerance (five columns).
`V126` is the deposit products and the BOSA control class (two tables, six permissions).
`V127` is the deposit accounts, their movements and requests (five tables, seven permissions).
`V128` is the holds on deposit accounts (one table, three columns).
`V129` is the opening detail of the members' deposits and savings (one table).
`V130` is the daily interest of savings (one table, two columns, the `ACCRUAL` entry type).
`V131` is the yearly BOSA interest (three tables, two permissions).
`V132` is the withdrawals of savings (one table, one column, one permission).
`V133` is the fixed and call deposits (one table, five columns, default messages).
`V134` is the standing instructions and month-end charges of savings (three tables, default messages).
`V135` is the unclaimed savings (one table, a version of the Tanzanian packs, two permissions).
`V136` is the refunds and offsets of deposits (two tables, one column, two permissions).
`V137` is the size of a data file and of a payout batch (two CHECKs).
`V138` is the approval policies, insider register and core capital (four tables, 17 permissions).
`V139` is the loan products and their versioned terms (three tables, three permissions).
`V140` is the loan applications, their route, decisions and files (five tables, one permission).
`V141` is the loan accounts, their schedules, movements and balances (four tables).
`V142` is the payouts of loans (one table).
`V143` is the repayments of loans (one column, one permission).
`V144` is the daily interest of loans (one table, two columns).
`V145` is the waivers and penalties of loans (one table, one column, two permissions).
`V146` is the changes to running loans (one table, one column).
`V147` is the messages to members about their loans (data only).
`V148` is the opening detail of the members' loans (one table).
`V149` is the vocabulary of credit risk (two control classes, one permission).
`V150` is the guarantees and what they hold (three tables, one column, three permissions).
Do not invent accounting tables or columns outside those documents.

## Authorization

- Keycloak authenticates users only. This app is an OAuth2 resource server: no
  application-managed passwords, password endpoints, password storage, or password checks.
  Smoke scripts may fetch dev-only Keycloak tokens; application code must not handle
  credentials.
- The application owns users, organisations, memberships, roles, permissions, scopes, and
  authorization rules. Runtime authorization evaluates **permission codes, never role names**.
  The effective-permission cache is namespaced by schema version and cleared at start, so a
  permission migration needs no operator step; a manual SQL grant outside Flyway needs a flush —
  see `docs/security/authorization-model.md` ("Caching and invalidation").
- **Every `ACTIVE` membership holds `auth.select_organisation`, `auth.select_branch` and
  `iam.profile.read`** (`BuiltInPermissions.CODES`, ADR 0065), without a role; a direct `DENY` of
  them has no effect. Keep a person out by suspending or revoking the membership. Any new place that
  computes a member's effective access adds them.
- A migration that adds a permission code must also insert its `kind`, its `grant_scope` and, for
  a `MUTATION`, the `permission_view_requirement` rows naming the view(s) it implies (ADR 0030;
  `V22` made the columns `NOT NULL`). `PermissionCatalogueMetadataTests` fails otherwise.
- **Role composition refuses a mutation without its view** (ADR 0030 point 2): the only way to
  compose a role is `assign-permission`/`remove-permission` (`RoleManagementService`), which lock
  the role row first and answer 400 `validation_failed` when a mutation is granted without every
  view `permission_view_requirement` pairs with it (only `ACTIVE` codes count) or a view a held
  mutation needs is removed. Role list and detail report `missing_view_permissions` (page only;
  legacy violators are reported, never backfilled, and may still be activated). Memberships
  (direct overrides) and platform roles are found with the operator SQL in
  `docs/operations/permission-view-gap-report.md`, tested by `PermissionViewGapReportTests`; read
  the SQL, do not copy the mapping into code.
- The seeded **administrator roles hold every permission of their scope** and are derived, never
  listed: a newly approved tenant's `TENANT_ADMIN` is every `ACTIVE` permission with
  `grant_scope = 'TENANT'`, read from the catalogue at seeding time (and by the readiness check);
  `PLATFORM_SUPER_ADMIN` is every `ACTIVE` code. The non-admin bundles stay purpose-built lists in
  `OrganisationBootstrapDefaults`. No NON-admin default bundle may hold a break-glass code
  (`fiscal_period.reopen`, `fiscal_period.lock`, `journal.post_prior_period`,
  `accounting_draft.cancel`, `opening_balance.reverse`); the administrators
  do, and use stays audited and lock-checked. `V23` applied this to existing tenants.
- **Role status is an FSM and `ARCHIVED` is terminal** (ADR 0035). Activate, deactivate and archive
  run through `RoleLifecycle` and the shared executor (one `role_transition_log` row and one audit
  row, `role.archive` for both archive edges). The invariant is *no `ACTIVE` assignment to an
  `ARCHIVED` role*, which holds only because the archive, `RoleManagementService.assignRoleToUser`
  and the invitation's role check (`UserProvisioningStore.roleExists`) all take the role row lock
  (`FOR NO KEY UPDATE`) before they read the status or count assignments: the foreign key's
  `FOR KEY SHARE` does not conflict with it. **A new path that creates a `user_role_assignment`
  must take that lock first** and read the status after it; `RoleArchiveRaceIntegrationTests`
  proves the two existing paths.
- **A mutation implies its view** (ADR 0030, decision 4): every check through the lifecycle or
  accounting `PermissionGuard` adapter requires the mutation code **and every view code the
  catalogue pairs with it** (`permission_view_requirement`), at the same scope (tenant, target
  branch or the platform organisation). It is central in the adapters, so call sites name only the
  mutation code, and a refusal is `MissingPermissionException` (403 `forbidden`, detail `Missing
  permission: <first missing code>.`, mutation code first), raised before any existence lookup and
  before any write (target-aware read refusals stay unnamed). A route that names only an
  assignment id (branch-assignment and role-assignment revoke) authorises through an authorised
  combined lookup in the service: `PermissionGuard.mutationBranchVisibility` first, then the row,
  with one identical 403 for an unknown id and a row the caller may not touch (404 only for a
  tenant-wide holder); never add an unrestricted existence read. Read-backs are by key (the row
  just written), never "the first page". Do not add the view to a mutation route's
  `@PreAuthorize`. A test fixture that grants one mutation code
  adds its views through `ViewCoupledGrants`/the fixture's `...WithViews` methods; use the
  `...Exactly` variants to prove a refusal.
- **Reads go through a gated query, and the build checks it** (ADR 0030 decision 6,
  `PermissionFreeReadRuleTests`, rules in `ReadGateRules`). A web adapter calls a query service (a
  `..application.query..` or `..application.reporting..` `*Service`, or `*QueryService`) only
  through a method marked `@GatedRead` (`common.application`), and every GET handler
  (`@GetMapping` or a GET `@RequestMapping`) calls any application-package service or bean only
  through a marked method or an entry of `ReadGateRules.UNMARKED_GET_ALLOWLIST` (by fully
  qualified name; each says where that read authorises; a new entry needs a reason). A web adapter
  depends on a platform type outside the web layer only if it is a `*Service` that depends on a
  `*PermissionGuard` or declares a `@GatedRead` method, or neither a Spring bean (a stereotype, or
  the return type of a `@Bean` method) nor an interface (a command, result, DTO, enum or
  annotation), or is on the commented `ReadGateRules.WEB_DEPENDENCY_ALLOWLIST` (`ApiJsonCodec`,
  `IdempotencyReplayHandler`, `IdempotencyReplayResponse` and the `/auth` services
  `ActiveOrganisationContextService`, `AuthSelectionService`, `UserProfileService`): a store,
  reader class, `@Component`, resolver or port of any name, in a domain package too, is refused. A
  limit of that rule: a bean registered some other way (`registerBean`, a factory bean) is not
  seen. A marked method asks a `*PermissionGuard` (or a marked delegate) before its first store
  call, every implementation of a marked method carries the marker (erased parameter types are
  compared), and a marked lifecycle or IAM query method takes the caller. It is structural, not
  path-complete; the reads a non-GET handler makes outside a query service are covered by the
  mutation service's own check and the named-403 tests, not by this rule. No
  `get...AfterAuthorizedMutation` helper exists or may be added; web adapters never name
  `SystemActor`, build or copy no caller outside `CallerContextResolver`, and never start
  `InitialAdministratorBootstrapService`; only that service may call or reference
  `UserProvisioningService.inviteAsSystem`/`approveAsSystem` (`inviteAsSystem` also requires
  `SystemActor.ID`), and only `BusinessDateAutoAdvance` may call
  `BusinessDateService.advanceAsSystem` (#277, ADR 0041, `ScheduledAdvanceRuleTests`). A new read needs the marker and its own authorisation. Do not add a
  controller-side check that repeats the service's (`RoleController`, `RoleAssignmentController`
  and `PermissionController` still do: an open item of ADR 0030).
- **No self-assignment below the tenant administrator** (ADR 0044): assigning a role or a branch to
  yourself also needs `user.assign_self` tenant-wide, checked right after the route's own permission
  and before any other lookup (a named 403 otherwise), and so does adding a permission to, or
  re-enabling, a role you hold (an `ACTIVE` assignment at any scope, read under the role lock). Only
  the seeded administrator roles hold it, and `assign-permission` refuses it for any role, so no
  custom role can carry it. A new path that creates a `user_role_assignment` or
  `user_branch_assignment` for an existing member, or adds to a role's permissions or re-enables it,
  must apply the same check.
- **A business closure's second person** (#507, ADR 0060 Q8, `BusinessCalendarClosureService`): a
  closure's proposer never approves, rejects or cancels it, and only the proposer withdraws it; an
  approver may cancel an approved closure before its date. Decisions name only a closure id, so
  they use the authorised combined lookup (ADR 0030 point 6): an unknown or invisible closure is one
  unnamed 403, and a 404 only for a tenant-wide holder. A refused second-person act is recorded
  `DENIED` through `AuditService.recordIndependently`. Holidays are single-step platform writes
  (Q7), with no second person.
- **A reconciliation tolerance is policy, never input** (#362, SEC-01, ADR 0046):
  `RunReconciliationCommand` has no tolerance field, because `reconciliation.run` is `MEDIUM` and a
  caller-chosen tolerance let a maker turn any break into `MATCHED` evidence with no second person.
  A run applies `finaxis.accounting.reconciliation-tolerance` (default `0`, capped at 1 by
  `AccountingProperties`), records it with its source and the projection checkpoint it leaned on
  in `subledger_detail_jsonb`, audits a run the tolerance made `MATCHED` as
  `reconciliation.tolerance_match` and counts it in close-of-business readiness. Readiness counts
  a break per account **and scope** (the whole tenant, or one branch), so a run of another scope
  never clears it. A per-tenant, approved tolerance (a maker-checker tenant setting) is deferred:
  tenant settings are single-step today. The scheduled sweep's permission-free entry points
  (`runAsSystem`, `proveAsSystem`) are callable only by `ControlAccountScheduledProof`
  (`ScheduledProofRuleTests`); see `docs/operations/accounting-proof-sweep.md`.
- **Amount authority is a port** (#508, ADR 0060 W5, D10): `AuthorityLimits.check` in
  `common::authority` answers `WITHIN`, `OVER` or `NONE_CONFIGURED` for an actor, an operation
  class and a functional amount on the business date. `iam` implements it
  (`AuthorityLimitResolver`, `MANDATORY` propagation, no blocking lock on limit rows); `accounting`
  and any later module depend on `common::authority`, never on `iam`. A guarded act calls it
  inside its own transaction and under its own lock, through a module adapter
  (`AuthorityLimitGuard` for accounting), which refuses `OVER` through its controls with a
  `DENIED` row that names the class of act and never the amount, the limit or the currency. Only
  `OVER` refuses. A new guarded class is an enum value of `AuthorityOperationClass` plus its
  adopter. The limit administration acts (propose, approve, reject, withdraw) run at the default
  isolation and never at `SERIALIZABLE`,
  so a limit decision never aborts a guarded act with a serialization failure (PostgreSQL tracks
  a read-write conflict only between two `SERIALIZABLE` transactions); the check itself joins
  whatever transaction the adopter holds, and the act is judged on its own snapshot. The limit
  routes are `iam`'s and carry the Q12 self rule (`user.assign_self`),
  see `docs/security/authorization-model.md`.
- **A declared foreign rate is checked against the approved reference, through one function**
  (#444, ADR 0054): a tenant enforces exactly when it has an approved default
  `exchange_rate_tolerance`, and with none a posting is unchanged. Any path that carries a
  caller-declared rate (the engine, the dry run, a rule or version preview, a manual journal's
  submission) obtains a `DeclaredRateCheck` from `DeclaredRateChecks.forLegs`, which reads the
  snapshot once, and judges it with `DeclaredRatePolicy.checkDeclaredRate`; a refusal names the
  currency and date, never a rate. Never write a second comparison, and a new `JournalEntryType`
  answers `checksDeclaredRates`. A product declares from `ExchangeRateReference.rateFor`.
- **Accounting separation of duties is uniform** (#364, `AccountingControls`): every
  state-changing accounting service first reconciles the command's actor and organisation with the
  ambient request (`AccountingContextLookup.reconcile`; no ambient context, as in a background job,
  leaves the command's identity standing, and a partial one, an actor without a tenant or the
  reverse, is refused `accounting.context_mismatch`, #388), and an accounting inbound adapter
  builds commands only from that context (`AccountingCallerContextRuleTests`). A checker is a
  person (the system-actor sentinels are refused for close, GL approve and deactivate and in every
  maker-checker comparison)
  and wrote none of what they approve: a `DRAFT` GL account or manual journal is amended and
  submitted by its author only, the author and the latest submitter never approve, an approval with
  no recorded submission is refused, and a manual journal's maker never reverses it; only an
  administrator (`accounting_draft.cancel`, break-glass, a reason) cancels a `DRAFT` whose author
  can no longer act (#390). Every close
  takes a reason; reopen and lock are the two-actor acts, and a tenant may make close one too
  (`require_maker_checker_for_period_close`, #379, ADR 0048: off unless it stores `true`).
  Refused self-approvals and break-glass refusals are recorded `DENIED` through
  `AuditService.recordIndependently`, carrying the refusal code and never text.
  A missing reason is recorded the same way on **every** accounting act that requires one
  (#389, `AccountingControls.requireReason`): period close, reopen and lock, a close request and
  its rejection (#379), GL account reject and
  deactivation, manual-journal create and amend (a blank title or narrative) and reject,
  posting-rule version reject, cancel and retire, reversal, reconciliation resolve, the
  daily-balance rebuild and a stranded draft's cancellation; `PostingPeriodResolver`'s
  prior-period refusal goes through the same `AccountingControls`. A reason over 500 code points
  (required or optional, `boundReason`) is refused and recorded `DENIED` there too
  (`accounting.reason_too_long`, or the act's own
  `..._reason_too_long` code); a title or narrative is `requireText`, uncapped. A new reason check
  uses `requireReason` too. See `docs/security/accounting-authorization.md` ("Separation of
  duties").
- **Every maker-checker decision has its own tenant setting** (ADR 0066, a standing rule for all
  new work): on unless the tenant stores the literal `false`. A flow declares a `MakerCheckerSwitch`
  bean (`common::maker-checker`) and, when the actor is the proposer, asks
  `MakerCheckerSwitches.requiresSecondPerson` inside its write transaction. Off keeps the same steps
  and permissions: the proposer may approve only if they hold the approve permission, audited
  `HIGH` as a self-approval, so the flow's table has no proposer-is-not-approver `CHECK`. Turning a
  switch off takes two `maker_checker_switch.disable` holders
  (`/api/v1/tenant/maker-checker-switch-requests`); turning it on is an ordinary settings write,
  and no ordinary write takes it from on to off. The older user-invite, branch-creation and
  period-close switches follow the same rule (period close stays off by default).
- Maker-checker: a platform-context actor holding the permission in the platform organisation may
  be the audited checker of a pending membership only while the tenant has no ACTIVE member beyond
  its bootstrap administrator, and of a pending branch only while it has no ACTIVE branch beyond
  the bootstrap head office; the checker is never the maker or the beneficiary — ADR 0028. On
  either route a branch's approver is also never anyone who amended it (a successful
  `branch.update` audit event on it, 403 `lifecycle.approver_is_branch_modifier`). A pending
  tenant mirrors this on its platform `approve`/`reject`/`return` routes (#221): its requester or
  submitter is refused on all three (403 `lifecycle.approver_is_tenant_maker`), and anyone with a
  successful `organisation.amend_draft` on it cannot approve or reject it (403
  `lifecycle.approver_is_tenant_modifier`); each refusal is a `DENIED` audit row written through
  `AuditService.recordIndependently`.
- Active organisation is request/session context, not a permanent `app_user` field. The
  Redis-backed HTTP session carries active-organisation context only — never authentication
  (every request authenticates via the bearer JWT).
- Controllers use permission authorities for coarse gates; application services enforce
  resource-specific authorization.
- Reads of branch resources (`GET /branches[/{id}]`, the branch-assignment and role-assignment
  reads) are **target-aware** (ADR 0030 point 5): a tenant-wide grant OR a grant on that branch,
  answered by `PermissionGuard.branchVisibility` and applied in the store query, with 403 (never
  404) for a branch-scoped caller's unknown id. These routes deliberately carry **no**
  `@PreAuthorize` view gate (it would test the pinned branch's authorities); the application-layer
  check is their only authorisation, so never add an endpoint gate back or drop that check.
  A branch-scope grant counts only while its branch is `ACTIVE` (#242): `branchIdsGranting` is the
  one place that rule lives, and the target-branch check (`requireBranchPermission`) is that same
  visibility, so a branch-scoped holder neither sees nor acts on a suspended or closed branch
  (a grant made while it was ACTIVE survives suspension; none can exist on DRAFT/PENDING_APPROVAL).

## FSM / events / async

- Reusable transition infrastructure lives in `com.finaxis.platform.common.transitions`.
  Domain modules define their own state/transition enums, graphs, guards, policies,
  persistence adapters, and explicit domain events.
- Declare every legal source state, transition name, and target state in a
  `TransitionDefinition`; direction must be deterministic. Attach events via
  `eventFactories`: an `OutboxEvent` for work that must follow the commit, any other
  `TransitionEvent` for an in-process signal that is not stored.
- **Publish an event only when something consumes it.** Every other fact is already in the
  transition log and `audit_event`.
- An `OutboxEvent` is a class of its own and carries **identifiers only**: a job reads the person
  when it runs. **Never hand-write an outbox table, and never rename a handler id while records
  wait**: the id is stored in each record, and the application refuses to start while a waiting
  record names a handler it lacks.
- **An outbox handler touches only the database** and is safe to run twice: it queues a job under a
  deterministic id (`deterministicJobId`) and never calls another service. Register it for the
  native image with an `OutboxHandlerHints` subclass.
- **Every external call is a JobRunr job, never part of a request or a handler.** Its adapter runs
  the call through `ExternalIntegration` (one attempt, a deadline, a circuit and a concurrency
  limit) and turns each failure into an `IntegrationFailureKind`; the handler throws a
  `JobFailureException` and `JobRetryFilter` alone decides the retry. A repeated call must be safe,
  or look first at what happened before. A new integration follows ADR 0063, D6 to D13.
- A bean that a setting switches at run time is never `@ConditionalOnProperty`: Spring AOT freezes
  that at image build. The job worker is built on and switched by `FINAXIS_JOBS_WORKER_ENABLED` when
  the container starts (`JobWorkerConfiguration`); at least one container must run it. Do not switch
  off JobRunr's health check or server metrics: readiness depends on them
  (`docs/operations/background-jobs.md`).
- Use JobRunr for durable background work (email, SMS, reports, imports/exports, retries,
  recurring). Do not use JobRunr as the outbox: queue a job from a handler, not from a service's
  transaction.
- A long-running, multi-step flow such as a payment will use Temporal, and events for a separately
  deployed service NATS. Neither is a dependency until its first use (ADR 0063).
- Keep state mutation, transition validation, log creation, event publication and background jobs
  separated.
- Read `docs/architecture/fsm-transitions.md`, `docs/architecture/transactional-outbox.md` and
  `docs/adr/0063-in-process-outbox-dispatch-and-failure-model.md` before touching transitions,
  events, Modulith boundaries, the outbox or background processing.

## Modules (Spring Modulith)

- Every module must declare its boundary in a `package-info.java` with `@ApplicationModule`
  and explicit `allowedDependencies`. New modules without it will fail Modulith verification.
- Spring Modulith `verify()` and ArchUnit hexagonal boundaries are first-class quality gates,
  equal to the static-analysis tools.
- Every `@ApplicationModule` `package-info.java` must carry a `BIAN:` line in its Javadoc, naming
  the BIAN Service Domain(s) it maps to with `(adopted)`/`(adapted)`, or `BIAN: none —` plus why
  the boundary is platform-specific. Enforced by `BianModuleMappingTests`. See
  `docs/architecture/bian-service-landscape.md` and
  `docs/adr/0017-bian-semantic-reference-architecture.md`.

## API governance

- All public endpoints versioned under `/api/v1`, `/api/v2`, … — never add an unversioned
  public endpoint. Versioning is Spring's native path-segment API versioning
  (`spring.mvc.apiversion.*`, `ApiVersioningConfiguration`): every controller maps
  `ApiPaths.Routes.X` (relative, prefixed `/api/{version}`) with `version = ApiPaths.VERSION`
  (`ApiPaths.X` stays the absolute URL for clients and tests), an unsupported version is
  `400 unsupported_api_version`, and paths outside `/api` are not versioned (`docs/architecture/api-versioning.md`). The one
  intentional exception is RFC 9728's fixed-path, public
  `GET /.well-known/oauth-protected-resource`, served by Spring Security, not a controller (see
  `docs/api/foundation-api.md`). Document all public APIs with Springdoc/OpenAPI; route API
  errors through centralized exception handling.
- Error responses are centralised (`docs/development/openapi-error-responses.md`): a controller
  declares an error `@ApiResponse` only to say why it happens there, with no `content` and no
  restatement of the `401`, `403` or a mutation's generic `400`/`409`, which the shared customizer
  adds (as it does the `500`, and `413`/`415` for a body), and `ApiExceptionHandler` is the only
  `@RestControllerAdvice`. `ControllerErrorResponseRuleTests` enforces it. A `304`/`412`/`428` is
  published only for a route marked `@ConditionalGet`/`@ConditionalWrite`; nothing is marked yet.
- A refusal about one entry of a set a request states names it: pass the exception a `field`
  such as `related_parties[1]` (zero-based, never a value), published as one violation.
- All listing APIs must paginate; never return unbounded collections.
- Use DTOs at API boundaries unless explicitly documented otherwise. Use Bean Validation for
  request DTOs and typed configuration properties. Every `@RequestBody` DTO carrying
  constraints must be `@Valid`, a nested object `@field:Valid` and a collection's elements
  `List<@Valid T>` (never `@Valid` on the container, which Hibernate Validator deprecates),
  enforced by `RequestBodyValidationArchitectureTest`.
- Update smoke tests, docs, and examples whenever endpoint paths change.
- See `docs/architecture/api-governance.md` and `docs/architecture/api-versioning.md`.

### Foundation REST contract

- `docs/api/foundation-api.md` is the canonical OpenAPI/REST contract reference for the
  foundation endpoints.
- Keep adapters thin and module-owned; inbound web adapters validate and delegate to application
  services instead of bypassing domain/application boundaries.
- Every endpoint must have an explicit application-layer permission check. The intentional
  exceptions are auth organisation/branch selection, checked inside `AuthSelectionService`, tenant
  settings, checked per setting key inside `TenantSettingsService.authorize()`, and `GET
  /api/v1/auth/me`, gated only by `@PreAuthorize("hasAuthority('iam.profile.read')")` and served
  from the authenticated principal (`UserProfileService` makes no check of its own), and the
  public RFC 9728 `GET /.well-known/oauth-protected-resource`, served by Spring Security's filter
  from configuration.
- Every collection endpoint is paginated, and every query must stay bounded and tenant-filtered.
- A `POST` that is a read (a search) is marked `@BodyCarriedRead`, not `@IdempotentMutation`: it
  keeps no idempotency record, follows every rule for a read, is pinned in
  `PINNED_BODY_CARRIED_READS` and needs its own read-policy `POST` rate-limit rule. The stored
  request hash is an HMAC keyed by `finaxis.api.idempotency.fingerprint-secret`, which has no
  default in `production`.
- Every mutation is idempotent with optional/generated UUID `Idempotency-Key` handling. A route
  whose service needs its own isolation (every accounting write: posting, reversal, manual-journal
  approval, reconciliation run) declares `@IdempotentMutation(transaction = SERIALIZABLE)`, never
  the default: the module's `IdempotencyTransactionBoundary` (accounting's wraps
  `PostingTransactionBoundary`) opens the transaction and retries it, the executor joins it, and
  the body calls only joining (`MANDATORY`) entries. Every accounting `@IdempotentMutation` is
  `SERIALIZABLE` (`AccountingIdempotentMutationRuleTests`), and the application refuses to start
  while a route declares a mode no boundary serves, or a mode other than its module's boundary's
  (`IdempotentMutationDeclarationCheck`, each boundary naming its `modulePackage`, which must be
  the package of at least one bean, #405). An exhausted
  retry answers `409` with a generic detail that names no controller or method. See ADR 0025
  (amendments #358 and #388).
- Tenant and branch context must be enforced before returning or mutating tenant data.
- Public JSON is `snake_case`; business dates use `dd-MM-yyyy`, times use `HH:mm:ss`, and
  datetimes use ISO-8601 offset format.

## Security, rate limiting, logging, audit

- Distributed rate limiting via Bucket4j + Redis (Lettuce-based, so standalone/Sentinel/
  Cluster stay options). No per-instance or in-memory-only limiting on production paths;
  rate-limit values must be configurable. See `docs/architecture/rate-limiting.md`.
- The GL account ledger's page cursor (`LedgerReportingService.accountLedger`) is **HMAC-sealed**
  and carries the running balance, so a client never supplies one, and each page seals **its own**
  snapshot (taken in the same `REPEATABLE_READ` transaction as its reads, never a fresher one), so
  a walk the ledger outran (a line recorded behind the cursor since the previous page, inside the
  window) is refused with `accounting.report_cursor_stale` and a line a page served is not. The
  key is `finaxis.accounting.ledger-cursor.secret`
  (`FINAXIS_ACCOUNTING_LEDGER_CURSOR_SECRET`): a local value in `application.yaml`, **no default in
  the `production` profile**, so production fails fast without one. A stale-cursor visibility test
  compares a row's `xmin` through `SnapshotRowVisibility`, never `xmin::text::xid8`, which drops the
  transaction-id epoch and fails open after 2^32 transactions. See
  `docs/architecture/accounting-foundation.md` ("Keyset Pagination Contract").
- Preserve request correlation via `X-Request-Id` with MDC cleanup. Never log secrets, bearer
  tokens, passwords, authorization headers, session cookies, API keys, or sensitive PII.
- Audit admin actions and all critical state-changing operations through the common audit
  service or event listeners — not scattered in controllers. A transition's record is its FSM
  row, keyed by the aggregate it acts on. A service row never repeats it; one may only add a
  fact the FSM row cannot carry (a checker marker, an approval intent, cascade counts), under its
  own action name (ADR 0031). See `docs/architecture/audit-logging.md`.
- **Accounting audit rows hold no free text** (#366, ADR 0007 amendment). `audit_event` is
  append-only, kept at least 2,555 days and read by every `audit.view` holder, accounting
  permission or not, so a narrative, reason, external reference, amount or provider detail written
  to it cannot be redacted and is exposed. Accounting builds every audit command through
  `AccountingAuditCommands`: no `reason`, `before` or `after`, metadata keys limited to its
  allow-list (identifiers, enumerations, dates, counts, `...Length`), the text left on the
  aggregate that owns it. `AccountingAuditFreeTextRuleTests` refuses any other accounting class
  that constructs an `AuditCommand` or calls an `AuditService` convenience writer, and a test of a
  new accounting audit row runs `AccountingAuditScan`. Widening the allow-list is a reviewed
  change to the class, its pinning test and the table in `docs/architecture/audit-logging.md`. A
  sub-ledger provider's reconciliation `detail` is bounded the same way (`SubledgerDetailPolicy`).
- **A configuration write records its change through `ConfigurationChangeRecorder`** (#504,
  ADR 0060 D9/W4): one row per changed column with old and new values in `configuration_change`, in
  the write's own transaction (`MANDATORY`), catalogue-sensitive values masked, never a reason. Its
  values never go to `audit_event`. Tenant settings, GL accounts and posting rules record today;
  each later configuration (packs, bindings, limits, closures) adopts it in its own issue.
- **Accounting telemetry goes through `AccountingTelemetry` only** (#53, ADR 0052). Accounting
  meters, observations and structured integrity events are written only through it, with closed
  enums: never an amount, narrative, account code, identifier or exception message.
  `AccountingObservabilityGuard` is the runtime backstop, denying any tag key outside its
  allow-list. See `docs/adr/0052-accounting-observability.md`.
- **Metrics leave the process by OTLP push only.** The `metrics` and `prometheus` actuator
  endpoints are not exposed (ADR 0052, decision 8), so no scrape endpoint is served on any replica.
- **A store that keeps `TenantDataCipher` envelopes registers a `TenantCiphertextSource`** (#505),
  or a destroy of a data-key version can strand its data. No key material (a plaintext, a data key,
  a key-encryption key or wrapped bytes) is ever logged, audited, returned or put in an exception
  message; see `docs/operations/tenant-data-keys.md`.
- The `production` profile (`SPRING_PROFILES_ACTIVE=production`) turns on browser hardening:
  CORS (explicit origins), secure/strict session cookie, HSTS + CSP, and a fail-fast
  active-organisation secret (no default). `FINAXIS_DEPLOYMENT_MARKETS` has no default either: the
  instance does not start without the countries it serves (ADR 0060 D8). The API docs (OpenAPI
  document, Scalar UI) are **off by default in production** and switched on at container start by
  `FINAXIS_API_DOCS_ENABLED=true` (document, Scalar and public access together;
  `FINAXIS_SCALAR_ENABLED` and `FINAXIS_API_DOCS_PUBLIC_ACCESS_ENABLED` set each on its own). They
  are a Spring Security gate (`finaxis.security.api-docs.*`), never a springdoc/Scalar enable flag,
  because Spring AOT freezes a property-conditioned bean at image build — see
  `docs/security/production-hardening.md`. CSRF stays disabled because auth is bearer-JWT only. See
  also `docs/security/active-organisation-context.md`.
- **A production start is refused while a seeded bootstrap identity holds an `ACTIVE` membership**
  (`finaxis.security.bootstrap-identity-check`, `FAIL` under `production`, #477; the runbook is
  `docs/security/production-hardening.md`, "Bootstrap identities"). Every new production database
  needs `WARN` for its first start.
- **The first platform administrators come from a start-up setting** (#719,
  `finaxis.security.first-platform-administrators.subjects`): new identities only, ignored once
  one has signed in, never refuses a start. `FirstPlatformAdministratorService` has no permission
  check and one caller. See `docs/security/production-hardening.md`.
- Sentry is off for local development by default; enable it via environment config elsewhere.

## Testing

**How to write and run a test so that the suite stays fast and stable is in `src/test/CLAUDE.md`;
read it before adding or changing a test.**

- Every change ships focused unit tests **and** Spring integration tests. Integration tests
  use Testcontainers (Postgres/Redis/observability) — never rely on manually running
  local infrastructure.
- Because the architecture is hexagonal, every module's public interfaces (inbound adapters
  and cross-boundary application ports) need regression-focused integration coverage. Prefer
  tests of stable external behavior over tests coupled to private implementation.
- Every new financial write path must register its durable effects as probes in
  `FinancialTransactionAtomicityFixture` and prove they commit or roll back together. See
  `docs/architecture/financial-transaction-atomicity.md` and
  `docs/adr/0018-financial-transaction-atomicity-invariant.md`. A product module's write path also
  proves `assertDuplicateAppliesOnce` there (#357): a client retry replays the journal, so the
  product's own mutation must be conditional on its durable source reference or on
  `PostingReceipt.replayed`, and a product reversal uses `PostingService.reverseInTransaction`.
  It names its `sourceModule`; a module whose balances move with its journals declares
  `JournalReversalOwner`, so no accountant reverses one alone (#554).
- Integration tests share one PostgreSQL and Grafana LGTM server per test JVM
  (`SharedTestContainers`); each Spring context still gets an empty database of its own. Each context's Flyway migrates as the server's superuser (the owner)
  and **the application under test connects as the non-owner `finaxis_app_login`** (`V42`), so the
  suite runs with production's inherited privileges (it may also `SET ROLE` to a test-only role
  that switches `session_replication_role`, which production's login role cannot). A fixture that
  needs what the application may not do (rewrite or delete a journal row, DDL,
  `session_replication_role`, a scratch database) takes the context's
  `IsolatedPostgresDatabase.ownerDsl`/`ownerDataSource` or
  `SharedTestContainers.executeAsSuperuser`, never the application's `DSLContext`. Never declare a
  PostgreSQL or Grafana container as a `@Bean` - that boots a server per context - and
  give a new backing service the same shape. See `docs/development/test-performance.md`.
- An ArchUnit rule over production code reads `ProductionClasses.all`, imported once per test JVM,
  rather than running its own `ClassFileImporter`.
- `./gradlew test` runs test JVMs sized to the machine: three for every four cores, one per 4 GB
  after 2 GB, at most four, so three on the CI runner and one on a 2-vCPU runner (`-PtestForks=N`
  overrides). A
  test that changes shared seed rows restores them after itself as well as before: which class runs
  next on a context depends on how the classes are spread over the forks.
- The tenant-segregation suite (`segregation`, #514) tries every tenant route as tenant A with
  tenant B's identifiers. A new tenant route, query parameter, request body or tenant table needs
  its `SegregationRegistry` entry (`segregation.SegregationRegistry`; the rule tests name it). A
  segregation finding on a production route is a defect to fix, never an allowlist entry
  (`docs/operations/country-deployments.md`, section 9).
- CI splits `qualityGate` into parallel jobs: static analysis, four test shards
  (`-PtestShard=i/4`, by a hash of the top-level class name) and the `Quality Gate` job, which
  verifies the coverage rules over every shard's data (`-PshardCoverage`) and fails unless every
  other job passed. Require that job. Locally `qualityGate` runs everything, as before.
- CI jobs restore dependencies from one cache, filled once per set of versions; a plugin or tool that
  resolves its own dependencies must be added to the fill
  (`docs/development/ci-dependency-cache.md`).

## Pull requests and commits

**One pull request carries exactly one conventional commit over its base.** Squash before pushing;
do not stack fix-ups, review responses or merge commits on top. A reviewer reads one commit message
that describes the whole change, and `main` keeps one commit per unit of work.

**Prefer a stack of small pull requests over one large one.** When a unit of work has internal
sequence — a design record, then the migration that transcribes it, then the adapter that uses
it — split it there and branch each pull request off the previous one, rather than shipping the
whole thing as one reviewable lump. Each branch stays small enough to review on its own terms,
a reviewer can disagree with the design before the SQL exists, and a defect found late is
re-pushed to one branch instead of unpicked from a monolith. Branch off `main` only for the base
of the stack. Merge bottom-up, and rebase the rest of the stack after each merge.

Consequences worth stating, because they are where this rule is usually broken:

- Review feedback is folded into the existing commit by amending, not added as a follow-up commit.
  The history of *how* the change evolved belongs in the pull request conversation, not in `main`.
- A stacked pull request rebases onto its base rather than merging it, so the chain stays linear
  and each pull request's diff shows only its own work.
- Because rebasing rewrites history, push with `--force-with-lease`, never a bare `--force`: a
  concurrent change is then rejected rather than silently discarded.
- Every branch in a stack must compile and pass `./gradlew qualityGate` **on its own base**. Green
  at the top of a stack says nothing about the branches below it, and a branch can pass while
  asserting something that is not yet true of itself — a module listed as current before its
  descriptor exists, or a constant sized for a later branch.

## Static analysis & quality gates

**While working on a task, run scoped tests, not the whole suite:** the tests you added or
amended, the existing tests that cover the production code you touched, and the architecture tests
(ArchUnit, Spring Modulith `verify()` and the repository's `*RuleTests`). Run them with
`./gradlew test --tests <pattern>`. **Always run static analysis and linting locally**
(`./gradlew staticAnalysis`), after every task and before every push. The full suite runs once per
pull request, before it is pushed, never once per task.

**`./gradlew qualityGate` must pass locally before any push**, once per pull request. Not after,
and not "CI will tell me": a red pipeline costs a full cycle and a reviewer's attention to learn
something the same command answers in about fifteen minutes on the machine that made the change.
Push only once it comes back clean.

That gate runs the Testcontainers suites, so **the Docker daemon has to be up**. If `docker ps`
fails with a missing socket, start it (`dockerd` in the background, or the platform's service
manager) and wait for `docker ps` to answer before running the gate. A sandbox that ships the
Docker client with no running daemon looks exactly like a machine without Docker; check for the
daemon rather than assuming. Substituting an embedded database for the real containers is a last
resort, tells you less, and must be said out loud in the change if it happens.

Run before pushing a pull request. Shortcut: `./gradlew qualityGate` (staticAnalysis + check +
both JaCoCo verifications + `bootJar`). Individually: `spotlessCheck`, `ktlintCheck`, `detekt`,
`checkstyleMain checkstyleTest`, `pmdMain pmdTest`, `spotbugsMain spotbugsTest`, `test`.

- Kotlin: Spotless (formatter), ktlint (via Spotless), Detekt (all rules, zero findings, KDoc
  required on public production classes/functions).
- Java: Checkstyle, PMD, SpotBugs, Error Prone, tests.
- Architecture-sensitive changes: ArchUnit **and** Spring Modulith verification must pass.
- Max line length 100 across Kotlin/Java/Gradle/YAML/XML/Markdown where feasible.
- Prefer cleanup over suppressions; keep any unavoidable suppression narrow and explained.
- Do not bypass, disable, weaken, or suppress these checks without documenting why.
- **A compiler or Gradle warning is unacceptable in production code, and in test code, unless the
  owner has explicitly allowed it.** Kotlin, Java and Gradle (deprecations included) must report
  none; fix the cause instead of suppressing it. A warning the owner explicitly allows gets the
  narrowest `@Suppress`, with the reason beside it. The build cache hides compiler warnings, so
  check with `--rerun-tasks --no-build-cache --warning-mode all`.
- See `docs/development/static-analysis.md`.

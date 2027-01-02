# BIAN service landscape map

> BIAN is a semantic reference architecture for Finaxis, not a deployment blueprint. It supplies
> vocabulary and a capability checklist. It does not dictate deployment topology, package
> structure, transport shape, or database schema. See
> [ADR 0017](../adr/0017-bian-semantic-reference-architecture.md).

Sources verified on: 2026-08-31.

## Scope and non-goals

### What this document decides

- Which BIAN Service Domain each Finaxis module maps to, and how faithfully.
- Where a Finaxis boundary is deliberately platform-specific and has no Service Domain.
- Which BIAN vocabulary Finaxis borrows for cross-module ports and events.
- Which BIAN semantics Finaxis deliberately rejects, and why.

### What this document does not decide

- **It does not split Finaxis into services.** A BIAN Service Domain is a capability, not a
  deployable. Finaxis remains one Spring Modulith deployable.
- It creates no schema, no migration, and no production Kotlin.
- It does not constrain the accounting design records, which are owned by issue #30.

## BIAN release used

### Version and access

**BIAN Service Landscape 14.0**, released February 2026. Metrics taken from the v14.0.0 release
notes (a directly downloadable PDF, no registration):

| Release | Service Domains | Business Domains | Business Capabilities | Semantic APIs |
| --- | --- | --- | --- | --- |
| v11.0 | 326 | 38 | 568 | 249 |
| v12.0 | 327 | 38 | 582 | 250 |
| v13.0 | 327 | 38 | 586 | 249 |
| **v14.0** | **322** | **38** | **586** | **242** |

The Service Domain count **fell** from 327 to 322 in v14.0, consistent with the release notes
describing Service Domain renaming, removal and addition, particularly in the Payments area.

Two cautions on this figure. Secondary sources circulate "340 Service Domains" for v14.0; nothing
in the primary material supports it. BIAN's own release-history page also states a different
count for v11.0 than the release-notes metrics table does. Where they disagree, this document
follows the release-notes metrics table, because it is versioned, dated and directly downloadable.
Quote a Service Domain count only from that table.

### Publicly reachable sources

| Source | Status | Provides |
| --- | --- | --- |
| `https://bian.org/deliverables/service-landscape/` | 200 HTML | Release history and portal access form |
| `https://bian.org/wp-content/uploads/2026/02/BIAN-v14.0-Release-Notes-v1.0_-Final-Version.pdf` | 200 PDF | The metrics table above; v14.0 change summary |
| `https://raw.githubusercontent.com/bian-official/public/master/release14.0.0/semantic-apis/asyncapi-3.x/yamls/<ServiceDomain>.yaml` | 200 | Per-Service-Domain v14.0.0 definitions, one file each |
| `https://raw.githubusercontent.com/bianapis/wave1/master/sd-<service-domain>.yaml` | 200 | Older narrative prose ("Service Domain Role", "General comment") that v14 no longer carries |

The `bian-official/public` repository publishes the v14.0.0 Service Domain definitions without
registration. It is the evidence base for every quotation below.

### Sources that are not machine-fetchable

- The Service Landscape **portal** requires registration via an access form.
- `https://bian.org/servicelandscape-11-0-0/object_41.html?object=43420` — the URL cited in issue
  #28 — is JavaScript-rendered and returns an empty `InSite` shell to any non-browser fetch. It is
  not usable as an evidence source and is not cited as one.

### Re-verification trigger

Re-verify this mapping when any of the following occurs, whichever is first:

1. BIAN publishes a release above 14.0 (check the release history page above).
2. A new `release*` directory appears in `bian-official/public`.
3. Finaxis adds a new `@ApplicationModule` carrying financial capability.
4. Twelve months elapse from the "Sources verified on" date at the top of this document.

On re-verification, bump that date. It is the only place the freshness of this document is
recorded.

## How Finaxis uses BIAN

### Mapping levels

A BIAN Service Domain maps onto **at most** one of these, never onto a deployable:

| Level | Meaning |
| --- | --- |
| Module | A Spring Modulith `@ApplicationModule`, e.g. `accounting` |
| Package | A package inside a module |
| Named interface | A `@NamedInterface` other modules may consume, e.g. `accounting::posting` |

### Adoption qualifiers

Every mapping carries exactly one qualifier:

| Qualifier | Meaning |
| --- | --- |
| `adopted` | Finaxis takes the BIAN semantic essentially as written |
| `adapted` | Finaxis takes the concept but changes timing, scope or guarantees; the change is recorded in the deviation register |
| `deviates` | Finaxis rejects the BIAN semantic outright; recorded in the deviation register |
| `none` | No Service Domain applies; the boundary is platform-specific |

### The modular-monolith constraint

Finaxis is one deployable. The reason is the ledger invariant, not convenience: a balance-affecting
product transaction must commit its business effect, its subsidiary-ledger effect and its
general-ledger posting **in one PostgreSQL transaction**. Splitting product fulfilment from
accounting across a network boundary would make that guarantee impossible to hold, and would
replace it with eventual reconciliation — which is precisely the property this platform refuses.
Changing deployment topology therefore requires an ADR that supersedes ADR 0017.

## Capability landscape

### Current modules

`accounting`, `iam`, `lifecycle`, `member`, `notifications`, `payments` (see
[below](#payments)), `deposits` (see [below](#deposits)), `lending` (see [below](#lending)),
`creditrisk` (see [below](#creditrisk)),
`regulatory`, `shares`, `common`, `config`, `jooq`.

### Planned modules

Billing/fees and financial statements as the product phases land.

The remaining `regulatory` work (epic #501, E0; the module itself is current, see above): tenant
binding and the `RegulatoryPolicy` port every product module reads market rules through, in
#506-#513; see [ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md) and
[its mapping](#regulatory).

### Capability and context diagram

```mermaid
flowchart TB
  subgraph deployable["One Spring Modulith deployable - no service-per-Service-Domain split"]
    direction TB

    subgraph found["Platform foundation"]
      iam["iam<br/>BIAN: Party Authentication,<br/>Party Lifecycle Management (adapted),<br/>Party Reference Data Directory"]
      lifecycle["lifecycle<br/>BIAN: none - platform-specific<br/>tenant and branch FSMs, business date"]
      notifications["notifications<br/>BIAN: Contact Handler (adapted)"]
      regulatory["regulatory<br/>BIAN: Regulatory Compliance (adapted)<br/>market packs"]
      common["common (no @ApplicationModule)<br/>BIAN: none - cross-cutting"]
      jooq["jooq (OPEN)<br/>BIAN: none - generated metadata"]
    end

    subgraph kernel["Accounting kernel - issue 31"]
      accounting["accounting<br/>BIAN: Financial Accounting (adapted)<br/>GL journal is the real-time record"]
    end

    subgraph planned["Planned product modules - not yet built"]
      member["member<br/>BIAN: Party Reference Data Directory,<br/>Party Lifecycle Management"]
      deposits["deposits<br/>BIAN: Savings Account,<br/>Term Deposit (adapted)"]
      shares["shares<br/>BIAN: Position Keeping,<br/>Corporate Action (adapted)"]
      lending["lending<br/>BIAN: Consumer Loan,<br/>Loan (adapted)"]
      payments["payments<br/>BIAN: Payment Order Initiation,<br/>Branch Currency Management,<br/>Account Reconciliation,<br/>Cheque Processing (adapted)"]
      billing["billing<br/>BIAN: Customer Billing"]
      recon["reconciliation<br/>BIAN: none - GL-to-subledger proofs"]
      statements["statements<br/>BIAN: Financial Statement Assessment"]
    end
  end

  member -->|accounting::posting| accounting
  deposits -->|accounting::posting| accounting
  shares -->|accounting::posting| accounting
  lending -->|accounting::posting| accounting
  payments -->|accounting::posting| accounting
  billing -->|accounting::posting| accounting
  recon -->|accounting::posting| accounting
  statements -->|accounting::posting| accounting

  iam -. implements AccountingPermissionGuard .-> accounting
  lifecycle -. implements AccountingBusinessDateLookup .-> accounting
  lifecycle -. implements AccountingTenantLookup .-> accounting
  iam -. implements PermissionGuard .-> lifecycle
  lifecycle -->|notifications::email| notifications

  accounting -->|common::application, audit, context, id| common
```

Two things the diagram asserts:

- **Solid arrows are consumer to provider public API. Dotted arrows are inverted ports**: the
  consumer declares the interface and the provider ships the adapter, listing the consumer in its
  own `allowedDependencies`. That is why `iam` depends on `lifecycle` and no module depends on
  `iam`.
- Every node is inside the single deployable. This is a **capability** map, not a topology map.

## Module mappings

### iam

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Party Authentication, Party Lifecycle Management, Party Reference Data Directory |
| Qualifier | adapted (partial) |

Keycloak authenticates; Finaxis authorizes. BIAN models party identity and lifecycle, but has no
permission-code RBAC model, no multi-tenant membership concept, and no active-organisation request
context. Those parts of `iam` are platform-specific and are not claimed as BIAN coverage.

### lifecycle

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | **none** |
| Qualifier | none — platform-specific |

Tenant, branch, user and membership state machines, tenant provisioning, and the controlled
business date with its close-of-business cycle. The nearest BIAN neighbours are
`Branch Location Operations` (which covers branch estate management, not tenant lifecycle) and
`Corporate Treasury` (which is adjacent to calendar concerns but is not a business-date authority).
Neither covers SaaS tenant lifecycle, so this module is explicitly **not** a Service Domain.

### notifications

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Contact Handler |
| Qualifier | adapted |

BIAN models multi-channel customer contact. Finaxis implements outbound transactional messages
only: email driven by the outbox and JobRunr, and the member message templates (SMS and email,
#536), sent through `MemberMessaging`.

### common

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | **none** |
| Qualifier | none — not a boundary |

Cross-cutting infrastructure. Has no `@ApplicationModule` and is addressed only as
`common::<named-interface>`.

### config

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | **none** |
| Qualifier | none — not a boundary |

Infrastructure wiring, deliberately without an `@ApplicationModule`.

### jooq

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | **none** |
| Qualifier | none — not a boundary |

Generated PostgreSQL schema metadata, declared `Type.OPEN`.

### accounting

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Financial Accounting |
| Qualifier | **adapted** |

The accounting semantic anchor. See the next two sections.

### regulatory

Declared by #503 (epic #501, [ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md)): the
module descriptor, the pack schema (`V59`) and its stores. The lifecycle, catalogue, policy port,
seeded packs, bindings and routes follow in #506 and #509-#513.

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Regulatory Compliance |
| Qualifier | **adapted** |
| BIAN source URL and fetch date | `https://raw.githubusercontent.com/bian-official/public/master/release14.0.0/semantic-apis/asyncapi-3.x/yamls/RegulatoryCompliance.yaml`, HTTP 200, 2026-12-17 |
| Accounting relationship | none: it posts nothing; accounting and the product modules read it |
| Tenant scoping | Packs are global platform reference data (ADR 0060 D1); a tenant's binding is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Regulatory Compliance (adapted)` |

BIAN v14.0.0 describes the Service Domain as one that "provides a service to interpret regulatory
requirements, provide guidance and define and implement a portfolio of regulatory compliance tests
across all appropriate bank activities". Finaxis **adapts** it: the module holds the interpreted
requirements as versioned, cited parameters per market, regulator and licence class (a pack) and
serves them to other modules through one read port, `RegulatoryPolicy`; it does not run compliance
tests of its own. The epic's platform controls (the configuration change log and per-tenant keys in
`common`, the business calendar in `lifecycle`, authority limits in `iam`, ADR 0060 D13) are not
part of this module and keep their own modules' mappings.

### member

Declared by #532 (epic #530, [ADR 0062](../adr/0062-member-register-kyc-and-lifecycle.md)): the
module descriptor, the register schema (`V76`), the member state machine and the member number. KYC,
the application workflow and the rest of the lifecycle follow in #533-#550.

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Party Reference Data Directory; Party Lifecycle Management |
| Qualifier | **adapted** |
| Accounting relationship | admission posts the entrance fee (#544) through `accounting::posting` |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Party Reference Data Directory (adapted), Party Lifecycle Management (adapted)` |

A SACCO member is customer and owner at once. Finaxis **adapts** both Service Domains: the module
keeps the party's reference data and its lifecycle from application to exit, with the SACCO's own
number, identifiers and statuses, and serves other modules through ports.

### shares

Declared by #553 (epic #551, [ADR 0064](../adr/0064-member-share-capital-and-dividends.md)): the
module descriptor and the share products with their versioned terms (`V101`). #554 adds the share
accounts, movements and reversals (`V102`), and #555 the payment route and the port
`ShareContributions`. #556 adds transfers between members (`V103`) and #557 the proof of the share
capital and its opening balances (`V104`). #558 adds offsets
against a loan (`V105`, the port `ShareOffsets`). #559 drafts and
computes dividends (`V106`). #560 lists and reminds the members behind with their compulsory shares
(`V107`, message templates). #562 approves, posts and reverses
dividends (`V108`), and #564 pays them out, with the port `DividendPayout`. #561
holds a member's exit until their shares are transferred or set off. #563 loads
members' opening shares from a file.

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Position Keeping; Corporate Action |
| Qualifier | **adapted** |
| Accounting relationship | A product names an approved account mapping set, and every share movement is a journal posted through `accounting::posting` |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Position Keeping (adapted), Corporate Action (adapted)` |

BIAN has no domain for a member's equity in the society (FX-DEV-006). Finaxis **adapts** Position
Keeping to the member's share position and Corporate Action to the dividend on it.

### payments

Designed by #567 (epic #566, [ADR 0067](../adr/0067-payments-teller-and-check-off.md)) and declared
by #568, which adds the file profiles and the settlement accounts (`V113`). #570 adds the tills, their
sessions and the cash transfers between them (`V114`): Branch Currency Management. #571 adds the bank
and mobile-money statements (`V115`): Account Reconciliation. #572 adds the payouts and their batch
files (`V116`): Payment Order Initiation. #573 adds the receipts and the money held for members
(`V117`), and #575 the deduction schedules of employers (`V118`). #576 moves money between vaults, banks and
floats, and #577 keeps the money whose owner is not known (`V119`). #578 lets tellers take and
pay members' cash (`V120`). #579 matches statements with the books and keeps what does not agree
(`V121`), and #580 keeps the cheques until the bank has them (`V122`): Cheque Processing. #581
credits members from an employer's payment (`V123`). #582 adds
the day-end checks (`V124`) and #583 the cut-over to receipts.

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Payment Order Initiation; Branch Currency Management; Account Reconciliation; Cheque Processing |
| Qualifier | **adapted** |
| Accounting relationship | Every receipt, payout, cash movement and transfer is a journal posted through `accounting::posting`, by way of clearing accounts |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Payment Order Initiation (adapted), Branch Currency Management (adapted), Account Reconciliation (adapted), Cheque Processing (adapted)` |

Tills, treasury, channel reconciliation and check-off are one module, not four: they share one
receipt and one clearing account. BIAN has no domain for payroll check-off.

### deposits

Epic #585, [ADR 0068](../adr/0068-member-deposits-and-savings.md). Partly built: the products and
their terms (#587) and the accounts with their movements (#588); interest follows.

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Savings Account; Term Deposit |
| Qualifier | **adapted** |
| Accounting relationship | Every movement and every day's interest is a journal posted through `accounting::posting`; each family has its own control account |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Savings Account (adapted), Term Deposit (adapted)` |

BOSA deposits and FOSA savings are one module: they share one engine and differ by product family.
BIAN has no domain for a deposit that backs loans and cannot be withdrawn. No current account is
offered.

### lending

Epic #603, [ADR 0069](../adr/0069-lending.md). Partly built: approval policies, the insider register
and core capital (#606), loan products (#605), applications (#608), loan accounts (#609), their
payout (#610), their repayment (#611), their daily interest (#612), their penalties and waivers
(#614), their top-ups and new schedules (#615), the messages about them (#617), and the loans that
ran in the old books (#618).

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Consumer Loan; Loan |
| Qualifier | **adapted** |
| Accounting relationship | Every movement and every day's interest is a journal posted through `accounting::posting`; principal and accrued interest are control accounts |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Consumer Loan (adapted), Loan (adapted)` |

BIAN has no domain for a loan to a member that is backed by their own deposits and decided by a
committee of members.

### creditrisk

Epic #621, [ADR 0070](../adr/0070-credit-risk.md). Declared by #623 with its two control accounts;
the members who
guarantee a loan are built (#625).

| Field | Value |
| --- | --- |
| BIAN Service Domain(s) | Collateral Asset Administration; Collections |
| Qualifier | **adapted** |
| Accounting relationship | Suspended interest, provisions and recoveries after a write-off are journals posted through `accounting::posting`; the allowance and the interest in suspense are control accounts |
| Tenant scoping | Every row is tenant-scoped |
| `package-info.java` BIAN line | `BIAN: Collateral Asset Administration (adapted), Collections (adapted)` |

A guarantee backed by another member's deposits has no domain of its own in BIAN.

## Accounting semantic anchor: BIAN Financial Accounting

### BIAN definition, quoted

From `release14.0.0/semantic-apis/asyncapi-3.x/yamls/FinancialAccounting.yaml`, `info.version:
14.0.0`:

> The Financial Accounting Service Domain takes in financial facts and based on these, creates
> accounting instructions that will update the general ledger and sub ledger accounts

Its control record is `FinancialBookingLog` (channels `FinancialBookingLog/Created` and
`/Updated`); its behaviour qualifier is `LedgerPosting` (channels `LedgerPosting/Created` and
`/Updated`).

The older narrative form (`bianapis/wave1/sd-financial-accounting.yaml`) adds that the domain
covers "double entry ledgers and can include multiple levels of consolidation (sub-ledgers)" and
that accounts "conform to the bank's chart of accounts".

### Finaxis mapping

The `accounting` module maps to `Financial Accounting`. The BIAN control record and behaviour
qualifier map onto Finaxis concepts as follows:

| BIAN | Finaxis |
| --- | --- |
| financial fact | posting intent carried in a `PostFinancialFactsCommand` |
| accounting instruction | `posting_request`, persisted as durable lineage |
| `FinancialBookingLog` entry | `journal_entry` |
| `LedgerPosting` | `journal_line` |
| chart of accounts | `gl_account` |
| levels of consolidation (sub-ledgers) | control accounts plus product-owned subsidiary ledgers |

### What Finaxis adopts

The **fact-in, instruction-out** semantic. Product modules state what economically happened;
accounting decides which accounts move and by how much. Product modules never choose GL accounts
and never write accounting persistence.

### What Finaxis adapts

The **timing**. BIAN's phrasing ("creates accounting instructions that *will* update the general
ledger") admits a downstream, deferred or batched update. Finaxis does not. The posting is
synchronous and commits in the same PostgreSQL transaction as the source-domain mutation and the
subsidiary-ledger effect. There is no interval in which a business fact exists and the ledger does
not know about it.

## BIAN Position Keeping evaluation

### BIAN definition, quoted

From `release14.0.0/semantic-apis/asyncapi-3.x/yamls/PositionKeeping.yaml`, `info.version:
14.0.0`:

> This service domain maintains a log of monetary or value transactions and entitlements log posted
> to product facilities. Reconciled financial transactions are subsequently used for posting to the
> accounting systems.

The older narrative form (`bianapis/wave1/sd-position-keeping.yaml`) is more explicit:

> Any product fulfillment domain, current account, savings account, credit card, etc, delegates
> transaction posting/track to the Position Keeping service domain.

> Position Keeping is the service domain that maintains transaction journals for a wide range of
> bank activities - product fulfillment in particular. It keeps a record of all debit and credit
> entries to the position.

### Why Finaxis does not create a Position Keeping boundary

Finaxis adopts the **shape** — product-level transaction journals that track debit and credit
entries against a position — and rejects the **sequencing**. Creating a `positionkeeping` module
would institutionalise the very staging-then-reconcile flow the platform refuses.

### Where subsidiary-ledger positions live

In the **product module that owns them**. A savings position belongs to `deposits`, a loan
position to `lending`, a share position to `shares`. Accounting owns the general ledger and nothing
else. Product modules never write accounting persistence, and accounting holds no foreign key into a
product-owned table.

### Real-time journal versus interval booking

BIAN's Position Keeping is a transaction journal that product fulfilment domains delegate posting
to, whose "reconciled financial transactions are subsequently used for posting to the accounting
systems". **Finaxis rejects that sequencing.** The Finaxis general-ledger journal is written
synchronously, inside the same PostgreSQL transaction as the source-domain mutation and the product
subsidiary-ledger effect. There is no window in which a position exists that the ledger does not
know about, and there is no reconciliation step that promotes positions into the ledger.

Interval and summary bookings — daily rollups, period aggregates, current-balance caches — are
**derived optimisations** built from immutable journal lines. They are never the only source of
truth and must be fully reconstructable by replaying the journal. **Any design that makes a rollup
authoritative is a defect, not a variation.**

### Derived balances and rollups are projections

Every balance, every rollup and every reporting aggregate is a projection over immutable journal
lines, and every one of them must ship with the deterministic query that rebuilds it. Reconciliation
runs prove the projection matches the journal; when they disagree, the journal wins.

## Deviation register

| ID | BIAN position | Finaxis position | Driver | Enforced by |
| --- | --- | --- | --- | --- |
| FX-DEV-001 | Positions are kept by Position Keeping, reconciled, then posted to accounting | Source mutation, subsidiary-ledger effect and GL journal commit in one PostgreSQL transaction | Transactional guarantee | Issue #29 atomicity tests; issue #41 posting engine |
| FX-DEV-002 | Service Domains are candidate deployable services | One Spring Modulith deployable; a Service Domain maps to a module, package or named interface | Ledger invariant, operability | ADR 0017 and review. `ModulithArchitectureTest` verifies the module graph *within* the single application; it cannot see a second application, subproject or deployment artifact, so it does not enforce the one-deployable count |
| FX-DEV-003 | Service Operation verbs and control-record ids form the API | Finaxis uses `<Verb><Thing>Command` and `<Thing>Store\|Queries\|Lookup\|Gateway`, with REST under `/api/v1` | API governance, readability | `docs/architecture/api-governance.md`, review |
| FX-DEV-004 | Single-bank model with no tenant concept | Every accounting fact is organisation-scoped and branch-aware | Multi-tenant SACCO SaaS | Schema composite foreign keys, application-layer tenant filtering |
| FX-DEV-005 | Financial Accounting creates accounting instructions that *will* update the ledgers, which admits downstream, deferred or batched posting (it does not mandate asynchronous receipt) | Product modules call the accounting public API synchronously; no asynchronous GL reconstruction after commit | Correctness, audit | Issue #41 acceptance criteria; messaging architecture rules |
| FX-DEV-006 | No shares or member-equity Service Domain exists | SACCO share capital is a first-class Finaxis capability. Module `shares` adapts Position Keeping (the share position) and Corporate Action (dividends); neither covers member equity as such | SACCO requirement | [ADR 0064](../adr/0064-member-share-capital-and-dividends.md), S13 |
| FX-DEV-007 | BIAN offers no maker-checker primitive | Privileged accounting operations require maker-checker with a persisted checker identity | SACCO and core-banking control | Issue #30 invariants; issue #34 policy |

## Mapping template for new financial capabilities

### When to use it

Required for every new `@ApplicationModule` carrying financial capability. Encouraged, but not
required, for non-financial modules. The filled-in template becomes that module's
`## Module mappings` subsection in this document, and its first line becomes the module's `BIAN:`
Javadoc line.

### Template fields

```
### <finaxis module name>

- Finaxis capability:
- Owning Spring Modulith module:
- Public named interface(s) other modules consume:
- BIAN Service Domain(s):                    (exact v14.0.0 name, or `none`)
- BIAN source URL and fetch date:
- Adoption qualifier:                        adopted | adapted | deviates | none
- BIAN control record / asset type:
- BIAN behaviour qualifiers considered:
- What Finaxis adopts:
- What Finaxis adapts, and why:
- What Finaxis rejects, and why:
- Deviation register IDs raised:             FX-DEV-xxx
- Accounting relationship:                   posts via `accounting::posting` | none
- Subsidiary-ledger / position ownership:    owning module | none
- Transaction participation:                 same PostgreSQL transaction as GL posting? yes/no + why
- Tenant and branch scoping:
- Cross-module ports declared by this module:
- Cross-module ports this module implements for others:
- Outbox events published (class, handler id):
- `package-info.java` BIAN line (verbatim):
```

Before filling in the `BIAN Service Domain(s)` field, **verify the name resolves**. Each Service
Domain is one file:

```bash
base=https://raw.githubusercontent.com/bian-official/public/master/release14.0.0/semantic-apis/asyncapi-3.x/yamls
curl -sS -o /dev/null -w "%{http_code}\n" -L "$base/<PascalCaseName>.yaml"
```

Names verified to exist in v14.0.0 (2026-08-31): `FinancialAccounting`, `PositionKeeping`,
`PartyAuthentication`, `PartyLifecycleManagement`, `PartyReferenceDataDirectory`,
`CustomerRelationshipManagement`, `CustomerAgreement`, `CustomerPosition`, `CurrentAccount`,
`SavingsAccount`, `TermDeposit`, `ConsumerLoan`, `CorporateLoan`, `PaymentOrderInitiation`,
`BranchCurrencyManagement`, `BranchLocationOperations`, `CustomerBilling`, `ProductDirectory`,
`FinancialStatementAssessment`, `FinancialInstrumentValuation`, `RegulatoryReporting`,
`ContactHandler`, `CorporateTreasury`. Verified on 2026-12-23: `CorporateAction`. Verified on
2026-12-26: `AccountReconciliation`, `ChequeProcessing`. Verified again on 2026-12-27:
`SavingsAccount`, `TermDeposit`. Verified on 2026-12-30: `ConsumerLoan`, `Loan`.

Names verified **not** to exist in v14.0.0 — do not invent them: `TellerOperations`,
`CashManagement`, `CashHandling`, `FinancialStatements`, `FinancialControl`, `SubLedgerAccounting`,
`LedgerAccounting`, `ManagementAccounting`, `ShareCapital`, `MemberEquity`, `Reconciliation`,
`LoanArrangement`, `PaymentInitiation`, `PaymentOrder`, `PaymentExecution`.

Teller/cash and member equity therefore have **no** direct v14.0.0 Service Domain. Record them as
`BIAN: none — nearest is <X>`, or name the published domain they adapt (as `shares` does, see
FX-DEV-006), rather than guessing a name.

### Worked example: accounting

```
### accounting

- Finaxis capability: general ledger, chart of accounts, fiscal calendar, posting rules
- Owning Spring Modulith module: accounting
- Public named interface(s): accounting::posting, accounting::domain
- BIAN Service Domain(s): Financial Accounting
- BIAN source URL and fetch date:
  raw.githubusercontent.com/bian-official/public/master/release14.0.0/semantic-apis/
  asyncapi-3.x/yamls/FinancialAccounting.yaml, 2026-08-31
- Adoption qualifier: adapted
- BIAN control record / asset type: FinancialBookingLog
- BIAN behaviour qualifiers considered: LedgerPosting
- What Finaxis adopts: the fact-in, instruction-out semantic
- What Finaxis adapts, and why: posting is synchronous and in-transaction, not downstream
- What Finaxis rejects, and why: BIAN Service Operation verbs and payload schemas in the domain
  model; they would leak transport shape into the ledger contract
- Deviation register IDs raised: FX-DEV-001, FX-DEV-005
- Accounting relationship: owns the general ledger; other modules post via accounting::posting
- Subsidiary-ledger / position ownership: none - product modules own their positions
- Transaction participation: yes - the GL posting commits with the caller's transaction
- Tenant and branch scoping: every accounting row carries organisation_id; branch is a posting
  dimension
- Cross-module ports declared: AccountingPermissionGuard, AccountingBusinessDateLookup,
  AccountingTenantLookup
- Cross-module ports implemented for others: none
- Outbox events published: none yet
- package-info.java BIAN line: BIAN: Financial Accounting (adapted) - see
  docs/architecture/bian-service-landscape.md
```

## Naming guidance for ports and events

### Nouns Finaxis borrows from BIAN

*Financial fact*, *posting*, *ledger*, *sub-ledger*, *position*, *chart of accounts*, *control
account*. These improve semantic consistency at no cost.

### BIAN shapes Finaxis does not import

- **Service Operation verbs** — `Initiate`, `Update`, `Retrieve`, `Execute`, `Request`, `Exchange`,
  `Control`.
- **Control-record identifiers** as API or type names.
- **Behaviour-qualifier URL segments** such as `/PositionKeeping/Initiate`.
- **BIAN and ISO 20022 payload schemas** in `domain` or `application` code.

If a BIAN-shaped external API is ever required, it is an **inbound adapter** with its own DTOs,
never the domain contract.

### Port naming rules

BIAN supplies the noun; the repository supplies the suffix (`Store`, `Queries`, `Lookup`,
`Gateway`, `Repository`).

| Write this | Not this |
| --- | --- |
| `AccountingBusinessDateLookup` | `BusinessDateControlRecordRetrieve` |
| `PostingService` | `FinancialAccountingServiceDomain` |
| `PostFinancialFactsCommand` | `InitiateFinancialBookingLog` |

### Event naming rules

An event is a class named for what happened (`MembershipActivated`) and its handler id is
`<module>.<action>` (`lifecycle.welcome-member`), never a BIAN channel name such as
`FinancialBookingLog/Created`.

## Glossary: Finaxis term to BIAN term

| Finaxis term | BIAN term | Relationship | Note |
| --- | --- | --- | --- |
| organisation / tenant | (none) | Finaxis-only | BIAN models one bank; Finaxis is multi-tenant SaaS |
| branch | Branch Location | partial | `Branch Location Operations` covers estate management, not accounting scope |
| business date / COB | (none) | Finaxis-only | Controlled, optimistically locked, tenant-scoped; owned by `lifecycle` |
| actor / permission code | (none) | Finaxis-only | BIAN has no runtime authorization model |
| posting intent | financial fact | adapted | Carried synchronously in a command |
| posting request | accounting instruction | adapted | Persisted as durable lineage |
| journal entry | Financial Booking Log entry | adapted | Immutable and real-time in Finaxis |
| journal line | Ledger Posting | adapted | BIAN behaviour qualifier |
| GL account | financial account / chart of accounts | adopted | Same concept |
| sub-ledger / product position | Financial Position Log | shape adopted, sequencing rejected | See FX-DEV-001 |
| control account | level of consolidation | adapted | BIAN speaks of "multiple levels of consolidation" |
| derived balance / rollup | (none) | Finaxis-only | Explicitly a projection, never authoritative |
| reversal | (none explicit) | Finaxis-only | No update or delete of posted history |
| fiscal period | (none explicit) | Finaxis-only | Open and closed period gating for posting |
| share account | Financial Position Log | adapted | SACCO share capital; see FX-DEV-006 |
| member | Party (Reference Data Directory) | adapted | A SACCO member is customer *and* owner |
| outbox event | BIAN event channel | shape rejected | Finaxis uses a class per event, handled in the process |

## Enforcement

### The `BIAN:` module documentation convention

Every `@ApplicationModule` `package-info.java` must carry a line in its Javadoc beginning `BIAN:`,
either naming the Service Domain(s) with an `(adopted)` or `(adapted)` qualifier, or reading
`BIAN: none —` followed by why the boundary is platform-specific. This is a canonical repository
rule, recorded in `CLAUDE.md`.

### Architecture test

`BianModuleMappingTests` enforces three things:

1. The module descriptors are actually discovered, so a path typo cannot make the suite vacuous.
2. Every `@ApplicationModule` descriptor carries a `BIAN:` line.
3. Every module directory name has a matching `### <module>` section in this document.

The third rule ties code and documentation together in both directions: a new module cannot merge
without a section here, and a renamed module breaks the test until this document is updated.

### Adding a new financial module

1. Fill in the mapping template, verifying the Service Domain name resolves.
2. Add the filled template as a `### <module>` section under **Module mappings**.
3. Put the `BIAN:` line in the module's `package-info.java` Javadoc.
4. Raise any new deviations in the register with a fresh `FX-DEV-xxx` id.
5. Run `./gradlew test --tests '*BianModuleMappingTests*'`.

## Related documents

- [ADR 0017: BIAN as semantic reference architecture](../adr/0017-bian-semantic-reference-architecture.md)
- [ADR 0008: Namastack-only transactional outbox](../adr/0008-transactional-outbox-over-direct-amqp.md)
- [API governance](api-governance.md)
- [Foundation schema](../database/foundation-schema.md)

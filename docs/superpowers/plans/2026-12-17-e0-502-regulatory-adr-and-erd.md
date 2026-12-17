# E0.1 ADR 0060 and Regulatory ERD (#502) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Lock the E0 (regulatory foundation, epic #501) design before any code: record decisions
D1-D13 and workflows W1-W7 as ADR 0060, and the ten-table ERD as the design authority every E0
migration transcribes.

**Architecture:** Documentation only. Two new documents (`docs/adr/0060-...`,
`docs/database/regulatory-erd.md`) and two small edits (`CLAUDE.md`, the BIAN landscape).

**Tech Stack:** Markdown, Mermaid. Nothing compiled.

**Spec:** GitHub epic #501 (decisions D1-D13, workflows W1-W7, ERD, sub-issue table) and sub-issue
#502. Fetch both with `gh api repos/kevogaba/finaxis-platform/issues/501` and `.../502`. The epic
text is binding: it was signed off by the owner on 2026-12-17.

## Global Constraints

- **ZERO migrations, ZERO production or test code.** `git diff --name-only` shows only `.md` files
  (plus this plan).
- **Baseline is stale in the epic.** The epic says `V1`-`V56` and ADRs to 0059. Verified on `main`
  `d5335c7`: migrations reach `V58`, ADRs reach 0059, so **0060 is the next ADR and the first E0
  migration is `V59` or later**. The ERD must say "next free at implementation time; check
  `db/migration`", never fix numbers.
- **Do not change D1-D13 or W1-W7.** Record them as signed off. If something in them is
  inconsistent or underspecified, record it under "Owner questions" with options and a
  recommendation; do not silently resolve it.
- **No invented legal figures (the E0 rule "figures are confirmed, not assumed").** Every value in
  the catalogue list carries an instrument, a regulation number and a status of exactly one of
  `VERIFIED` (you read the text and quote the clause and the URL you read it from),
  `UNVERIFIED` (the figure is believed but not read from source this session) or `GAP` (unknown).
  A value you cannot read from a primary source is `UNVERIFIED` or `GAP`, never `VERIFIED`. Never
  fill a gap with a plausible number. The owner signs off every value before #511 seeds it.
- **Reachable sources.** `new.kenyalaw.org` is reachable; `tcdc.go.tz` and `sasra.go.ke` are blocked
  by the network proxy. Try the Kenya Law consolidated texts of LN 95 of 2010 and LN 82 of 2020
  first. Record what could not be fetched under "What could not be verified".
- **ADR shape follows ADR 0059** (`Status`, `Context`, `Decision`, `Owner questions`,
  `Assumptions`, `What could not be verified`, `The pull requests`, `Consequences`,
  `Implementation notes`). Status is **Proposed** until the owner accepts; do not write Accepted.
- **ERD shape follows `docs/database/accounting-erd.md`**: the design authority, with column-level
  definitions, constraints, indexes, application-role privileges and the migration-owning
  sub-issue per table. Inherit the conventions of `foundation-schema.md` (`id` uuidv7 default,
  `guid`, audit columns, `row_version`) and CLAUDE.md "Database and identifiers".
- **Line length 100 in Markdown.** No trailing whitespace.
- **Every table decides its privileges** (CLAUDE.md: a new table narrows `ALTER DEFAULT
  PRIVILEGES`' grant in its own migration and joins `ApplicationRolePrivilegesTests`). State
  per table what the application role may do: the epic fixes it for the three global tables, the
  two append-only tables and `tenant_data_key`; decide and justify the other five.
- **No contradictions with CLAUDE.md.** Do not list `regulatory` as an existing module: it is
  *planned*, and a branch must not assert something not yet true of itself.

## Review Focus

The reviewer should concentrate on: (1) fidelity of D1-D13 and W1-W7 to the epic, word for word in
meaning; (2) the ERD matching the epic's ten tables, constraints and privileges, with a
migration-owning sub-issue per table; (3) each catalogue value's status being honest, with a
spot-check by re-fetching at least three `VERIFIED` quotes; (4) internal consistency between the
ADR and the ERD.

## Task 1: Write ADR 0060, the ERD and the two small edits

**Files:**
- Create: `docs/adr/0060-regulatory-packs-and-market-policy.md`
- Create: `docs/database/regulatory-erd.md`
- Modify: `CLAUDE.md` (add one short paragraph under "Implementation status" saying a `regulatory`
  module is planned by epic #501 and designed in ADR 0060 and the ERD; not built; point to both)
- Modify: `docs/architecture/bian-service-landscape.md` (add the planned `regulatory` module:
  BIAN Regulatory Compliance, adapted, marked planned and not yet a module)
- Create: this plan.

- [ ] **Step 1: Read the inputs.** Epic #501 and issue #502 (via `gh api`); ADR 0059 and ADR 0044
  for ADR shape; `docs/database/accounting-erd.md` ("Database privileges", "Column definitions
  for the issue #379 table", the #489 and #449 sections) for ERD shape; `V53`-`V58` in
  `src/main/resources/db/migration` for how approval-lifecycle tables, exclusion constraints and
  narrowed privileges are written today; `TenantSettingCatalog` for the catalogue precedent;
  `docs/architecture/bian-service-landscape.md`; `BianModuleMappingTests` (so the BIAN edit cannot
  break it).
- [ ] **Step 2: Research the values.** Read LN 95 (2010, deposit-taking) and LN 82 (2020,
  non-deposit-taking) on `new.kenyalaw.org`. Try the Tanzanian instruments named in the epic (GN 675
  of 2019 and the TCDC core-system guideline) through any reachable source. Record values with
  status `VERIFIED`, `UNVERIFIED` or `GAP` per the constraint above.
- [ ] **Step 3: Write the ERD** `docs/database/regulatory-erd.md`: ten tables with columns, types,
  nullability, keys, CHECKs, the exclusion constraints (`regulatory_pack_version` on
  `(pack_id, daterange)` for in-force statuses; `organisation_regulatory_binding` one in force per
  organisation per date), indexes, privileges, and the owning sub-issue and migration slot
  (#503 pack schema: pack, version, parameter, transition log; #504 `configuration_change`;
  #505 `tenant_data_key`; #507 `market_public_holiday`, `business_calendar_closure`;
  #508 `authority_limit`; #512 `organisation_regulatory_binding`; #511 seeds data only).
  Include the permission block `42000000-...` plan: the codes each sub-issue adds, with kind,
  grant scope, view requirements and who is granted them (V23's rule). Include the catalogue v1
  list as a table: key, value type, unit, owning epic, per-pack value, status, citation.
- [ ] **Step 4: Write ADR 0060** following the shape above: D1-D13 and W1-W7 as signed off, with
  options considered and consequences for each; the signed-off open decisions (English default and
  Tanzania also Kiswahili, no tenant tightening in E0, KEK behind a port, business date runs daily,
  NWDT seeded in E0); "Owner questions" with options and a recommendation for every real ambiguity
  you find; "Assumptions"; "What could not be verified".
- [ ] **Step 5: Make the two small edits** (CLAUDE.md, BIAN landscape).
- [ ] **Step 6: Verify.** Run `./gradlew spotlessCheck` if it covers Markdown, and the doc-reading
  tests (`BianModuleMappingTests`, and any test that reads `CLAUDE.md` or `docs/`), through
  `./gradlew test --tests '<name>'`. Check line length <= 100 with `awk 'length > 100'` on the
  changed files. Confirm `git diff --name-only main` lists only Markdown.
- [ ] **Step 7: Commit once**, conventional message `docs(regulatory): record ADR 0060 and the
  regulatory ERD (#502)`, ending with the attribution lines given in this session's system
  reminder. Do not push.

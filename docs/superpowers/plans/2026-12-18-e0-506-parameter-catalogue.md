# E0.4 (#506): Parameter Catalogue And Typed Validation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Make the set of regulatory parameters closed and typed (ADR 0060 D5, D6, D7, Q3): a
`RegulatoryParameterCatalog` in code, like `TenantSettingCatalog`, that refuses an unknown key, a
wrong type, an uncited or wrongly cited value, a malformed value and a malformed band table with
named error codes; checks a whole version's parameter set for a licence class (duplicates, required
keys, cross-key consistency); and diffs two versions key by key, deterministically.

**Architecture:** Code only, **no migration and no permission** (the ERD's migration table: "#506 …
none, code only"). Everything lives in a new package `com.finaxis.platform.regulatory.application
.catalog`, pure functions over `ProposedParameter` / `ValidatedParameter` values, with the two
behaviour-switch enums and the licence-class constants in `regulatory.domain`. Values are parsed
with a private, strictly configured Jackson 2 mapper and written back as canonical JSON (compact,
object fields sorted). Nothing calls the catalogue in production yet: #509 (E0.3, the pack-version
lifecycle) calls `checkVersion` at propose, amend and approve, `CanonicalJson` for the content
digest and `RegulatoryParameterDiff` for its configuration-change rows. One integration test proves
the catalogue's canonical values round-trip through `regulatory_parameter` (`V59`) unchanged.

**Tech Stack:** Kotlin, Java 25, Jackson 2 databind (`com.fasterxml.jackson`, already on the main
classpath: `ApplicationConfiguration.jackson2ObjectMapper`), JDK `java.util.Currency`,
`java.time.ZoneId`/`MonthDay`/`DayOfWeek`, `java.util.Locale`, JUnit 5 (`@ParameterizedTest`),
kotlin.test, Spring Boot test with Testcontainers via `SharedTestContainers`.

**Spec (read both; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D5, D6, D7, D10, D12, Q3 (citation forms),
  Q10 (four packs, four licence classes), Q15 (only `VERIFIED` values are seeded; a `GAP` key is
  left out of version 1), W1 ("Approval validates every parameter against the catalogue").
- `docs/database/regulatory-erd.md`: "`regulatory_parameter`" (the eleven value types,
  `chk_regulatory_parameter_key`, the 1-500 character citation), "Parameter catalogue v1" (the 17
  keys, their types, units and statuses per pack), "Writing a change row" (how #509 will record a
  diff).
- Issue #506 and epic #501 (`gh api repos/kevogaba/finaxis-platform/issues/506 --jq .body`).
  **ADR 0060 and the ERD win where they differ** (list below).

### Where ADR 0060 / the ERD differ from the issue and epic text (the ADR/ERD wins)

1. **Four packs, four licence classes** (Q10 amends D2): `TIER3A`, `TIER3B`, `DT`, `NWDT`. The epic
   body still says three packs and `TIER3`; it is stale.
2. **Value types.** The issue lists "decimal, percent, int, money, enum, list, language list, band
   table". The schema (`V59`'s `chk_regulatory_parameter_value_type`) and the domain enum
   `RegulatoryParameterValueType` hold the ERD's eleven: `BOOLEAN`, `INTEGER`, `DECIMAL`,
   `PERCENT`, `MONEY`, `MONTH_DAY`, `LANGUAGE`, `LANGUAGE_LIST`, `CURRENCY`, `TIMEZONE`, `ENUM`.
   "List" is an `ENUM` key that takes a list (`weekend_days`, the ERD's "`ENUM` list"). "Band
   table" has no storage type and no v1 key: decision B.
3. **Citation rule** (Q3): non-blank is not enough. A citation is an instrument (`GN 675 of 2019,
   reg 46(1)`) or a decision (`ADR 0060 W7`, `owner decision <date>`), and the catalogue marks per
   key which form it accepts, "so a prudential ratio can never be cited to an owner decision".
4. **"Persisting or approving versions (E0.3)"** is #509. This issue wires nothing into a service,
   store or route.

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. The catalogue lives in `regulatory.application.catalog`, not `regulatory.domain`.** It parses
  JSON with Jackson, and CLAUDE.md keeps `domain` framework-independent; the two strategy enums and
  the licence-class constants it names stay in `domain`. Alternative: a hand-written JSON reader in
  `domain`.
- **B. Band tables: the rule is built, the type is not.** `BandTableRule` (contiguous,
  non-overlapping day bands from day 0, non-decreasing rates, exactly one final open-ended band) is
  built and unit-tested with its own code, but no storage type `BAND_TABLE` and no v1 key uses it:
  the first band-table key is E6's (loan-loss provisioning, the ERD's "Read, but deferred"), and its
  migration widens `chk_regulatory_parameter_value_type` and adds the enum constant (ADR 0060: "A new
  type is a code release and a migration"). Alternative: widen the CHECK now in `V62`, a migration
  the issue and the ERD both say #506 does not have, for a type no key uses.
- **C. Decimals are JSON strings.** `DECIMAL`, `PERCENT` and a `MONEY` amount are plain decimal
  strings (`"8"`, `"15.5"`, no exponent), canonicalised by `stripTrailingZeros().toPlainString()`;
  a JSON number for them is refused. Matches #504's value encoding (decision F) and `V43`'s
  `lines_jsonb`. Alternative: JSON numbers, whose scale and float parsing differ across readers.
- **D. `MONEY` carries its currency**: `{"amount": "10000000", "currency": "TZS"}`, the amount
  positive with at most the currency's minor digits, and the currency equal to the version's
  `market_currency` (a cross-key rule). Alternative: a bare amount implied to be in the market
  currency (a row that is not self-describing, against the ERD's "copied so the row is
  self-describing").
- **E. Citation forms.** `DECISION` is exactly `ADR 0060 <D|W|Q><number>…` or
  `owner decision <dd-MM-yyyy>…` (a real date, the repository's public date format); any other
  non-blank citation of at most 500 characters is `INSTRUMENT`. Per key: prudential ratios, the
  core-capital amount, `financial_year_start`, `market_currency` (ISO 4217) and `market_timezone`
  (IANA) accept `INSTRUMENT` only; the languages and the two switches `DECISION` only;
  `member_identity_document` and `authority_limits_required` either. Alternative: a structured
  pattern for instruments (brittle: `ISO 4217`, `LN 82 reg 11(1)(b) proviso`).
- **F. Required keys follow the evidence.** A key is required for a licence class only where a
  primary text was read stating it (`VERIFIED` in the ERD) or the owner signed the value off (the
  languages), plus `market_currency` and `market_timezone` everywhere (a `MONEY` value needs the
  first). `DT` therefore requires only those four until LN 95 is read; the `GAP` keys are required
  nowhere. This keeps #511's Q15 seed (verified values only, `GAP` keys left out) passing.
  Alternative: require what the law is believed to require (blocks every `DT` version 1 under Q15).
- **G. Violations are collected, not fail-fast**, sorted by key then code, so a proposer sees every
  problem and the output is deterministic; `VersionCheck.requireValid()` throws
  `InvalidOperationException` with the first violation's code and a detail naming the key and the
  count of the rest. Alternative: throw at the first problem (one round trip per mistake).
- **H. The diff compares the value type, the canonical value and the citation**; a citation-only
  change is `CHANGED` (the citation is content: it is in `content_digest`). Alternative: values only.
- **I. Strategy enums for the two `ENUM` switches and the identity key** (D6):
  `BusinessDayConvention { FOLLOWING, MODIFIED_FOLLOWING, PRECEDING, MODIFIED_PRECEDING,
  UNADJUSTED }` (the standard set; #507's calendar implements them) and
  `MemberIdentityDocument { NATIONAL_ID, PASSPORT }` (E2 adds members); `weekend_days` takes
  `java.time.DayOfWeek` names, 0 to 6 of them. Alternative: leave the three keys out until their
  owning issue (the ERD lists them as v1).
- **J. Error details name the key and the rule, never the submitted value** (a value may be long
  or malformed; the key is enough to find it).

## Global Constraints

- **Base.** Branch `claude/e0-506-parameter-catalogue` in worktree `/home/user/finaxis-e0-506`,
  stacked on #505 (`164d884`). Before Task 1: `ls src/main/resources/db/migration | sort -V | tail
  -1` shows `V61__tenant_data_keys.sql`, and
  `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryParameter.kt` declares the eleven
  `RegulatoryParameterValueType` constants. If not, stop and report.
- **No migration, no permission, no table, no route, no property.** Never edit `V1`-`V61`. If a task
  seems to need one, stop and report: it is a design change (ADR 0060 first).
- **Package:** `com.finaxis.platform.regulatory.application.catalog` (main and test), strategy enums
  and licence classes in `com.finaxis.platform.regulatory.domain`.
- **Module:** `regulatory`'s `package-info.java` gains `"common::application"` (for
  `InvalidOperationException`) in `allowedDependencies`; nothing else.
- **Error codes** (all in `RegulatoryParameterErrors`): `regulatory.parameter_key_unknown`,
  `regulatory.parameter_value_type_mismatch`, `regulatory.parameter_value_invalid`,
  `regulatory.parameter_band_table_invalid`, `regulatory.parameter_citation_missing`,
  `regulatory.parameter_citation_too_long`, `regulatory.parameter_citation_form_not_allowed`,
  `regulatory.parameter_key_duplicate`, `regulatory.parameter_required_missing`,
  `regulatory.parameters_inconsistent`.
- **Bounds (fixed):** citation 1-500 characters with one non-whitespace (the ERD's CHECK); value JSON
  text at most 4,096 characters; a decimal at most 20 integer digits, `PERCENT` scale ≤ 4,
  `DECIMAL` scale ≤ 6; `LANGUAGE_LIST` 1-10 distinct items; band table 1-20 bands.
- **JSON:** one private mapper, `JsonMapper.builder()` with
  `StreamReadFeature.STRICT_DUPLICATE_DETECTION`, `DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS`
  and `DeserializationFeature.FAIL_ON_TRAILING_TOKENS` enabled. Canonical output is compact with
  object fields sorted by name, recursively. Do not inject the application's `ObjectMapper`: the
  catalogue is an `object` and its parsing must not follow application configuration.
- **Identifiers:** none generated in production code; tests use `uuidV7()`.
- **Tests:** unit tests are plain JUnit 5 classes. The one integration class uses
  `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)` and `RegulatorySchemaFixture`,
  as `JooqRegulatoryParameterStoreIntegrationTests` does.
- **Quality:** zero compiler/Gradle warnings; Detekt zero findings (split a function or an object
  rather than suppress `CyclomaticComplexMethod`, `TooManyFunctions` or `LongMethod`), KDoc on every
  public production class and function; max line 100. **Do not run `./gradlew qualityGate`**: the
  controller runs it. Run only the focused `./gradlew test --tests …` and `./gradlew detekt
  spotlessCheck` each task names.
- **Commits:** each task commits with a conventional message ending in
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`. The controller squashes
  to one commit, `feat(regulatory): parameter catalogue and typed validation (#506)`, before push.
- **Out of scope:** calling the catalogue from a service or store (#509), the content digest (#509,
  using `CanonicalJson`), the `RegulatoryPolicy` read port (#510), seeding values (#511), a
  `BAND_TABLE` storage type (its first key's epic), tenant tightening of values (ADR "Also signed
  off").

## Review Focus

1. **A malformed value accepted** (a JSON number where a decimal string is required, `"8.0"`
   stored un-canonicalised, `29-02`, `XXX`, `+03:00`, a duplicate JSON field, trailing tokens).
   Pinned by `CanonicalJsonTests` (Task 1), `ParameterValueRulesTests` (Task 2) and the per-key
   samples (Task 4).
2. **A prudential value citable to a decision.** Pinned by `a prudential key refuses a decision
   citation` (Task 4) and `prudential keys accept instrument citations only` (Task 4's catalogue
   consistency test).
3. **Non-determinism** (violation order, diff order, canonical JSON field order depending on input
   order or `HashMap` iteration). Pinned by `violations are sorted by key then code whatever the
   input order` (Task 5) and `the diff is the same for any input order` (Task 6).
4. **Catalogue and ERD drifting apart** (a key added to one and not the other, a type that differs,
   a required key that #511 cannot seed under Q15). Pinned by `the catalogue matches the ERD's v1
   table` and `a key is required only where the ERD marks its value VERIFIED or owner-signed`
   (Task 4).
5. **Canonical form not surviving `jsonb`** (PostgreSQL re-spaces and reorders object keys). Pinned
   by Task 7's round-trip.

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/java/com/finaxis/platform/regulatory/package-info.java` | 1 | `common::application` dependency |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterErrors.kt` | 1 | Error codes, `ParameterViolation`, `requireNone` |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/CanonicalJson.kt` | 1 | Strict parse, canonical write |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/CitationRule.kt` | 1 | `CitationForm`, the citation check |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterDefinition.kt` | 2 | Definition type, `ValueCheck` |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/ParameterValueRules.kt` | 2 | One rule per storage type |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/BandTableRule.kt` | 3 | Band-table rule, `ProvisionBand` |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryStrategies.kt` | 4 | `BusinessDayConvention`, `MemberIdentityDocument`, `RegulatoryLicenceClasses` |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterCatalog.kt` | 4, 5 | The 17 definitions, `check` (4), `checkVersion` (5) |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/ParameterSetRules.kt` | 5 | Duplicates, required keys, cross-key rules |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterDiff.kt` | 6 | Key-by-key diff |
| `src/test/kotlin/com/finaxis/platform/regulatory/application/catalog/*Tests.kt`, `CatalogueSamples.kt` | 1-6 | Unit tests, shared samples |
| `src/test/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterCatalogSchemaIntegrationTests.kt` | 7 | Round-trip through `regulatory_parameter` |
| `CLAUDE.md`, `docs/database/regulatory-erd.md`, `docs/adr/0060-regulatory-packs-and-market-policy.md` | 8 | Status lines, catalogue notes |

---

### Task 1: Error codes, canonical JSON and the citation rule

**Files:**
- Modify: `src/main/java/com/finaxis/platform/regulatory/package-info.java`
- Create: `.../application/catalog/RegulatoryParameterErrors.kt`, `CanonicalJson.kt`,
  `CitationRule.kt`
- Create: `src/test/kotlin/.../regulatory/application/catalog/CanonicalJsonTests.kt`,
  `CitationRuleTests.kt`

**Interfaces:**
- Consumes: `com.finaxis.platform.common.application.InvalidOperationException(code, safeDetail)`.
- Produces:

```kotlin
object RegulatoryParameterErrors {
    const val KEY_UNKNOWN = "regulatory.parameter_key_unknown"
    const val VALUE_TYPE_MISMATCH = "regulatory.parameter_value_type_mismatch"
    const val VALUE_INVALID = "regulatory.parameter_value_invalid"
    const val BAND_TABLE_INVALID = "regulatory.parameter_band_table_invalid"
    const val CITATION_MISSING = "regulatory.parameter_citation_missing"
    const val CITATION_TOO_LONG = "regulatory.parameter_citation_too_long"
    const val CITATION_FORM_NOT_ALLOWED = "regulatory.parameter_citation_form_not_allowed"
    const val KEY_DUPLICATE = "regulatory.parameter_key_duplicate"
    const val REQUIRED_MISSING = "regulatory.parameter_required_missing"
    const val INCONSISTENT = "regulatory.parameters_inconsistent"
}

/** One refusal; [parameterKey] is null only for a set-level rule with no single key. */
data class ParameterViolation(val parameterKey: String?, val code: String, val detail: String)

/** Throws InvalidOperationException(first.code, "<first.detail> (and N more)") unless empty. */
fun List<ParameterViolation>.requireNone()

object CanonicalJson {
    const val MAXIMUM_LENGTH = 4096
    /** Null when blank, longer than MAXIMUM_LENGTH, malformed, a duplicate field or trailing. */
    fun parseOrNull(text: String): JsonNode?
    /** Compact; object fields sorted by name at every depth; arrays keep their order. */
    fun write(node: JsonNode): String
    /** write(parseOrNull(text)); IllegalArgumentException (no value in the message) if null. */
    fun canonicalize(text: String): String
}

enum class CitationForm { INSTRUMENT, DECISION }

object CitationRule {
    const val MAXIMUM_LENGTH = 500
    /** The form of a non-blank citation (decision E); null when blank. */
    fun formOf(citation: String): CitationForm?
    /** Missing, too long, or a form [accepted] does not contain; null when the citation passes. */
    fun check(parameterKey: String, citation: String, accepted: Set<CitationForm>): ParameterViolation?
}
```

- [ ] **Step 1: Write the failing tests.**

```kotlin
class CanonicalJsonTests {
    @Test
    fun `object fields are sorted and whitespace removed at every depth`() {
        assertEquals(
            """{"a":{"x":1,"y":[2,{"m":true,"n":null}]},"b":"s"}""",
            CanonicalJson.canonicalize("""{ "b": "s", "a": {"y": [2, {"n": null, "m": true}], "x": 1} }"""),
        )
    }

    @Test
    fun `floats are kept exactly as decimals`() {
        assertEquals("""[0.1,1.50]""", CanonicalJson.canonicalize("[0.1, 1.50]"))
    }

    @Test
    fun `malformed, duplicate, trailing, blank and oversized text is refused`() {
        listOf("", "  ", "{", """{"a":1,"a":2}""", "1 2", "[1] x", "\"" + "a".repeat(4095) + "\"")
            .forEach { assertNull(CanonicalJson.parseOrNull(it), it.take(20)) }
        val failure = assertFailsWith<IllegalArgumentException> { CanonicalJson.canonicalize("{x") }
        assertFalse(failure.message.orEmpty().contains("{x"))
    }
}

class CitationRuleTests {
    @Test
    fun `decision citations are recognised and everything else is an instrument`() {
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060 W7"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060 Q3, languages"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("owner decision 17-12-2026"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("GN 675 of 2019, reg 46(1)"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("ISO 4217"))
        // Not decisions: another ADR, no decision id, an impossible or ISO-ordered date.
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("ADR 0059 D1"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("ADR 0060"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("owner decision 31-02-2026"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("owner decision 2026-12-17"))
        assertNull(CitationRule.formOf(" \t"))
    }

    @Test
    fun `missing, oversized and wrongly formed citations are named`() {
        val instrument = setOf(CitationForm.INSTRUMENT)
        assertEquals(CITATION_MISSING, CitationRule.check("k", "  ", instrument)?.code)
        assertEquals(CITATION_TOO_LONG, CitationRule.check("k", "x".repeat(501), instrument)?.code)
        assertEquals(
            CITATION_FORM_NOT_ALLOWED,
            CitationRule.check("k", "owner decision 17-12-2026", instrument)?.code,
        )
        assertNull(CitationRule.check("k", "x".repeat(500), instrument))
        assertEquals("k", CitationRule.check("k", "", instrument)?.parameterKey)
    }

    @Test
    fun `requireNone throws the first violation's code and counts the rest`() {
        val failure = assertFailsWith<InvalidOperationException> {
            listOf(
                ParameterViolation("a", KEY_UNKNOWN, "Unknown parameter key a."),
                ParameterViolation("b", VALUE_INVALID, "b is invalid."),
            ).requireNone()
        }
        assertEquals(KEY_UNKNOWN, failure.code)
        assertEquals("Unknown parameter key a. (and 1 more)", failure.safeDetail)
        emptyList<ParameterViolation>().requireNone()
    }
}
```

  (The decision regex: `^ADR 0060 [DWQ][0-9]{1,2}\b` or `^owner decision ([0-9]{2}-[0-9]{2}-[0-9]{4})\b`
  with the date parsed by `DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(STRICT)`.
  Length is counted in code points, as `AccountingControls.boundReason` counts.)

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.application.catalog.*'`
  Expected: FAIL at compile, unresolved `CanonicalJson`, `CitationRule`.

- [ ] **Step 3: Implement** the three files and add `"common::application"` to `regulatory`'s
  `allowedDependencies` (keep `"common::transitions", "jooq"`). `CanonicalJson.write` rebuilds the
  tree with `ObjectNode` fields inserted in sorted order (`node.fieldNames().asSequence().sorted()`)
  and writes it with the same private mapper.

- [ ] **Step 4: Run the tests to verify they pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/finaxis/platform/regulatory/package-info.java \
  src/main/kotlin/com/finaxis/platform/regulatory/application/catalog \
  src/test/kotlin/com/finaxis/platform/regulatory/application/catalog
git commit -m "feat(regulatory): parameter error codes, canonical json and citation rule (#506)"
```

---

### Task 2: The value rules, one per storage type

**Files:**
- Create: `.../application/catalog/RegulatoryParameterDefinition.kt`, `ParameterValueRules.kt`
- Create: `src/test/kotlin/.../application/catalog/ParameterValueRulesTests.kt`

**Interfaces:**
- Consumes: `RegulatoryParameterValueType` (`regulatory.domain`), Task 1.
- Produces:

```kotlin
/** One catalogue key (D5): its type, unit, owning epic, citation forms and validation bounds. */
data class RegulatoryParameterDefinition(
    val key: String,
    val valueType: RegulatoryParameterValueType,
    val unit: String,
    val owningEpic: String,
    val description: String,
    val citationForms: Set<CitationForm>,
    val requiredFor: Set<String> = emptySet(),
    val minimum: BigDecimal? = null,      // DECIMAL, PERCENT (default 0..100), INTEGER, MONEY amount
    val maximum: BigDecimal? = null,
    val allowedValues: List<String> = emptyList(), // ENUM only, declaration order = canonical order
    val list: Boolean = false,            // ENUM only: the value is a list of members
    val minimumItems: Int = 1,            // LANGUAGE_LIST and a list ENUM
    val maximumItems: Int = 1,
) {
    init { /* key matches ^[a-z][a-z0-9_]{1,63}$; owningEpic ^E[0-9]$; citationForms non-empty;
              allowedValues non-empty and distinct iff ENUM; list only for ENUM;
              0 <= minimumItems <= maximumItems */ }
}

/** The outcome of one value rule. */
sealed interface ValueCheck {
    data class Accepted(val canonicalJson: String) : ValueCheck
    data class Refused(val code: String, val detail: String) : ValueCheck
}

object ParameterValueRules {
    /** Checks [value] against [definition]'s type and bounds; Accepted carries canonical JSON. */
    fun check(definition: RegulatoryParameterDefinition, value: JsonNode): ValueCheck
}
```

Shapes (every refusal is `VALUE_INVALID`, detail `"<key> must be <rule>."`):

| Type | JSON accepted | Canonical | Refused, for example |
| --- | --- | --- | --- |
| `BOOLEAN` | `true`, `false` | as is | `"true"`, `1` |
| `INTEGER` | integral number in bounds | digits | `1.5`, `"1"`, out of bounds |
| `DECIMAL` | string `^-?[0-9]{1,20}(\.[0-9]+)?$`, scale ≤ 6, in bounds | stripped plain string | `8`, `"8e2"`, `"1.1234567"` |
| `PERCENT` | as `DECIMAL`, scale ≤ 4, bounds default `0..100` | stripped plain string | `"100.01"`, `"-1"`, `15` |
| `MONEY` | object with exactly `amount` (positive decimal string, scale ≤ currency's minor digits) and `currency` (as `CURRENCY`) | `{"amount":"…","currency":"…"}` | extra field, `"0"`, `"10.001"` in `TZS` |
| `MONTH_DAY` | string `dd-MM`, a real month-day, not `29-02` | as is | `"1-1"`, `"31-04"`, `"29-02"` |
| `LANGUAGE` | string in `Locale.getISOLanguages()` (two lower-case letters) | as is | `"EN"`, `"eng"`, `"xx"` |
| `LANGUAGE_LIST` | array of `LANGUAGE`, distinct, `minimumItems..maximumItems` | as given, order kept | `[]`, `["en","en"]` |
| `CURRENCY` | string, `Currency.getInstance` and `defaultFractionDigits >= 0` | as is | `"tzs"`, `"XXX"`, `"XAU"` |
| `TIMEZONE` | string in `ZoneId.getAvailableZoneIds()` | as is | `"+03:00"`, `"EAT"`, `"Africa/Atlantis"` |
| `ENUM` | string in `allowedValues`; with `list`, an array of distinct members, `minimumItems..maximumItems` | list sorted by `allowedValues` order | `"X"`, duplicates |

- [ ] **Step 1: Write the failing tests.** A private `def(type, …)` builds a definition with key
  `"sample_key"`, `owningEpic = "E0"`, `citationForms = setOf(INSTRUMENT)`. A helper
  `accepts(def, json): String` parses with `CanonicalJson.parseOrNull`, asserts `Accepted` and
  returns its JSON; `refuses(def, json)` asserts `Refused` with `VALUE_INVALID`. One test per type:

```kotlin
@Test
fun `percent is a decimal string between its bounds, canonicalised`() {
    val percent = def(PERCENT)
    assertEquals("\"8\"", accepts(percent, "\"8.000\""))
    assertEquals("\"15.5\"", accepts(percent, "\"15.50\""))
    assertEquals("\"0\"", accepts(percent, "\"0.00\""))
    assertEquals("\"100\"", accepts(percent, "\"100\""))
    listOf("8", "\"100.01\"", "\"-1\"", "\"8e1\"", "\"1.12345\"", "\"\"", "null")
        .forEach { refuses(percent, it) }
}

@Test
fun `money carries a positive amount in a real currency's minor units`() {
    val money = def(MONEY)
    assertEquals(
        """{"amount":"10000000","currency":"TZS"}""",
        accepts(money, """{"currency":"TZS","amount":"10000000.00"}"""),
    )
    listOf(
        """{"amount":"0","currency":"TZS"}""",
        """{"amount":"1.001","currency":"KES"}""",   // KES has two minor digits
        """{"amount":"1","currency":"XXX"}""",
        """{"amount":1,"currency":"TZS"}""",
        """{"amount":"1","currency":"TZS","note":"x"}""",
        """{"amount":"1"}""",
    ).forEach { refuses(money, it) }
}

@Test
fun `an enum list holds distinct allowed members in declaration order`() {
    val days = def(ENUM, allowedValues = DayOfWeek.entries.map { it.name }, list = true,
        minimumItems = 0, maximumItems = 6)
    assertEquals("""["SATURDAY","SUNDAY"]""", accepts(days, """["SUNDAY","SATURDAY"]"""))
    assertEquals("[]", accepts(days, "[]"))
    listOf("""["SUNDAY","SUNDAY"]""", """["FUNDAY"]""", "\"SUNDAY\"",
        DayOfWeek.entries.joinToString(",", "[", "]") { "\"${it.name}\"" })
        .forEach { refuses(days, it) }
}
```

  and likewise `boolean …`, `integer …` (bounds 1..10), `decimal …` (scale 6 accepted, 7
  refused, bounds), `month day …` (`"01-01"`, `"31-12"` accepted; `"29-02"`, `"31-04"`, `"1-1"`
  refused), `language …`, `language list …` (order kept: `["sw","en"]` stays), `currency …`,
  `timezone …` (`"Africa/Dar_es_Salaam"`, `"UTC"` accepted), `single enum …`, and
  `a definition rejects an inconsistent shape` (ENUM without values, `list` on `PERCENT`, a key
  with a capital letter: `IllegalArgumentException`).

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests '*ParameterValueRulesTests'`. Expected: compile failure.
- [ ] **Step 3: Implement** `ParameterValueRules` as a `when` over the type delegating to one
  private function per type; put the three decimal-based rules in a private `DecimalText.parse`
  helper (regex then `BigDecimal`). Split rather than suppress if Detekt flags complexity.
- [ ] **Step 4: Run the tests** (same command) and `./gradlew detekt`. Expected: PASS, no findings.
- [ ] **Step 5: Commit** `feat(regulatory): typed parameter value rules (#506)`.

---

### Task 3: The band-table rule

**Files:**
- Create: `.../application/catalog/BandTableRule.kt`
- Create: `src/test/kotlin/.../application/catalog/BandTableRuleTests.kt`

**Interfaces:**
- Consumes: `ValueCheck`, `CanonicalJson` (Tasks 1-2).
- Produces:

```kotlin
/** One band: days past due from [fromDay] to [toDay] inclusive (null: open-ended), at [ratePct]. */
data class ProvisionBand(val fromDay: Int, val toDay: Int?, val ratePct: BigDecimal)

/**
 * The value rule of a band table (decision B): no storage type or v1 key uses it yet; the first
 * band-table key's epic adds the `BAND_TABLE` type with its migration and calls this rule.
 */
object BandTableRule {
    const val MAXIMUM_BANDS = 20
    /** Refused carries BAND_TABLE_INVALID and a detail naming the broken rule. */
    fun check(parameterKey: String, value: JsonNode): ValueCheck
    /** The bands of an accepted canonical value. */
    fun bands(canonicalJson: String): List<ProvisionBand>
}
```

  Shape: an array of 1-20 objects, each with exactly `from_day` (integer ≥ 0), `to_day` (integer ≥
  `from_day`, or `null`) and `rate_pct` (a `PERCENT` decimal string, 0-100). Rules, in order, each
  with its own detail: the first band starts at day 0; each next band starts the day after the
  previous ends (contiguous and non-overlapping); only the last band is open-ended and the last
  band is open-ended; rates never decrease. Canonical: fields sorted (`from_day`, `rate_pct`,
  `to_day`), rates stripped.

- [ ] **Step 1: Write the failing tests.**

```kotlin
private val kenyanClasses =
    """[{"from_day":0,"to_day":30,"rate_pct":"1"},{"from_day":31,"to_day":90,"rate_pct":"5"},
        {"from_day":91,"to_day":180,"rate_pct":"25"},{"from_day":181,"to_day":360,"rate_pct":"50.0"},
        {"from_day":361,"to_day":null,"rate_pct":"100"}]"""

@Test
fun `a contiguous, non-decreasing table ending open is accepted and canonicalised`() {
    val accepted = assertIs<ValueCheck.Accepted>(BandTableRule.check("k", parse(kenyanClasses)))
    assertTrue(accepted.canonicalJson.startsWith("""[{"from_day":0,"rate_pct":"1","to_day":30},"""))
    assertEquals(ProvisionBand(361, null, BigDecimal("100")),
        BandTableRule.bands(accepted.canonicalJson).last())
    accepts("""[{"from_day":0,"to_day":null,"rate_pct":"0"}]""") // one open band
}

@Test
fun `each broken rule is refused with the band-table code and its own detail`() {
    mapOf(
        "starts at day 0" to """[{"from_day":1,"to_day":null,"rate_pct":"1"}]""",
        "contiguous" to """[{"from_day":0,"to_day":30,"rate_pct":"1"},{"from_day":32,"to_day":null,"rate_pct":"5"}]""",
        "contiguous" to """[{"from_day":0,"to_day":30,"rate_pct":"1"},{"from_day":30,"to_day":null,"rate_pct":"5"}]""",
        "open-ended" to """[{"from_day":0,"to_day":30,"rate_pct":"1"}]""",
        "open-ended" to """[{"from_day":0,"to_day":null,"rate_pct":"1"},{"from_day":1,"to_day":null,"rate_pct":"5"}]""",
        "never decrease" to """[{"from_day":0,"to_day":30,"rate_pct":"5"},{"from_day":31,"to_day":null,"rate_pct":"1"}]""",
    ).forEach { (rule, json) -> refuses(json, rule) }
}
```

  (Use a `listOf(Pair)` rather than a map in the real test, since keys repeat.) Also
  `a malformed band is refused` (`[]`, 21 bands, a missing or extra field, `to_day < from_day`,
  `"rate_pct": 5`, `"rate_pct": "101"`, a negative `from_day`, not an array), each `BAND_TABLE_INVALID`.

- [ ] **Step 2: Run to fail** (`./gradlew test --tests '*BandTableRuleTests'`), **Step 3:
  implement** (reuse Task 2's decimal and integer parsing; no copy), **Step 4: run to pass** and
  `./gradlew detekt`.
- [ ] **Step 5: Commit** `feat(regulatory): band-table rule (#506)`.

---

### Task 4: The catalogue v1 and the per-parameter check

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryStrategies.kt`
- Create: `.../application/catalog/RegulatoryParameterCatalog.kt`
- Create: `src/test/kotlin/.../application/catalog/CatalogueSamples.kt`,
  `RegulatoryParameterCatalogKeyTests.kt`, `RegulatoryParameterCatalogConsistencyTests.kt`

**Interfaces:**
- Consumes: Tasks 1-2.
- Produces:

```kotlin
// regulatory.domain
/** How a date falling on a non-business day moves (D6; #507's calendar implements each). */
enum class BusinessDayConvention { FOLLOWING, MODIFIED_FOLLOWING, PRECEDING, MODIFIED_PRECEDING, UNADJUSTED }
/** The identity document a member registers with (ADR 0060 Q3's identity parameter; E2 extends). */
enum class MemberIdentityDocument { NATIONAL_ID, PASSPORT }
/** The licence classes of ADR 0060 D2 as amended by Q10. */
object RegulatoryLicenceClasses {
    const val TIER3A = "TIER3A"; const val TIER3B = "TIER3B"; const val DT = "DT"; const val NWDT = "NWDT"
    val ALL: Set<String> = setOf(TIER3A, TIER3B, DT, NWDT)
}

// regulatory.application.catalog
/** A parameter as proposed; [valueType] null means "the catalogue's type for the key". */
data class ProposedParameter(
    val parameterKey: String,
    val valueType: RegulatoryParameterValueType?,
    val valueJson: String,
    val sourceCitation: String,
)
/** A parameter the catalogue accepted, with its canonical value. */
data class ValidatedParameter(
    val parameterKey: String,
    val valueType: RegulatoryParameterValueType,
    val canonicalValueJson: String,
    val sourceCitation: String,
)
/** [parameter] is set exactly when [violations] is empty. */
data class ParameterCheck(val parameter: ValidatedParameter?, val violations: List<ParameterViolation>)

object RegulatoryParameterCatalog {
    const val SUPPORTED_LANGUAGES = "supported_languages" // … one constant per key below
    val definitions: List<RegulatoryParameterDefinition>
    fun definition(key: String): RegulatoryParameterDefinition?
    fun keys(): Set<String>
    /** Unknown key or declared-type mismatch stop the check; citation and value are both reported. */
    fun check(parameter: ProposedParameter): ParameterCheck
}
```

The 17 definitions (owning epic `E0` for each; "I" `INSTRUMENT`, "D" `DECISION`; required-for by
decision F; `TZ` = `TIER3A, TIER3B`):

| Key | Type | Unit | Bounds / values | Citation | Required for |
| --- | --- | --- | --- | --- | --- |
| `supported_languages` | `LANGUAGE_LIST` | `ISO 639-1` | 1-10 | D | all four |
| `default_language` | `LANGUAGE` | `ISO 639-1` | | D | all four |
| `market_currency` | `CURRENCY` | `ISO 4217` | | I | all four |
| `market_timezone` | `TIMEZONE` | `IANA` | | I | all four |
| `member_identity_document` | `ENUM` | | `MemberIdentityDocument` | I, D | none |
| `financial_year_start` | `MONTH_DAY` | `dd-MM` | | I | `TZ` |
| `min_core_capital_amount` | `MONEY` | `money` | amount > 0 | I | `TZ`, `NWDT` |
| `min_core_capital_to_total_assets_pct` | `PERCENT` | `%` | 0-100 | I | `TZ`, `NWDT` |
| `min_institutional_capital_to_total_assets_pct` | `PERCENT` | `%` | 0-100 | I | `TZ` |
| `min_net_institutional_capital_to_total_assets_pct` | `PERCENT` | `%` | 0-100 | I | `TZ` |
| `min_core_capital_to_deposits_pct` | `PERCENT` | `%` | 0-100 | I | `NWDT` |
| `min_retained_and_reserves_share_of_core_capital_pct` | `PERCENT` | `%` | 0-100 | I | `NWDT` |
| `min_liquidity_ratio_pct` | `PERCENT` | `%` | 0-100 | I | `TZ`, `NWDT` |
| `max_external_borrowing_to_total_assets_pct` | `PERCENT` | `%` | 0-100 | I | `TZ`, `NWDT` |
| `authority_limits_required` | `BOOLEAN` | | | I, D | none |
| `business_day_convention` | `ENUM` | `strategy` | `BusinessDayConvention` | D | none |
| `weekend_days` | `ENUM` (list) | `ISO day names` | `DayOfWeek`, 0-6 | D | none |

Each `description` says what the key governs in one sentence; the two ratio keys whose base differs
by market (`min_liquidity_ratio_pct`, `min_core_capital_to_deposits_pct`) name both bases, as the
ERD requires ("#506's validation attaches the base to the key's documentation").

`check` order: unknown key → `KEY_UNKNOWN` (detail `"Unknown regulatory parameter key."`, the
submitted key is not echoed; `parameterKey` holds it only when it matches the key shape); a declared
`valueType` other than the catalogue's → `VALUE_TYPE_MISMATCH`; then the citation
(`CitationRule.check`) and the value (`CanonicalJson.parseOrNull`, null → `VALUE_INVALID`; then
`ParameterValueRules.check`), both reported.

- [ ] **Step 1: Write `CatalogueSamples`** (test code): `data class KeySample(val key: String,
  val citation: String, val accepted: List<String>, val refused: List<String>)` and
  `val samples: List<KeySample>`, one per key, using the ERD's values where it gives one, for
  example:

```kotlin
KeySample(MIN_LIQUIDITY_RATIO_PCT, "GN 675 of 2019, reg 46(1)",
    accepted = listOf("\"15\"", "\"10\""), refused = listOf("15", "\"101\"", "\"-5\"", "\"abc\"")),
KeySample(MIN_CORE_CAPITAL_AMOUNT, "GN 675 of 2019, reg 18(1)",
    accepted = listOf("""{"amount":"10000000","currency":"TZS"}"""),
    refused = listOf("\"10000000\"", """{"amount":"-1","currency":"TZS"}""")),
KeySample(SUPPORTED_LANGUAGES, "ADR 0060 W7",
    accepted = listOf("""["en","sw"]""", """["en"]"""), refused = listOf("[]", "\"en\"", """["en","EN"]""")),
KeySample(BUSINESS_DAY_CONVENTION, "owner decision 17-12-2026",
    accepted = listOf("\"FOLLOWING\""), refused = listOf("\"NEXT_DAY\"", "[\"FOLLOWING\"]")),
```

  plus `fun validVersion(licenceClass: String): List<ProposedParameter>`: the required keys of that
  class with their first accepted sample (`TZS`/`Africa/Dar_es_Salaam` for the `TZ` classes,
  `KES`/`Africa/Nairobi` and a `KES` amount for the Kenyan ones). Tasks 5-7 reuse both.

- [ ] **Step 2: Write the failing tests.**

```kotlin
class RegulatoryParameterCatalogKeyTests {
    @Test
    fun `every catalogue key has samples and every sample names a catalogue key`() {
        assertEquals(RegulatoryParameterCatalog.keys(), CatalogueSamples.samples.map { it.key }.toSet())
        assertTrue(CatalogueSamples.samples.all { it.accepted.isNotEmpty() && it.refused.isNotEmpty() })
    }

    @ParameterizedTest @MethodSource("acceptedCases")
    fun `each key accepts its valid values`(key: String, citation: String, json: String) {
        val check = RegulatoryParameterCatalog.check(ProposedParameter(key, null, json, citation))
        assertEquals(emptyList(), check.violations)
        val parameter = assertNotNull(check.parameter)
        assertEquals(RegulatoryParameterCatalog.definition(key)!!.valueType, parameter.valueType)
        assertEquals(CanonicalJson.canonicalize(parameter.canonicalValueJson), parameter.canonicalValueJson)
    }

    @ParameterizedTest @MethodSource("refusedCases")
    fun `each key refuses its malformed values`(key: String, citation: String, json: String) {
        val check = RegulatoryParameterCatalog.check(ProposedParameter(key, null, json, citation))
        assertNull(check.parameter)
        assertEquals(listOf(VALUE_INVALID), check.violations.map { it.code })
        assertEquals(key, check.violations.single().parameterKey)
    }

    @Test
    fun `an unknown key, a wrong declared type and an uncited value are named`() {
        assertEquals(listOf(KEY_UNKNOWN), codes(ProposedParameter("min_liquidity_pct", null, "\"15\"", "GN 675")))
        assertEquals(listOf(VALUE_TYPE_MISMATCH),
            codes(ProposedParameter(MIN_LIQUIDITY_RATIO_PCT, DECIMAL, "\"15\"", "GN 675")))
        assertEquals(listOf(CITATION_MISSING),
            codes(ProposedParameter(MIN_LIQUIDITY_RATIO_PCT, PERCENT, "\"15\"", " ")))
        assertEquals(listOf(CITATION_MISSING, VALUE_INVALID),
            codes(ProposedParameter(MIN_LIQUIDITY_RATIO_PCT, null, "15", "")))
    }

    @Test
    fun `a prudential key refuses a decision citation and a language key an instrument`() {
        assertEquals(listOf(CITATION_FORM_NOT_ALLOWED),
            codes(ProposedParameter(MIN_LIQUIDITY_RATIO_PCT, null, "\"15\"", "owner decision 17-12-2026")))
        assertEquals(listOf(CITATION_FORM_NOT_ALLOWED),
            codes(ProposedParameter(DEFAULT_LANGUAGE, null, "\"en\"", "GN 675 of 2019, reg 77(3)")))
    }
}

class RegulatoryParameterCatalogConsistencyTests {
    @Test
    fun `the catalogue matches the ERD's v1 table`() {
        // Read docs/database/regulatory-erd.md, the rows of "### The keys" up to the next "###":
        // | `key` | `TYPE` [list] | ... -> map key to (type, "list" present).
        assertEquals(erdKeys(), RegulatoryParameterCatalog.definitions.associate {
            it.key to (it.valueType.name to it.list) })
    }

    @Test
    fun `prudential keys accept instrument citations only`() {
        RegulatoryParameterCatalog.definitions
            .filter { it.valueType == PERCENT || it.valueType == MONEY }
            .forEach { assertEquals(setOf(CitationForm.INSTRUMENT), it.citationForms, it.key) }
    }

    @Test
    fun `a key is required only where the ERD marks its value VERIFIED or owner-signed`() {
        // From the same ERD table: for each pack column (TZ A, TZ B, DT, NWDT -> TIER3A, TIER3B,
        // DT, NWDT), a cell containing "VERIFIED" (not "UNVERIFIED") or "(owner, W7)" makes the key
        // eligible; market_currency and market_timezone are required everywhere (decision F).
        RegulatoryParameterCatalog.definitions.forEach { definition ->
            assertTrue(eligibleClasses(definition.key).containsAll(definition.requiredFor)
                || definition.key in setOf(MARKET_CURRENCY, MARKET_TIMEZONE), definition.key)
        }
    }

    @Test
    fun `every definition is E0's, cited and units are set where the ERD gives one`() { /* … */ }
}
```

- [ ] **Step 3: Run to fail** (`./gradlew test --tests '*RegulatoryParameterCatalog*'`),
  **Step 4: implement** the enums, the object and `check`, **Step 5: run to pass**, then
  `./gradlew detekt spotlessCheck`.
- [ ] **Step 6: Commit** `feat(regulatory): parameter catalogue v1 (#506)`.

---

### Task 5: Checking a version's parameter set

**Files:**
- Create: `.../application/catalog/ParameterSetRules.kt`
- Modify: `.../application/catalog/RegulatoryParameterCatalog.kt` (add `checkVersion`)
- Create: `src/test/kotlin/.../application/catalog/ParameterSetRulesTests.kt`

**Interfaces:**
- Consumes: Task 4.
- Produces:

```kotlin
/** A whole version's check; [parameters] sorted by key, [violations] sorted by key then code. */
data class VersionCheck(
    val parameters: List<ValidatedParameter>,
    val violations: List<ParameterViolation>,
) {
    /** The parameters, or InvalidOperationException with the first violation (requireNone). */
    fun requireValid(): List<ValidatedParameter>
}

// in RegulatoryParameterCatalog
/**
 * Checks every parameter ([check]), then the set: a key given twice (KEY_DUPLICATE, once per key),
 * a key required for [licenceClass] and absent (REQUIRED_MISSING), and the cross-key rules
 * (INCONSISTENT): `default_language` is one of `supported_languages`, and a MONEY value's currency
 * is `market_currency` (also INCONSISTENT when MONEY is present and market_currency is not). A
 * cross-key rule runs only over parameters that passed their own check. An unknown licence class
 * requires nothing beyond the keys required for every class (licence classes are data, D2).
 */
fun checkVersion(licenceClass: String, parameters: List<ProposedParameter>): VersionCheck
```

  `parameters` is empty whenever `violations` is not, so a caller can never persist a partly valid
  set. Violations are sorted by `parameterKey` (null first) then `code`, then `detail`.

- [ ] **Step 1: Write the failing tests.**

```kotlin
@ParameterizedTest @ValueSource(strings = ["TIER3A", "TIER3B", "DT", "NWDT"])
fun `each licence class's minimal valid version passes`(licenceClass: String) {
    val check = RegulatoryParameterCatalog.checkVersion(licenceClass, CatalogueSamples.validVersion(licenceClass))
    assertEquals(emptyList(), check.violations)
    assertEquals(check.parameters.map { it.parameterKey }.sorted(), check.parameters.map { it.parameterKey })
}

@Test
fun `a missing required key is named for the class that requires it`() {
    val tz = CatalogueSamples.validVersion("TIER3A").filterNot { it.parameterKey == MIN_LIQUIDITY_RATIO_PCT }
    val check = RegulatoryParameterCatalog.checkVersion("TIER3A", tz)
    assertEquals(listOf(ParameterViolation(MIN_LIQUIDITY_RATIO_PCT, REQUIRED_MISSING,
        "min_liquidity_ratio_pct is required for licence class TIER3A.")), check.violations)
    assertEquals(emptyList(), check.parameters)
    // DT does not require it (decision F).
    assertEquals(emptyList(), RegulatoryParameterCatalog.checkVersion("DT", CatalogueSamples.validVersion("DT")).violations)
}

@Test
fun `duplicates and cross-key conflicts are refused`() {
    val base = CatalogueSamples.validVersion("NWDT")
    val duplicate = base + base.first { it.parameterKey == DEFAULT_LANGUAGE }
    assertEquals(listOf(KEY_DUPLICATE), codesOf("NWDT", duplicate))
    val wrongDefault = base.replace(DEFAULT_LANGUAGE, "\"sw\"")          // supported is ["en"]
    assertEquals(listOf(INCONSISTENT), codesOf("NWDT", wrongDefault))
    val wrongMoney = base.replace(MIN_CORE_CAPITAL_AMOUNT, """{"amount":"5000000","currency":"TZS"}""")
    assertEquals(listOf(INCONSISTENT), codesOf("NWDT", wrongMoney))
}

@Test
fun `violations are sorted by key then code whatever the input order`() {
    val broken = CatalogueSamples.validVersion("TIER3B")
        .replace(MIN_LIQUIDITY_RATIO_PCT, "15").replace(DEFAULT_LANGUAGE, "\"xx\"") +
        ProposedParameter("not_a_key", null, "1", "GN 675")
    val first = RegulatoryParameterCatalog.checkVersion("TIER3B", broken).violations
    repeat(5) { seed ->
        assertEquals(first, RegulatoryParameterCatalog.checkVersion("TIER3B", broken.shuffled(Random(seed))).violations)
    }
    assertEquals(first.sortedWith(compareBy(nullsFirst()) { it.parameterKey }), first)
}

@Test
fun `requireValid throws the first violation and returns the parameters otherwise`() {
    val failure = assertFailsWith<InvalidOperationException> {
        RegulatoryParameterCatalog.checkVersion("NWDT", emptyList()).requireValid()
    }
    assertEquals(REQUIRED_MISSING, failure.code)
    assertEquals(CatalogueSamples.validVersion("NWDT").size,
        RegulatoryParameterCatalog.checkVersion("NWDT", CatalogueSamples.validVersion("NWDT")).requireValid().size)
}
```

  (`replace(key, json)` is a test helper swapping one parameter's `valueJson`.) Also
  `an unknown licence class requires only the keys every class requires`.

- [ ] **Step 2: Run to fail** (`./gradlew test --tests '*ParameterSetRulesTests'`), **Step 3:
  implement**, **Step 4: run to pass** with `./gradlew detekt`.
- [ ] **Step 5: Commit** `feat(regulatory): check a pack version's parameter set (#506)`.

---

### Task 6: The version diff

**Files:**
- Create: `.../application/catalog/RegulatoryParameterDiff.kt`
- Create: `src/test/kotlin/.../application/catalog/RegulatoryParameterDiffTests.kt`

**Interfaces:**
- Consumes: `ValidatedParameter` (Task 4), `RegulatoryParameter` (`regulatory.domain`, #503),
  `CanonicalJson` (Task 1).
- Produces:

```kotlin
enum class ParameterChangeKind { ADDED, REMOVED, CHANGED }

/** A key's side in a diff: everything a version's content digest covers for the key. */
data class CitedValue(
    val valueType: RegulatoryParameterValueType,
    val canonicalValueJson: String,
    val sourceCitation: String,
)

/** [before] is null exactly for ADDED, [after] exactly for REMOVED. */
data class ParameterDifference(
    val parameterKey: String,
    val kind: ParameterChangeKind,
    val before: CitedValue?,
    val after: CitedValue?,
)

object RegulatoryParameterDiff {
    /**
     * Key by key, sorted by key; an unchanged key is left out. CHANGED when the type, the
     * canonical value or the citation differs (decision H). A key given twice on one side is an
     * IllegalArgumentException (a revision's keys are unique, `uq_regulatory_parameter_key`).
     */
    fun between(before: List<ValidatedParameter>, after: List<ValidatedParameter>): List<ParameterDifference>

    /** [between] over stored rows, each value re-canonicalised (`jsonb` re-spaces and reorders). */
    fun ofStored(before: List<RegulatoryParameter>, after: List<RegulatoryParameter>): List<ParameterDifference>
}
```

  KDoc on `RegulatoryParameterDiff` names its consumer: #509 records each difference as one
  configuration-change row (`column_affected` = the key; ADDED/REMOVED/CHANGED map to
  `ColumnChange.added`/`deleted`/`modified`). That mapping is #509's, not built here.

- [ ] **Step 1: Write the failing tests.**

```kotlin
@Test
fun `added, removed and changed keys come out sorted by key`() {
    val before = listOf(p("b_key", "\"15\""), p("c_key", "\"8\""), p("d_key", "\"6\""))
    val after = listOf(p("d_key", "\"6\""), p("a_key", "\"1\""), p("c_key", "\"10\""))
    assertEquals(
        listOf("a_key" to ADDED, "b_key" to REMOVED, "c_key" to CHANGED),
        RegulatoryParameterDiff.between(before, after).map { it.parameterKey to it.kind },
    )
    val changed = RegulatoryParameterDiff.between(before, after).last()
    assertEquals("\"8\"", changed.before!!.canonicalValueJson)
    assertEquals("\"10\"", changed.after!!.canonicalValueJson)
}

@Test
fun `a citation-only change is a change and identical versions have no difference`() {
    assertEquals(listOf(CHANGED), RegulatoryParameterDiff.between(
        listOf(p("k", "\"8\"", citation = "LN 82 reg 11")),
        listOf(p("k", "\"8\"", citation = "LN 82 reg 11(1)(b)")),
    ).map { it.kind })
    val version = CatalogueSamples.validVersion("TIER3A").map { RegulatoryParameterCatalog.check(it).parameter!! }
    assertEquals(emptyList(), RegulatoryParameterDiff.between(version, version.reversed()))
}

@Test
fun `the diff is the same for any input order`() {
    val before = CatalogueSamples.validVersion("TIER3A").map { RegulatoryParameterCatalog.check(it).parameter!! }
    val after = CatalogueSamples.validVersion("NWDT").map { RegulatoryParameterCatalog.check(it).parameter!! }
    val expected = RegulatoryParameterDiff.between(before, after)
    repeat(5) { seed ->
        assertEquals(expected, RegulatoryParameterDiff.between(before.shuffled(Random(seed)), after.shuffled(Random(seed + 7))))
    }
}

@Test
fun `stored rows are compared on their canonical value`() {
    val spaced = storedRow("supported_languages", LANGUAGE_LIST, "[\"en\", \"sw\"]") // jsonb's form
    val compact = storedRow("supported_languages", LANGUAGE_LIST, """["en","sw"]""")
    assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(listOf(spaced), listOf(compact)))
    val added = RegulatoryParameterDiff.ofStored(emptyList(), listOf(spaced)).single()
    assertEquals("""["en","sw"]""", added.after!!.canonicalValueJson)
}

@Test
fun `a key given twice on one side is refused`() {
    assertFailsWith<IllegalArgumentException> {
        RegulatoryParameterDiff.between(listOf(p("k", "\"1\""), p("k", "\"2\"")), emptyList())
    }
}
```

  (`p(key, json, citation = "GN 675 of 2019", type = PERCENT)` builds a `ValidatedParameter`;
  `storedRow` builds a `RegulatoryParameter` with `uuidV7()` ids.)

- [ ] **Step 2: Run to fail** (`./gradlew test --tests '*RegulatoryParameterDiffTests'`), **Step 3:
  implement** (a `sortedMapOf`/`TreeMap` over the union of keys), **Step 4: run to pass**.
- [ ] **Step 5: Commit** `feat(regulatory): key-by-key parameter version diff (#506)`.

---

### Task 7: The catalogue against the schema

**Files:**
- Create: `src/test/kotlin/com/finaxis/platform/regulatory/application/catalog/RegulatoryParameterCatalogSchemaIntegrationTests.kt`

**Interfaces:**
- Consumes: `RegulatoryParameterStore` (`insertAll`, `findByRevision`), `RegulatorySchemaFixture`
  (`insertPack`, `insertVersion`, `MAKER`), Tasks 4-6.
- Produces: no production code; the proof that every catalogue value the catalogue accepts is
  storable under `V59`'s CHECKs and reads back to the same canonical value.

- [ ] **Step 1: Write the test** (same annotations and constructor as
  `JooqRegulatoryParameterStoreIntegrationTests`, with its `inTransaction` helper):

```kotlin
@Test
fun `every catalogue key's accepted value is stored and read back unchanged`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    val validated = CatalogueSamples.samples.map { sample ->
        RegulatoryParameterCatalog.check(
            ProposedParameter(sample.key, null, sample.accepted.first(), sample.citation),
        ).parameter!!
    }

    val stored = inTransaction {
        store.insertAll(validated.map {
            NewRegulatoryParameter(versionId, 1, it.parameterKey, it.valueType,
                it.canonicalValueJson, it.sourceCitation, MAKER)
        })
    }

    assertEquals(RegulatoryParameterCatalog.keys(), stored.map { it.parameterKey }.toSet())
    assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(stored, stored))
    stored.forEach { row ->
        val again = RegulatoryParameterCatalog.check(
            ProposedParameter(row.parameterKey, row.valueType, row.valueJson, row.sourceCitation),
        )
        assertEquals(emptyList(), again.violations, row.parameterKey)
        assertEquals(validated.single { it.parameterKey == row.parameterKey }.canonicalValueJson,
            again.parameter!!.canonicalValueJson)
    }
}

@Test
fun `a whole licence class's version is stored and diffs to nothing against itself`() {
    // checkVersion("TIER3A", validVersion("TIER3A")).requireValid(), insertAll, findByRevision,
    // then RegulatoryParameterDiff.ofStored(read, read) is empty and
    // RegulatoryParameterDiff.between(validated, read re-checked) is empty.
}
```

- [ ] **Step 2: Run it.** `./gradlew test --tests '*RegulatoryParameterCatalogSchemaIntegrationTests'`
  (Docker must answer `docker ps`). Expected: PASS. If a canonical value differs after the round
  trip, fix the canonicaliser (Task 1), not the test.
- [ ] **Step 3: Commit** `test(regulatory): catalogue values round-trip through the schema (#506)`.

---

### Task 8: Documentation and verification

**Files:**
- Modify: `CLAUDE.md`, `docs/database/regulatory-erd.md`,
  `docs/adr/0060-regulatory-packs-and-market-policy.md`

- [ ] **Step 1: Status lines.**
  - `CLAUDE.md` "Implementation status", the regulatory paragraph: #506 built the parameter catalogue
    (`RegulatoryParameterCatalog` in `regulatory.application.catalog`: the 17 v1 keys, typed value
    rules, the citation forms of Q3, per-licence-class required keys, the version check and the
    key-by-key diff; no migration). Add one rule under "Database and identifiers" next to the `V59`
    bullet, or under the regulatory paragraph: **a new regulatory parameter key is a catalogue entry
    with its samples (`CatalogueSamples`) and a row in the ERD's "Parameter catalogue v1" table,
    in the same change**; a new value type also needs a migration widening
    `chk_regulatory_parameter_value_type`.
  - `docs/database/regulatory-erd.md`: the first paragraph adds "#506's catalogue is built (code
    only)"; under "Parameter catalogue v1" add a short "As built (#506)" block: decimals as strings
    and `MONEY` as `{amount, currency}` (decisions C, D), the citation forms per key (E), the
    required-for rule (F) and that `BandTableRule` exists without a `BAND_TABLE` type (B); in the
    implementing-issues table, mark #506 built.
  - ADR 0060 "Status", the "Partly built" sentence: add "#506 built D5 and D6 in code: the closed
    parameter catalogue with typed validation, Q3's citation forms and the version diff (no
    migration)". If the ADR's "Implementation notes" says "None yet", leave it to #515.
- [ ] **Step 2: Focused verification** (no `qualityGate`; the controller runs it):

Run: `./gradlew spotlessCheck detekt --rerun-tasks --no-build-cache --warning-mode all`
Expected: BUILD SUCCESSFUL, no Kotlin, Java or Gradle warning in the output.

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.*' --tests 'com.finaxis.platform.architecture.*' --tests '*BianModuleMappingTests' --tests '*IdentifierGenerationRuleTests' --tests '*ModulithArchitectureTest'`
Expected: PASS.

- [ ] **Step 3: Commit**

```bash
git add CLAUDE.md docs
git commit -m "docs: record the regulatory parameter catalogue (#506)"
```

The controller then runs `./gradlew qualityGate`, squashes the branch to one commit (Global
Constraints) and records decisions A-J in the pull request description as advisor decisions taken
on the owner's behalf, with the open questions below.

## Open questions (for the PR; none blocks this issue)

1. **Q15 against currency and timezone (#511).** Decision F requires `market_currency` and
   `market_timezone` for every class, cited to ISO 4217 and IANA (`INSTRUMENT`); the ERD marks
   them `UNVERIFIED` because neither standard was read, and Q15 seeds only `VERIFIED` values. The
   owner either accepts a citation to the standard as verification for these two, or they stop
   being required (a one-line change). Raised by the #502 ledger's carry-forward.
2. **`MemberIdentityDocument`'s members** (`NATIONAL_ID`, `PASSPORT`) are a placeholder for E2,
   whose KYC work decides the real set; the key is `GAP` in every pack, so nothing seeds it now.
3. **`BAND_TABLE`'s arrival.** When E6 adds the provisioning key it adds the type to
   `RegulatoryParameterValueType`, widens `chk_regulatory_parameter_value_type` in its migration and
   routes the type to `BandTableRule` (decision B).

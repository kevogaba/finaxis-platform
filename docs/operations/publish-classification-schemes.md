# Publishing the required classification schemes (#525, ADR 0061 A5)

A pack version may name the classification schemes every postable account must carry, in the
parameter `required_classification_schemes`. `V75` seeds the reporting lines, **not** the
parameter: publishing it is a platform act, because from that version on an account without a
required line is refused at submission and approval.

The catalogue admits `CASH_FLOW` and `EQUITY_COMPONENT`. `RETURN_LINE` is added with the first
return line (E8): a version requiring a scheme with no line would refuse every account submission.

The cash flow and changes-in-equity statements (#526) do not wait for the parameter: they refuse
(`accounting.statement_accounts_unclassified`) until every `ACTIVE` or `INACTIVE` postable account
a scheme applies to has a line, so step 2 below is needed for them in any case.

## Before you propose

1. **Check that the lines are in force**, per pack and scheme, on the database:

   ```sql
   SELECT p.pack_code, l.scheme, count(*)
   FROM public.regulatory_pack p
   JOIN public.reporting_line l ON l.pack_id = p.id
   WHERE l.effective_from <= CURRENT_DATE
     AND (l.effective_to IS NULL OR l.effective_to >= CURRENT_DATE)
   GROUP BY p.pack_code, l.scheme
   ORDER BY p.pack_code, l.scheme;
   ```

   Each seeded pack has 14 `CASH_FLOW` and 6 `EQUITY_COMPONENT` lines.
2. **Ask each bound tenant to complete its chart.** It reads
   `GET /api/v1/accounting/classifications/incomplete?scheme=CASH_FLOW` and
   `?scheme=EQUITY_COMPONENT` and classifies what is listed. Always name the scheme: without it the
   report lists only what the version in force already requires. A chart adopted from a template is
   already classified.

## Publishing

1. **Propose** a version with `POST /api/v1/platform/regulatory-packs/{pack_id}/versions`. Its
   parameters are the full set of the version it succeeds, plus `required_classification_schemes`
   with the value `["CASH_FLOW","EQUITY_COMPONENT"]`, cited `ADR 0061 A5`.
2. Put `reserve_transfer_min_of_surplus` (ADR 0061 A9) **in the same version**, with the value and
   citation the owner has signed off. A pack holds one version in preparation at a time.
3. **Choose the effective date.** It must be after the start of the latest version (version 2
   starts on 2027-01-01; the Kenyan packs also have `V100`'s, from 2027-01-02 or later) and after the business date of every tenant bound to the pack. If `V66`
   skipped, the pack has no version 2: seed the weekend first
   (`docs/operations/regulatory-weekend-seed.md`), or include `weekend_days` in this version.
4. **Submit** it (the maker), then **approve** it as a second platform person
   (`.../versions/{version_id}/submit` and `.../approve`).
5. **Check** `GET /api/v1/tenant/regulatory-profile` for a bound tenant.

## Changing a line code

A classification is resolved when it is read to the line of **the same code** in force. A migration
that only changes a label or a citation ends the line and adds one with the same code, and nothing
else is needed. One that **changes or merges** codes also moves the classifications, and records
each move in `configuration_change`. **It also rewrites `chart_template_account.classifications` of
the pack's templates**, or the next tenant to adopt one is refused with
`accounting.chart_template_line_missing`. The application role cannot write the templates, so this
is a migration's work, run as the owner. A migration that adds a pack seeds its lines, and one that
ends a line leaves a replacement.

Run the statements below in one transaction, as the database owner, once per pack and code.
`from_date` is the first day of the new line; it must not be after any bound tenant's business date
when the statements run. The variables are `psql` variables.

<!-- repoint-recipe -->

```sql
UPDATE public.reporting_line l
SET effective_to = DATE :'from_date' - 1, updated_at = pg_catalog.now()
FROM public.regulatory_pack p
WHERE p.id = l.pack_id AND p.pack_code = :'pack_code' AND l.scheme = :'scheme'
  AND l.line_code = :'old_code' AND l.effective_to IS NULL;

INSERT INTO public.reporting_line (
    pack_id, scheme, statement_code, section, line_code, parent_line_id, sign, sort_order,
    labels, effective_from, created_at, updated_at
)
SELECT l.pack_id, l.scheme, l.statement_code, l.section, :'new_code', l.parent_line_id, l.sign,
    l.sort_order, l.labels, DATE :'from_date', pg_catalog.now(), pg_catalog.now()
FROM public.reporting_line l
JOIN public.regulatory_pack p ON p.id = l.pack_id
WHERE p.pack_code = :'pack_code' AND l.scheme = :'scheme' AND l.line_code = :'old_code'
  AND l.effective_to = DATE :'from_date' - 1
  AND NOT EXISTS (
      SELECT 1 FROM public.reporting_line n
      WHERE n.pack_id = l.pack_id AND n.scheme = l.scheme
        AND n.statement_code = l.statement_code AND n.line_code = :'new_code'
        AND n.effective_to IS NULL);

WITH moved AS (
    UPDATE public.gl_account_classification c
    SET reporting_line_id = n.id, updated_at = pg_catalog.now(), row_version = c.row_version + 1
    FROM public.reporting_line o, public.reporting_line n, public.regulatory_pack p
    WHERE p.pack_code = :'pack_code' AND o.pack_id = p.id AND n.pack_id = p.id
      AND o.scheme = :'scheme' AND n.scheme = o.scheme AND n.statement_code = o.statement_code
      AND o.line_code = :'old_code' AND n.line_code = :'new_code' AND n.effective_to IS NULL
      AND c.reporting_line_id = o.id
    RETURNING c.organisation_id, c.gl_account_id, c.scheme, c.statement_code,
        o.id AS old_line_id, n.id AS new_line_id
)
INSERT INTO public.configuration_change (
    organisation_id, actor_type, module, entity_type, entity_id, table_affected,
    column_affected, change_kind, old_value, new_value, value_masked, occurred_at, created_at
)
SELECT organisation_id, 'MIGRATION', 'accounting', 'GL_ACCOUNT', gl_account_id,
    'gl_account_classification', scheme || '.' || statement_code, 'MODIFY',
    pg_catalog.to_jsonb(old_line_id::text), pg_catalog.to_jsonb(new_line_id::text), FALSE,
    pg_catalog.now(), pg_catalog.now()
FROM moved;

UPDATE public.chart_template_account a
SET classifications = pg_catalog.jsonb_set(
        a.classifications, ARRAY[:'scheme'],
        (SELECT pg_catalog.jsonb_object_agg(e.key,
                CASE WHEN e.value = :'old_code' THEN :'new_code' ELSE e.value END)
         FROM pg_catalog.jsonb_each_text(a.classifications -> :'scheme') e)),
    updated_at = pg_catalog.now(), row_version = a.row_version + 1
FROM public.chart_template t
JOIN public.regulatory_pack p ON p.id = t.pack_id
WHERE a.chart_template_id = t.id AND p.pack_code = :'pack_code'
  AND EXISTS (
      SELECT 1 FROM pg_catalog.jsonb_each_text(a.classifications -> :'scheme') e
      WHERE e.value = :'old_code');
```

Then check the incomplete report of an affected tenant: it must be empty.

To **merge** a code into one that already exists, run the same statements with the existing code
as `new_code`: the insert then adds nothing.

## Related

- `docs/database/accounting-erd.md`, "As built (#525)" (the seeded lines and their citations)
- `docs/adr/0061-core-accounting-completion.md`, D7 and A5
- `docs/operations/chart-template-adoption.md`

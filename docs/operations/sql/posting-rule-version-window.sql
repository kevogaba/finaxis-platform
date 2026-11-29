-- Posting-rule proof (issue #365, RUL-01, #53): every posting lies inside its version's window.
--
-- One row for every POSTED posting_request of one tenant, dated inside a range, whose
-- posting_date is not inside the effective window of the rule version it cites
-- (posting_request.posting_rule_version_id), or which cites a version that is not approved. A sound
-- ledger returns ZERO rows. Read-only. See docs/operations/journal-integrity-proofs.md for how to
-- run it and read a row.
--
-- The invariant is "the recorded version governs the posting date": a re-post, a correction or a
-- dry run for a date resolves the version whose window covers it, so a posting whose own version no
-- longer covers its date is answered with different legs than the ones it posted. Closing a
-- version's window past a date already posted against produces it, and PostingRuleService.approve
-- refuses that (a successor starting on or before the business date). The database does not: a
-- window is closed by updating the VERSION, not the posting, and
-- ex_posting_rule_version_no_overlap only compares versions with each other. This query is the
-- detector for a version changed outside the service, or approved by a release that predates the
-- guard. A posting is listed when ANY of these holds:
--   * posting_date is before the version's effective_from;
--   * the version has an effective_to and posting_date is after it;
--   * the version's status is not ACTIVE, SUPERSEDED or RETIRED (a DRAFT, PENDING_APPROVAL or
--     CANCELLED version governs nothing, so a posting cannot lawfully cite one).
-- A reversal and a manual journal carry no version (posting_rule_version_id is NULL) and are never
-- listed.
--
-- Parameters, bound by name: :organisation_id, :from_date and :to_date (the posting's posting_date,
-- inclusive). Run it per period, never unbounded. With psql, pass the values quoted:
--   psql -v organisation_id="'<uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
--        --csv -f posting-rule-version-window.sql
--
-- Columns: posting_request_id, source_module, source_reference, event_code, posting_date, then the
-- version: posting_rule_version_id, posting_rule_id, version_number, version_status,
-- effective_from and effective_to (NULL while open-ended).

SELECT pr.id AS posting_request_id,
       pr.source_module,
       pr.source_reference,
       pr.event_code,
       pr.posting_date,
       v.id AS posting_rule_version_id,
       v.posting_rule_id,
       v.version_number,
       v.status AS version_status,
       v.effective_from,
       v.effective_to
FROM posting_request pr
JOIN posting_rule_version v
    ON v.organisation_id = pr.organisation_id
   AND v.id = pr.posting_rule_version_id
WHERE pr.organisation_id = :organisation_id
  AND pr.status = 'POSTED'
  AND pr.posting_date BETWEEN :from_date AND :to_date
  AND (pr.posting_date < v.effective_from
    OR (v.effective_to IS NOT NULL AND pr.posting_date > v.effective_to)
    OR v.status NOT IN ('ACTIVE', 'SUPERSEDED', 'RETIRED'))
ORDER BY pr.posting_date, pr.id;

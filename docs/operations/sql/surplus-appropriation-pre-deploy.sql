-- Before deploying V74 (#524): the posting rule versions and unposted manual journals that name a
-- retained-earnings account, which are refused from that release. Read-only, every tenant.
-- A SUPERSEDED or RETIRED version still serves a backdated posting inside its window. A rule that
-- reaches the account through a mapping set is not listed.
SELECT 'posting rule version' AS kind, v.organisation_id, v.id, a.account_code
  FROM public.posting_rule_version v
  JOIN public.posting_rule_leg l
    ON l.organisation_id = v.organisation_id AND l.posting_rule_version_id = v.id
  JOIN public.gl_account a
    ON a.organisation_id = l.organisation_id AND a.id = l.gl_account_id
 WHERE v.status IN ('DRAFT', 'PENDING_APPROVAL', 'ACTIVE', 'SUPERSEDED', 'RETIRED')
   AND a.designation = 'RETAINED_EARNINGS'
UNION
SELECT 'manual journal', j.organisation_id, j.id, a.account_code
  FROM public.manual_journal j
  JOIN public.manual_journal_line l
    ON l.organisation_id = j.organisation_id AND l.manual_journal_id = j.id
  JOIN public.gl_account a
    ON a.organisation_id = l.organisation_id AND a.id = l.gl_account_id
 WHERE j.status IN ('DRAFT', 'PENDING_APPROVAL') AND a.designation = 'RETAINED_EARNINGS'
 ORDER BY 2, 1, 3;

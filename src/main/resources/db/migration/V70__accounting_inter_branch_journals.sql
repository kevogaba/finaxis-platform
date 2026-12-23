-- V70: inter-branch postings as linked journals (#519, ADR 0061 D3, W2, A1, B1, B2).
--
-- One posting request may write one balanced journal per branch, tied through the tenant's
-- INTER_BRANCH account, in one transaction. The schema needs four things, and nothing else:
--   1. The INTER_BRANCH designation (ADR 0061 A1): chk_gl_account_designation widened, and its
--      shape, chk_gl_account_designation_inter_branch: an ASSET or LIABILITY, POSTABLE, non-contra,
--      non-control, not manually postable, not monetary and not watched account. Its balance is a
--      clearing position that nets to zero across the tenant (ADR 0061 B2), so it is no monetary
--      position and no suspense balance; uq_gl_account_designation (V48) keeps one live holder per
--      tenant, and that it is in the functional currency is the chart service's check.
--   2. The journal key (ADR 0061 B1): uq_journal_entry_posting_request, one journal per request,
--      is replaced by uq_journal_entry_posting_request_branch over (organisation_id,
--      posting_request_id, branch_key), one journal per request and branch. A branch is one of the
--      key's columns, so a second journal of one branch is still refused, and the head office
--      (the all-zero branch_key) is one branch like any other. V40's agreement key is not touched.
--   3. The permission journal.post_inter_branch (ADR 0061 B2): the check that a posting may write
--      a journal in a branch other than the request's own. Administrators only (V23's rule); no
--      operator or approver bundle holds it, and no break-glass code is involved.
--   4. Nothing else: no table, no column, no grant on a table, no trigger (ADR 0024 does not
--      apply). The application role's privileges are unchanged; the new index is written by the
--      same owner-run statement that writes every journal_entry key.
--
-- How it runs. NON-TRANSACTIONAL (the V25-V28 convention, V70__....sql.conf holds
-- executeInTransaction=false), because journal_entry is a hot table and the replacement key must
-- be built CONCURRENTLY: a plain CREATE UNIQUE INDEX would hold a SHARE lock blocking every posting
-- of every tenant for the whole build. Each statement commits on its own, and every step is
-- re-runnable or refuses before it writes, so a migration that fails part-way is re-run rather
-- than repaired by hand. The index build is the one step with no lock timeout (SET lock_timeout
-- = 0 before it): a concurrent build waits for older transactions, and a timeout there would
-- leave an INVALID index.
--
-- Invalid-index guard. A concurrent build that fails leaves an INVALID index behind, which IF NOT
-- EXISTS would then skip for good. The guard refuses, naming the index and the operator step
-- (DROP INDEX CONCURRENTLY, then flyway repair and restart; see
-- docs/operations/audit-index-migrations.md, the same procedure), as V25 does. A valid index of
-- the name is kept as it is.

SET lock_timeout = '5s';

-- 1. Pre-conditions: the state this file was written against.
DO $$
DECLARE
    inter_branch_permission_id CONSTANT UUID := '41000000-0000-0000-0000-000000000041';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.gl_account'::regclass
                      AND conname = 'chk_gl_account_designation'
                      AND pg_catalog.pg_get_constraintdef(oid) LIKE '%RETAINED_EARNINGS%')
    THEN
        RAISE EXCEPTION 'V70 expects V58''s chk_gl_account_designation to admit RETAINED_EARNINGS';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'public'
                      AND table_name = 'journal_entry'
                      AND column_name = 'branch_key')
    THEN
        RAISE EXCEPTION 'V70 expects journal_entry.branch_key (V40)';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_entry'::regclass
                      AND conname IN ('uq_journal_entry_posting_request',
                                      'uq_journal_entry_posting_request_branch'))
    THEN
        RAISE EXCEPTION 'V70 expects a unique key on journal_entry (organisation_id, '
            'posting_request_id) from V7';
    END IF;

    IF EXISTS (SELECT 1 FROM public.permission
                WHERE id = inter_branch_permission_id
                  AND permission_code <> 'journal.post_inter_branch')
    THEN
        RAISE EXCEPTION 'V70: permission id % is taken by another code',
            inter_branch_permission_id;
    END IF;
END $$;

-- 2. The designation, one statement: both CHECKs are added validated (gl_account is a small
--    configuration table, V45's and V58's precedent). No row can hold INTER_BRANCH yet.
ALTER TABLE public.gl_account
    DROP CONSTRAINT IF EXISTS chk_gl_account_designation,
    DROP CONSTRAINT IF EXISTS chk_gl_account_designation_inter_branch,
    ADD CONSTRAINT chk_gl_account_designation
        CHECK (designation IN (
            'FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED', 'RETAINED_EARNINGS',
            'INTER_BRANCH')),
    ADD CONSTRAINT chk_gl_account_designation_inter_branch
        CHECK (
            designation IS DISTINCT FROM 'INTER_BRANCH'
            OR (
                account_class IN ('ASSET', 'LIABILITY')
                AND account_usage = 'POSTABLE'
                AND NOT is_contra_account
                AND NOT is_control_account
                AND NOT manual_posting_allowed
                AND NOT is_monetary
                AND balance_watch IS NULL
            )
        );

-- 3. The permission: its kind, scope and view requirement in the same file (ADR 0030), granted to
--    the administrators only, in one block so that it is atomic.
DO $$
DECLARE
    inter_branch_permission_id CONSTANT UUID := '41000000-0000-0000-0000-000000000041';
BEGIN
    INSERT INTO public.permission (
        id, permission_code, permission_name, module_code, description, risk_level, status, kind,
        grant_scope, created_at, updated_at
    ) VALUES (
        inter_branch_permission_id, 'journal.post_inter_branch',
        'Post a journal in another branch', 'accounting',
        'Post one posting request as a linked journal in each branch it names, through the '
        'tenant''s INTER_BRANCH account, checked in the request''s own branch.',
        'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()
    )
    ON CONFLICT (permission_code) DO NOTHING;

    INSERT INTO public.permission_view_requirement (
        permission_id, required_view_permission_id, created_at, updated_at
    )
    SELECT inter_branch_permission_id, v.id, NOW(), NOW()
    FROM public.permission v
    WHERE v.permission_code = 'journal.view'
    ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

    -- PLATFORM_SUPER_ADMIN holds every ACTIVE code (V2, V23's rule).
    INSERT INTO public.role_permission (
        organisation_id, role_id, permission_id, granted_at, created_at, updated_at
    )
    SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001',
           inter_branch_permission_id, NOW(), NOW(), NOW()
    ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

    -- Every seeded tenant administrator and the bootstrap local-admin (V23's rule). No other role.
    INSERT INTO public.role_permission (
        organisation_id, role_id, permission_id, granted_at, created_at, updated_at
    )
    SELECT r.organisation_id, r.id, inter_branch_permission_id, NOW(), NOW(), NOW()
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
    ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;
END $$;

-- 4. The replacement key. The index is built CONCURRENTLY with no lock timeout (see the header).
--    The guard refuses an INVALID index of the name; a valid one is kept.
DO $$
DECLARE
    index_name CONSTANT TEXT := 'uq_journal_entry_posting_request_branch';
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_index i
        JOIN pg_class c ON c.oid = i.indexrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public'
          AND c.relname = index_name
          AND NOT i.indisvalid
    ) THEN
        RAISE EXCEPTION '% exists but is INVALID, left by a failed concurrent build', index_name
            USING HINT = format(
                'Run DROP INDEX CONCURRENTLY public.%I; then flyway repair and restart.',
                index_name
            );
    END IF;
END
$$;

SET lock_timeout = 0;

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS uq_journal_entry_posting_request_branch
    ON public.journal_entry (organisation_id, posting_request_id, branch_key);

-- 5. The key swap: once the new index is valid, the old constraint (and its index) goes, and the
--    new index becomes the constraint. Skipped when the new constraint already exists.
SET lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_entry'::regclass
                      AND conname = 'uq_journal_entry_posting_request_branch')
    THEN
        ALTER TABLE public.journal_entry
            DROP CONSTRAINT IF EXISTS uq_journal_entry_posting_request,
            ADD CONSTRAINT uq_journal_entry_posting_request_branch
                UNIQUE USING INDEX uq_journal_entry_posting_request_branch;
    END IF;
END $$;

COMMENT ON CONSTRAINT uq_journal_entry_posting_request_branch ON public.journal_entry IS
    'A posting request writes at most one journal per branch (V70, ADR 0061 B1). The '
    'request''s journals share one posting date and one primary (the origin''s); a second '
    'journal of one branch is refused here.';

COMMENT ON CONSTRAINT chk_gl_account_designation ON public.gl_account IS
    'A closed set of designations, widened by a forward migration when one is added (V48: '
    'FX_ROUNDING; V54: FX_REVALUATION; V57: FX_REALISED; V58: RETAINED_EARNINGS; V70: '
    'INTER_BRANCH).';

COMMENT ON CONSTRAINT chk_gl_account_designation_inter_branch ON public.gl_account IS
    'The tenant''s INTER_BRANCH account, which carries the balancing line of a posting that '
    'spans branches (V70, ADR 0061 A1): an ASSET or LIABILITY, POSTABLE, non-contra, non-control, '
    'not manually postable, not monetary and not watched. Its balance nets to zero (B2).';

-- 6. Post-conditions.
DO $$
DECLARE
    inter_branch_permission_id CONSTANT UUID := '41000000-0000-0000-0000-000000000041';
    outsiders BIGINT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.gl_account'::regclass
                      AND conname = 'chk_gl_account_designation'
                      AND convalidated
                      AND pg_catalog.pg_get_constraintdef(oid) LIKE '%INTER_BRANCH%')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation_inter_branch'
                         AND convalidated)
    THEN
        RAISE EXCEPTION 'V70 post-condition failed: the INTER_BRANCH designation and its shape '
            'must both be in place and validated';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i
                    JOIN pg_class c ON c.oid = i.indexrelid
                    WHERE c.relname = 'uq_journal_entry_posting_request_branch'
                      AND i.indisvalid AND i.indisunique)
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.journal_entry'::regclass
                         AND conname = 'uq_journal_entry_posting_request_branch'
                         AND contype = 'u')
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                   WHERE conrelid = 'public.journal_entry'::regclass
                     AND conname = 'uq_journal_entry_posting_request')
    THEN
        RAISE EXCEPTION 'V70 post-condition failed: the per-branch journal key must be valid and '
            'the per-request key gone';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM public.permission
                    WHERE id = inter_branch_permission_id
                      AND permission_code = 'journal.post_inter_branch'
                      AND kind = 'MUTATION' AND grant_scope = 'TENANT'
                      AND risk_level = 'MEDIUM' AND status = 'ACTIVE')
       OR NOT EXISTS (SELECT 1 FROM public.permission_view_requirement r
                       JOIN public.permission v ON v.id = r.required_view_permission_id
                       WHERE r.permission_id = inter_branch_permission_id
                         AND v.permission_code = 'journal.view')
    THEN
        RAISE EXCEPTION 'V70 post-condition failed: journal.post_inter_branch is missing, or '
            'does not require journal.view';
    END IF;

    -- Administrators only: no operator or approver bundle holds the code.
    SELECT COUNT(*) INTO outsiders
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id AND r.organisation_id = rp.organisation_id
    WHERE rp.permission_id = inter_branch_permission_id
      AND NOT (
          r.id = '50000000-0000-0000-0000-000000000001'
          OR (r.system_role AND r.role_code = 'TENANT_ADMIN')
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      );
    IF outsiders > 0 THEN
        RAISE EXCEPTION 'V70 post-condition failed: % role grants of journal.post_inter_branch '
            'name a role that is not an administrator', outsiders;
    END IF;
END $$;

RESET lock_timeout;

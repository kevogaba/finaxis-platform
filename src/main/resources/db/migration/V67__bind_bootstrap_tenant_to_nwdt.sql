-- Readiness follow-up 4 (E0 readiness report, ADR 0060 Q17): the bootstrap tenant is bound by data.
-- Design authority: ADR 0060 Q17 (which amends Q6 for FINAXIS-LOCAL only), and
-- docs/database/regulatory-erd.md ("Column definitions for the #512 table", "Permissions",
-- "Database privileges, summary"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT WRITES. One ACTIVE binding of the bootstrap tenant FINAXIS-LOCAL (organisation
-- 22222222-2222-2222-2222-222222222222, V3, country KE) to the pack KE-SASRA-NWDT, from the
-- tenant's current business date (2026-07-04, V3), with the shape the binding service writes for
-- an initial binding of an unbound tenant (TenantBindingChangeService.request + approve, #512): the
-- binding row (requested and approved by the two migration sentinels), and the change rows of
-- RegulatoryBindingChangeRows.added (three ADD rows: pack_id, status, effective_from, under the
-- tenant's organisation, module regulatory, entity type ORGANISATION_REGULATORY_BINDING,
-- approved_by the approver sentinel). A PENDING_APPROVAL initial request left on the tenant by an
-- earlier smoke run is REJECTED first (its change row is a MODIFY status), because an initial
-- request with no start date can never be approved once the tenant is bound (requireChangeStart
-- refuses it).
--
-- THE TWO SENTINELS (ADR 0060 Q1, Q17). 00000000-0000-0000-0511-000000000001 is the requester and
-- 00000000-0000-0000-0511-000000000002 the approver, the pair V64 and V66 use. Neither is a person,
-- nil, SystemActor.ID or a user account, and the preconditions assert it. The second actor is the
-- documented sentinel, not a maker-checker bypass: the owner decided the binding (Q17).
--
-- WHAT IT DOES NOT WRITE. No audit_event row (V64 decision H; V3 writes none either). No table,
-- column, constraint, grant, permission or trigger. A tenant bound already (an ACTIVE or ENDED
-- binding of any window) is left alone, and so is a tenant that is not ACTIVE or SUSPENDED, or has
-- no business date: those are notices, not failures. Every other existing tenant is still bound by
-- an operator through the platform routes (Q6). In a deployment that does not serve KE the
-- bootstrap tenant is already refused by the market check (FAIL by default) and must be dealt with
-- first
-- (Q17, docs/operations/country-deployments.md).
--
-- PRECONDITIONS. KE-SASRA-NWDT must be ACTIVE and have a version in force on the bootstrap tenant's
-- business date (V64's version 1, or V66's version 2 from 2027-01-01 when the date is that late).
-- A missing pack or a version gap raises, naming the pack and the operator step.
--
-- IDEMPOTENT. A second run finds the tenant bound and writes nothing (the tenant is left alone).
-- One transaction under a 5 s lock timeout. Pre- and post-conditions are asserted in-file. The
-- migration runs as the owner, so the application role's grants do not bind it (V42).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    c_org CONSTANT uuid := '22222222-2222-2222-2222-222222222222';
    c_req CONSTANT uuid := '00000000-0000-0000-0511-000000000001';
    c_apr CONSTANT uuid := '00000000-0000-0000-0511-000000000002';
    v_status text;
    v_date date;
    v_pack uuid;
    v_pending public.organisation_regulatory_binding;
    v_binding uuid;
BEGIN
    IF c_req = c_apr THEN
        RAISE EXCEPTION 'V67: the requester and approver sentinels are the same id';
    END IF;
    IF c_req IN ('00000000-0000-0000-0000-000000000000', '00000000-0000-0000-0000-000000000001')
        OR c_apr IN ('00000000-0000-0000-0000-000000000000', '00000000-0000-0000-0000-000000000001')
    THEN
        RAISE EXCEPTION 'V67: a binding sentinel is the nil id or SystemActor.ID';
    END IF;
    IF EXISTS (SELECT 1 FROM public.user_account WHERE id IN (c_req, c_apr)) THEN
        RAISE EXCEPTION 'V67: a binding sentinel is a user account; sentinels are never users';
    END IF;
    IF pg_catalog.to_regclass('public.organisation_regulatory_binding') IS NULL
        OR pg_catalog.to_regclass('public.configuration_change') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version') IS NULL
    THEN
        RAISE EXCEPTION 'V67: a regulatory table or configuration_change is missing; V59, V60 and '
            'V65 create them';
    END IF;

    SELECT o.status INTO v_status
      FROM public.organisation o
     WHERE o.id = c_org AND o.tenant_code = 'FINAXIS-LOCAL' AND o.country_code = 'KE'
       FOR UPDATE;
    IF NOT FOUND OR v_status NOT IN ('ACTIVE', 'SUSPENDED') THEN
        RAISE NOTICE 'V67: the bootstrap tenant is absent or not operating; nothing is bound';
        RETURN;
    END IF;

    SELECT b.current_business_date INTO v_date
      FROM public.business_date b
     WHERE b.organisation_id = c_org
       FOR SHARE;
    IF v_date IS NULL THEN
        RAISE NOTICE 'V67: the bootstrap tenant has no business date; nothing is bound';
        RETURN;
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.organisation_regulatory_binding r
         WHERE r.organisation_id = c_org AND r.status IN ('ACTIVE', 'ENDED')
    ) THEN
        RAISE NOTICE 'V67: the bootstrap tenant is already bound; left alone';
        RETURN;
    END IF;

    SELECT p.id INTO v_pack
      FROM public.regulatory_pack p
     WHERE p.pack_code = 'KE-SASRA-NWDT' AND p.status = 'ACTIVE'
       FOR SHARE;
    IF v_pack IS NULL THEN
        RAISE EXCEPTION 'V67: pack KE-SASRA-NWDT is missing or retired; V64 seeds it';
    END IF;

    -- A version must be in force on the start date, or the tenant would be bound to nothing.
    IF NOT EXISTS (
        SELECT 1 FROM public.regulatory_pack_version v
         WHERE v.pack_id = v_pack
           AND v.status IN ('APPROVED', 'SUPERSEDED')
           AND v.effective_from <= v_date
           AND (v.effective_to IS NULL OR v.effective_to >= v_date)
    ) THEN
        RAISE EXCEPTION 'V67: KE-SASRA-NWDT has no version in force on the bootstrap tenant''s '
            'business date; the operator step is to bind the tenant by hand (Q6) after the pack '
            'is corrected';
    END IF;

    -- An initial request left pending by an earlier run can never be approved once the tenant is
    -- bound: it has no start date (requireChangeStart). Reject it, with a reason, as evidence.
    SELECT * INTO v_pending
      FROM public.organisation_regulatory_binding
     WHERE organisation_id = c_org AND status = 'PENDING_APPROVAL'
       FOR UPDATE;
    IF FOUND THEN
        UPDATE public.organisation_regulatory_binding
           SET status = 'REJECTED',
               approved_by = c_apr,
               decided_at = pg_catalog.now(),
               decision_reason = 'Superseded by V67, which binds the bootstrap tenant to '
                   || 'KE-SASRA-NWDT (ADR 0060 Q17).',
               updated_at = pg_catalog.now(),
               updated_by = c_apr,
               row_version = v_pending.row_version + 1
         WHERE id = v_pending.id;

        INSERT INTO public.configuration_change (
            organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
            entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
            new_value, value_masked, occurred_at, request_id, created_at
        ) VALUES (
            c_org, 'MIGRATION', NULL, c_apr, NULL, 'regulatory', 'ORGANISATION_REGULATORY_BINDING',
            v_pending.id, 'organisation_regulatory_binding', 'status', 'MODIFY',
            pg_catalog.to_jsonb('PENDING_APPROVAL'::text), pg_catalog.to_jsonb('REJECTED'::text),
            FALSE, pg_catalog.now(), NULL, pg_catalog.now()
        );
    END IF;

    INSERT INTO public.organisation_regulatory_binding (
        organisation_id, pack_id, effective_from, effective_to, status, requested_by, requested_at,
        approved_by, decided_at, created_at, created_by, updated_at, updated_by
    ) VALUES (
        c_org, v_pack, v_date, NULL, 'ACTIVE', c_req, pg_catalog.now(), c_apr, pg_catalog.now(),
        pg_catalog.now(), c_req, pg_catalog.now(), c_apr
    )
    RETURNING id INTO v_binding;

    INSERT INTO public.configuration_change (
        organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
        entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
        new_value, value_masked, occurred_at, request_id, created_at
    )
    SELECT c_org, 'MIGRATION', NULL, c_apr, NULL, 'regulatory', 'ORGANISATION_REGULATORY_BINDING',
           v_binding, 'organisation_regulatory_binding', c.column_affected, 'ADD', NULL,
           c.new_value, FALSE, pg_catalog.now(), NULL, pg_catalog.now()
      FROM (VALUES
        ('pack_id', pg_catalog.to_jsonb(v_pack::text)),
        ('status', pg_catalog.to_jsonb('ACTIVE'::text)),
        ('effective_from', pg_catalog.to_jsonb(pg_catalog.to_char(v_date, 'DD-MM-YYYY')))
      ) AS c (column_affected, new_value);

    -- Post-condition: exactly one ACTIVE binding of the bootstrap tenant, to NWDT, from its date.
    IF (SELECT pg_catalog.count(*) FROM public.organisation_regulatory_binding r
         WHERE r.organisation_id = c_org AND r.status = 'ACTIVE'
           AND r.effective_from = v_date AND r.effective_to IS NULL
           AND r.pack_id = v_pack AND r.id = v_binding) <> 1
    THEN
        RAISE EXCEPTION 'V67: the bootstrap tenant''s binding did not land as written';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.organisation_regulatory_binding r
         WHERE r.organisation_id = c_org AND r.status = 'PENDING_APPROVAL'
    ) THEN
        RAISE EXCEPTION 'V67: a pending binding of the bootstrap tenant survived the migration';
    END IF;
END $$;

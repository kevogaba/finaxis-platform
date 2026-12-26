-- ADR 0066 (#550): the second person on by-laws, employers, member changes and KYC reviews
-- becomes a tenant switch, so these tables no longer compare the decider with the proposer.
--
-- WHAT. Drops chk_bylaw_policy_version_second_actor (V77), chk_member_revision_second_person
-- (V88) and chk_kyc_review_second_person (V89), and replaces chk_employer_second_actor (V84),
-- which also said a withdrawal is the proposer's, with that half alone. The service enforces the
-- second person while the tenant's switch is on, which is the default.
--
-- KEPT. Every withdrawal CHECK, and chk_data_subject_request_erasure_approver (V86): erasure
-- always needs a second person (owner decision 57).
--
-- ORDER. The member-change and KYC-review services keep refusing the proposer until their own
-- switch is declared; nothing is relaxed by this file alone.
--
-- One-way once a self-decided row exists. No data, no table, no grant, no trigger. One
-- transaction, lock_timeout 5 s, asserts its post-conditions in-file.

SET LOCAL lock_timeout = '5s';

ALTER TABLE public.bylaw_policy_version
    DROP CONSTRAINT chk_bylaw_policy_version_second_actor;

ALTER TABLE public.employer
    DROP CONSTRAINT chk_employer_second_actor,
    ADD CONSTRAINT chk_employer_withdrawn_by_proposer
        CHECK (NOT proposal_withdrawn OR decided_by = proposed_by);

ALTER TABLE public.member_revision
    DROP CONSTRAINT chk_member_revision_second_person;

ALTER TABLE public.kyc_review
    DROP CONSTRAINT chk_kyc_review_second_person;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conname IN ('chk_bylaw_policy_version_second_actor', 'chk_employer_second_actor',
            'chk_member_revision_second_person', 'chk_kyc_review_second_person')
    ) THEN
        RAISE EXCEPTION 'V102 post-condition failed: a relaxed CHECK is still there';
    END IF;
    IF (
        SELECT COUNT(*) FROM pg_catalog.pg_constraint
        WHERE conname IN ('chk_employer_withdrawn_by_proposer',
            'chk_data_subject_request_erasure_approver',
            'chk_bylaw_policy_version_withdrawn', 'chk_member_revision_withdrawal')
    ) <> 4 THEN
        RAISE EXCEPTION 'V102 post-condition failed: a kept CHECK is missing';
    END IF;
END
$$;

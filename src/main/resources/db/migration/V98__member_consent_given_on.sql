-- Issue #549 (E2.20, part 549b, epic #530): the date a consent was given.
-- Design authority: docs/database/member-erd.md ("member_consent") and ADR 0062
-- ("As built (#549b)").
--
-- A legacy import records a consent only where the file states its date and method (owner
-- decision 51). recorded_at is when this system was told, so the stated date needs a column of its
-- own; every other consent leaves it null. No grant changes: the application role's INSERT on the
-- table (V86) covers the column, and nothing updates it. No trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

ALTER TABLE public.member_consent ADD COLUMN given_on DATE;

COMMENT ON COLUMN public.member_consent.given_on IS
    'When the member gave it, where a legacy import states that; recorded_at is when it was '
    'recorded here.';

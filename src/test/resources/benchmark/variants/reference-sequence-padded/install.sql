-- #419: does the planner's choice of a sequential scan on reference_sequence cause the
-- cross-tenant serialization failures? This pads the table with inert counters (codes nothing
-- reads) until the planner prefers the unique index for the allocator's
-- (organisation_id, sequence_code) lookup, then refreshes the statistics, which also invalidates
-- every cached plan on the table. A seq scan at SERIALIZABLE takes a relation-wide SIREAD lock; an
-- index scan takes page- and tuple-level ones. If the conflicts are the counter's, they fall here.
INSERT INTO public.reference_sequence
    (organisation_id, sequence_code, next_value, created_at, updated_at)
SELECT organisation.id, 'BENCH_PAD_' || pad.n, 1, pg_catalog.now(), pg_catalog.now()
FROM public.organisation
CROSS JOIN pg_catalog.generate_series(1, 2000) AS pad (n)
ON CONFLICT (organisation_id, sequence_code) DO NOTHING;
ANALYZE public.reference_sequence;

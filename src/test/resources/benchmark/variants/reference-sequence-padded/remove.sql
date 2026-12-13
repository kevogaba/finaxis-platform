DELETE FROM public.reference_sequence WHERE sequence_code LIKE 'BENCH\_PAD\_%';
ANALYZE public.reference_sequence;

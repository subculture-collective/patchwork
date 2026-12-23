-- Jetstream v2 numbers events separately on each server, so a saved number can
-- mean a different moment on the next connection. Save the event time instead.
ALTER TABLE public.indexer_checkpoints
    DROP CONSTRAINT IF EXISTS indexer_checkpoints_cursor_source_check;
ALTER TABLE public.indexer_checkpoints
    ADD CONSTRAINT indexer_checkpoints_cursor_source_check CHECK (
        cursor_source IN (
            'jetstream-v1-time-us', 'jetstream-v2-seq', 'jetstream-v2-time-us'
        )
    );
-- heartbeat_at is the time of the last event applied while the indexer was
-- live, so everything before it is already projected. If it is too old to
-- resume from, the indexer rebuilds from the archive when it starts.
INSERT INTO public.indexer_checkpoints (
    id, cursor, cursor_source, saved_at, sequence
)
SELECT 'jetstream-v2-time-us',
       (EXTRACT(EPOCH FROM heartbeat_at) * 1000000)::BIGINT,
       'jetstream-v2-time-us', NOW(), 1
FROM public.indexer_projection_state
WHERE heartbeat_at IS NOT NULL
  AND EXISTS (
      SELECT 1 FROM public.indexer_checkpoints WHERE id = 'jetstream-v2-seq'
  )
ON CONFLICT (id) DO NOTHING;

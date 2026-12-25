-- Lets a source go back to what it said before (#634).
--
-- A run is one reading of a source. If a source says A, then B, then A again, the third
-- reading needs a run of its own, which closes the pending changes to B. Two runs can
-- therefore carry the same raw bytes. A reading that repeats the newest one still adds none.
--
-- Compatibility: the previous API version finds an earlier run with the same bytes and
-- treats the reading as a repeat, as before.
-- Backfill: none. Pending changes stay as they are.
-- Rollback: run the previous API version on this schema. The constraint can only come back
-- while no source has two runs with the same bytes.

ALTER TABLE source_refresh_runs DROP CONSTRAINT source_refresh_runs_source_id_raw_sha256_key;

-- Records who collected a fact about a service, so that the same person cannot approve it (#620).
--
-- A fact was collected by one account or by one named automated source. Neither is part of the
-- recorded evidence or its hash. Account deactivation clears the account.
--
-- Compatibility: the previous API version writes evidence without a collector, which this version
-- shows as "not recorded" and lets every independent reviewer decide.
-- Backfill: none. Nobody recorded who collected the older evidence.
-- Rollback: run the previous API version on this schema and keep the columns.

ALTER TABLE directory_assertions
    ADD COLUMN collector_did TEXT CHECK(char_length(collector_did) BETWEEN 1 AND 500),
    ADD COLUMN collector_source TEXT CHECK(char_length(collector_source) BETWEEN 1 AND 100),
    ADD CONSTRAINT directory_assertion_one_collector CHECK(num_nonnulls(collector_did,collector_source) <= 1);
CREATE INDEX directory_assertion_collector ON directory_assertions(collector_did)
    WHERE collector_did IS NOT NULL;

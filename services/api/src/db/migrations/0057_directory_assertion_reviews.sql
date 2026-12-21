-- Reviewer decisions on immutable directory assertions. The API only inserts rows;
-- the latest revision per assertion overrides its intake review and conflict state.
-- Account deactivation clears the reviewer and reason together.

CREATE TABLE directory_assertion_reviews (
    assertion_id TEXT NOT NULL REFERENCES directory_assertions(id),
    revision INTEGER NOT NULL CHECK(revision > 0),
    PRIMARY KEY(assertion_id, revision),
    decision TEXT NOT NULL CHECK(decision IN ('accept','reject','flag-conflict','resolve-conflict')),
    review_state TEXT NOT NULL CHECK(review_state IN ('pending','reviewed','rejected')),
    conflict_state TEXT NOT NULL CHECK(conflict_state IN ('none','open','resolved')),
    reviewer_did TEXT CHECK(char_length(reviewer_did) BETWEEN 1 AND 500),
    reason TEXT CHECK(char_length(reason) BETWEEN 10 AND 2000),
    CHECK((reviewer_did IS NULL) = (reason IS NULL)),
    -- Wall-clock time, so a later revision never records an earlier time than one before it.
    decided_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX directory_assertion_review_reviewer ON directory_assertion_reviews(reviewer_did)
    WHERE reviewer_did IS NOT NULL;

-- The independence check starts from a reviewer's claimed listings and walks the directory graph.
CREATE INDEX public_resource_listing_claimed_by ON public_resource_listings(claimed_by_organization_id)
    WHERE claimed_by_organization_id IS NOT NULL;
CREATE INDEX directory_service_organization ON directory_services(organization_id)
    WHERE organization_id IS NOT NULL;
CREATE INDEX directory_service_location_place ON directory_service_locations(place_id);

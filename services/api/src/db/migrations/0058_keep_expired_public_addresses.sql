-- A public-source address stays visible after its evidence expires, dated with its last
-- check, unless the source's latest read casts doubt on it or the listing is a shelter.

ALTER TABLE public_resource_listings
    -- Why the source's latest read did not confirm this address; NULL while nothing contradicts it.
    ADD COLUMN address_doubt TEXT
        CHECK (address_doubt IN ('absent-from-source','changed-at-source','not-confirmed')),
    ADD COLUMN is_shelter BOOLEAN NOT NULL GENERATED ALWAYS AS (
        COALESCE(source_snapshot->>'category' = 'shelter', FALSE)
        OR COALESCE(source_snapshot->>'name' ~* 'shelter|safe ?house|domestic violence', FALSE)
    ) STORED;

-- Every source was read again on 2026-12-06, so a listing still dated before then was not
-- confirmed. A pending review item says why, or shows that the address itself is unchanged.
UPDATE public_resource_listings l SET address_doubt = CASE
        WHEN pending.disposition = 'missing-review' THEN 'absent-from-source'
        WHEN pending.changed_fields && ARRAY['streetAddress','city','state','postalCode','latitude','longitude']
            THEN 'changed-at-source'
        ELSE 'not-confirmed' END
    FROM public_resource_listings base
    LEFT JOIN LATERAL (SELECT disposition, changed_fields FROM source_refresh_candidates c
        WHERE c.resource_uri = base.resource_uri AND c.status = 'pending'
        ORDER BY c.created_at DESC LIMIT 1) pending ON TRUE
    WHERE base.resource_uri = l.resource_uri
        AND l.source_retrieved_at < '2026-12-01'
        AND (pending.disposition IS NULL OR pending.disposition = 'missing-review'
            OR pending.changed_fields && ARRAY['streetAddress','city','state','postalCode','latitude','longitude']);

CREATE OR REPLACE VIEW eligible_public_resource_addresses AS
SELECT e.resource_uri, e.street_address, e.latitude, e.longitude,
    e.approval_expires_at AS valid_until, 'reviewed'::text AS basis, NULL::text AS source_url
FROM exact_public_address_requests e
WHERE e.status='approved' AND NOT e.confidential_facility AND e.approval_expires_at>NOW()
AND EXISTS(SELECT 1 FROM verification_applications v WHERE v.subject_type='organization'
    AND v.organization_id=e.organization_id AND v.subject_ref=e.organization_id::text AND v.status='approved' AND v.expires_at>NOW())
AND EXISTS(SELECT 1 FROM verification_applications v WHERE v.subject_type='resource'
    AND v.organization_id=e.organization_id AND v.subject_ref=e.resource_uri AND v.status='approved' AND v.expires_at>NOW())
AND EXISTS(SELECT 1 FROM organization_resource_stewardships s WHERE s.organization_id=e.organization_id
    AND s.resource_uri=e.resource_uri AND s.status='active')
UNION ALL
-- valid_until may be in the past here: readers must show such an address with its last check.
SELECT resource_uri, street_address, latitude, longitude, source_expires_at,
    'public-source'::text, source_url
FROM public_resource_listings
WHERE listed AND (source_expires_at>NOW() OR (address_doubt IS NULL AND NOT is_shelter));

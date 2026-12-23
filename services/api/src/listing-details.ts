/**
 * What a listing shows the public, as SQL over public_resource_listings l and its projection p.
 * A provider confirms exactly this, so a later change to any part ends the confirmation.
 */
export const shownListingDetails = `jsonb_build_object('name',p.name,'openHours',p.open_hours,
    'eligibilityNotes',p.eligibility_notes,'url',p.contact->>'url','phone',p.contact->>'phone',
    'streetAddress',(SELECT a.street_address FROM eligible_public_resource_addresses a
        WHERE a.resource_uri=l.resource_uri ORDER BY a.basis DESC,a.valid_until DESC LIMIT 1))`;

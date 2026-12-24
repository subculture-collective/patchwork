/**
 * What a listing shows the public, as SQL over public_resource_listings l and its projection p.
 * A provider confirms exactly this, so a later change to any part ends the confirmation.
 */
export const shownListingDetails = `jsonb_build_object('name',p.name,'openHours',p.open_hours,
    'eligibilityNotes',p.eligibility_notes,'url',p.contact->>'url','phone',p.contact->>'phone',
    'streetAddress',(SELECT a.street_address FROM eligible_public_resource_addresses a
        WHERE a.resource_uri=l.resource_uri ORDER BY a.basis DESC,a.valid_until DESC LIMIT 1))`;

/**
 * The words a listing is found by after an edit, as SQL for an UPDATE of its projection where
 * $1 is the listing, $2 its new name and $4 its new notes. The category, services and address
 * come along as the importer indexed them, so an edited listing stays in the same searches.
 */
export const editedListingSearchText = `lower(concat_ws(' ',$2::text,category,(SELECT concat_ws(' ',
    (SELECT string_agg(service,' ') FROM jsonb_array_elements_text(l.source_snapshot->'services') service),
    l.street_address) FROM public_resource_listings l WHERE l.resource_uri=$1),$4::text))`;

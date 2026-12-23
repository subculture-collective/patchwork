-- A link that lets a provider without an account confirm or correct one public listing.
-- A reviewer makes it and sends it to a contact the provider publishes; only a hash is kept.

CREATE TABLE resource_provider_links (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    resource_uri TEXT NOT NULL REFERENCES public_resource_listings(resource_uri) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    -- Where the reviewer said it would be sent, and the public page that shows that contact.
    recipient TEXT NOT NULL,
    recipient_url TEXT NOT NULL,
    created_by TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT NOW()+INTERVAL '30 days',
    confirmed_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX resource_provider_links_listing ON resource_provider_links(resource_uri,created_at);

-- What the provider sent through a link: the changes to apply, and the details they confirm.
ALTER TABLE resource_corrections ADD COLUMN provider_answer JSONB;

-- The details as the provider confirmed them. The date is shown only while they are unchanged.
ALTER TABLE public_resource_listings
    ADD COLUMN provider_confirmed_at TIMESTAMPTZ,
    ADD COLUMN provider_confirmed_details JSONB;

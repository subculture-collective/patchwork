-- Phones that registered an APNs or FCM token for one account. Rows exist only while
-- registered: sign-out, removal, deactivation and expiry delete them, token included.

CREATE TABLE notification_installations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    -- The preferences row holds the push opt-in, and deactivation deletes it. The cascade
    -- also covers an API version that does not know this table.
    owner_did TEXT NOT NULL REFERENCES account_preferences(did) ON DELETE CASCADE,
    -- The app's random ID proves control of the phone, so only its hash is kept.
    installation_id_hash TEXT NOT NULL UNIQUE,
    platform TEXT NOT NULL CHECK (platform IN ('apns', 'fcm')),
    environment TEXT CHECK (environment IN ('sandbox', 'production')),
    token TEXT NOT NULL,
    -- Unique by hash so a conflict never writes the token to the database log.
    token_hash TEXT NOT NULL UNIQUE,
    session_id_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    CHECK ((platform = 'apns') = (environment IS NOT NULL))
);
CREATE INDEX notification_installations_owner ON notification_installations(owner_did, updated_at);
CREATE INDEX notification_installations_session ON notification_installations(session_id_hash);
CREATE INDEX notification_installations_expiry ON notification_installations(expires_at);

-- Revoking a session ends what it registered, whichever API version revokes it.
-- Expired sessions are deleted, not revoked, so session expiry does not fire this.
CREATE FUNCTION end_session_notification_installations() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM notification_installations WHERE session_id_hash = NEW.session_id_hash;
    RETURN NULL;
END;
$$;
CREATE TRIGGER end_session_notification_installations
    AFTER UPDATE OF revoked_at ON patchwork_browser_sessions
    FOR EACH ROW WHEN (OLD.revoked_at IS NULL AND NEW.revoked_at IS NOT NULL)
    EXECUTE FUNCTION end_session_notification_installations();

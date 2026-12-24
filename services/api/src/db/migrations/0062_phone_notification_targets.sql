-- Lets the outbox deliver to registered phones (#294, #295).
--
-- Compatibility: phones get channel names of their own. The previous API version asks the
-- view only for 'email' and 'push', so it queues nothing for them, and its registrations
-- get a version from the column default. A previous worker that runs beside a new one marks
-- a phone's queued attempt as skipped; it cannot send it or remove the phone.
-- Backfill: every existing phone gets a version. No attempt for a phone exists yet.
-- Rollback: run the previous API version on this schema. Nothing has to be undone.

ALTER TABLE notification_installations
    ADD COLUMN target_version UUID NOT NULL DEFAULT gen_random_uuid();

-- The apps register again whenever they open, mostly with the same token. That renewal
-- must not drop messages already queued, so only a real change rotates the version.
CREATE TRIGGER rotate_installation_version
    BEFORE UPDATE ON notification_installations
    FOR EACH ROW WHEN (
        (OLD.owner_did, OLD.platform, OLD.environment, OLD.token)
        IS DISTINCT FROM (NEW.owner_did, NEW.platform, NEW.environment, NEW.token)
    )
    EXECUTE FUNCTION rotate_notification_target_version();

ALTER TABLE notification_delivery_attempts
    DROP CONSTRAINT notification_delivery_attempts_channel_check,
    ADD CONSTRAINT notification_delivery_attempts_channel_check
        CHECK (channel IN ('email', 'push', 'fcm', 'apns-sandbox', 'apns-production'));

CREATE OR REPLACE VIEW eligible_notification_targets AS
SELECT e.owner_did, 'email' AS channel, e.endpoint_id AS target_id, e.target_version
FROM notification_email_endpoints e JOIN account_preferences a ON a.did = e.owner_did
WHERE e.verified_at IS NOT NULL AND e.disabled_at IS NULL AND a.notifications::jsonb->'email' = 'true'::jsonb
UNION ALL
SELECT p.owner_did, 'push', p.subscription_id, p.target_version
FROM notification_push_subscriptions p JOIN account_preferences a ON a.did = p.owner_did
WHERE p.revoked_at IS NULL AND a.notifications::jsonb->'push' = 'true'::jsonb
UNION ALL
SELECT i.owner_did, CASE i.platform WHEN 'fcm' THEN 'fcm' ELSE 'apns-' || i.environment END,
       i.id, i.target_version
FROM notification_installations i JOIN account_preferences a ON a.did = i.owner_did
WHERE i.expires_at > NOW() AND a.notifications::jsonb->'push' = 'true'::jsonb;

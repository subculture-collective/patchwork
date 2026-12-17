ALTER TABLE notification_email_endpoints ADD COLUMN target_version UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE notification_push_subscriptions ADD COLUMN target_version UUID NOT NULL DEFAULT gen_random_uuid();
-- Existing attempts have no proof of which destination was authorized.
ALTER TABLE notification_delivery_attempts ADD COLUMN target_version UUID;

CREATE FUNCTION rotate_notification_target_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.target_version := gen_random_uuid();
    RETURN NEW;
END;
$$;

CREATE TRIGGER rotate_email_version BEFORE UPDATE OF owner_did, email_address, verified_at, disabled_at
    ON notification_email_endpoints FOR EACH ROW EXECUTE FUNCTION rotate_notification_target_version();
CREATE TRIGGER rotate_push_version BEFORE UPDATE OF owner_did, endpoint, p256dh, auth_secret, revoked_at
    ON notification_push_subscriptions FOR EACH ROW EXECUTE FUNCTION rotate_notification_target_version();

CREATE VIEW eligible_notification_targets AS
SELECT e.owner_did, 'email' AS channel, e.endpoint_id AS target_id, e.target_version
FROM notification_email_endpoints e JOIN account_preferences a ON a.did = e.owner_did
WHERE e.verified_at IS NOT NULL AND e.disabled_at IS NULL AND a.notifications::jsonb->'email' = 'true'::jsonb
UNION ALL
SELECT p.owner_did, 'push', p.subscription_id, p.target_version
FROM notification_push_subscriptions p JOIN account_preferences a ON a.did = p.owner_did
WHERE p.revoked_at IS NULL AND a.notifications::jsonb->'push' = 'true'::jsonb;

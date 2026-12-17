ALTER TABLE request_workflows ADD COLUMN public_sync_attempt_id UUID;

-- Invalidate even when the workflow later returns to the same status.
CREATE FUNCTION invalidate_public_sync_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.public_sync_attempt_id := NULL;
    RETURN NEW;
END;
$$;

CREATE TRIGGER invalidate_public_sync_attempt
BEFORE UPDATE OF current_status ON request_workflows
FOR EACH ROW WHEN (OLD.current_status IS DISTINCT FROM NEW.current_status)
EXECUTE FUNCTION invalidate_public_sync_attempt();

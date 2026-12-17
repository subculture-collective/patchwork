ALTER TABLE moderation_queue_items
    ADD COLUMN IF NOT EXISTS needs_triage BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS moderation_report_receipts (
    subject_uri TEXT REFERENCES moderation_queue_items(subject_uri) ON DELETE CASCADE,
    report_id TEXT NOT NULL,
    result JSONB NOT NULL,
    PRIMARY KEY (subject_uri, report_id)
);

ALTER TABLE moderation_audit_records DROP CONSTRAINT IF EXISTS moderation_audit_records_action_check;
ALTER TABLE moderation_audit_records ADD CONSTRAINT moderation_audit_records_action_check
    CHECK (action IN ('delist', 'suspend-visibility', 'restore-visibility', 'reopen',
                      'open-appeal', 'start-appeal-review',
                      'resolve-appeal-upheld', 'resolve-appeal-rejected'));

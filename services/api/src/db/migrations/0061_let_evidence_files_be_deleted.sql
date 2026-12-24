-- Deleting a private file must not depend on the application that used it. RESTRICT refused
-- owners and moderators, and one such file stopped the whole scheduled clean-up. The
-- application keeps its description of the evidence, without the file.

ALTER TABLE verification_evidence_metadata
    DROP CONSTRAINT verification_evidence_metadata_attachment_id_fkey,
    ADD CONSTRAINT verification_evidence_metadata_attachment_id_fkey
        FOREIGN KEY (attachment_id) REFERENCES private_attachments(attachment_id)
        ON DELETE SET NULL;

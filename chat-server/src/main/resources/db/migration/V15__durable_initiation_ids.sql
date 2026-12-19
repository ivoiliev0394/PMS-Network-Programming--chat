-- Keep the logical initiation ID even after an upload/call has ended; never persist media seeds or resume keys.
ALTER TABLE attachments ADD COLUMN start_operation_id uuid;
ALTER TABLE attachments ADD COLUMN start_request_hash varchar(64) CHECK(start_request_hash ~ '^[0-9a-f]{64}$');
ALTER TABLE attachments ADD CONSTRAINT attachments_start_identity CHECK((start_operation_id IS NULL)=(start_request_hash IS NULL));
CREATE UNIQUE INDEX attachments_start_id ON attachments(uploader_id,start_operation_id) WHERE start_operation_id IS NOT NULL;
ALTER TABLE calls ADD COLUMN start_operation_id uuid;
CREATE UNIQUE INDEX calls_start_id ON calls(initiator_id,start_operation_id) WHERE start_operation_id IS NOT NULL;

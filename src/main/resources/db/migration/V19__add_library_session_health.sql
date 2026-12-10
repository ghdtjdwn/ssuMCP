-- Provider health for the stored library credential, the same metadata saint_sessions and
-- lms_sessions keep (V17). Without it a linked library provider could only ever report UNKNOWN.
-- Rows captured before this migration start as UNKNOWN and turn VALID on their next
-- successful authenticated call.
ALTER TABLE library_sessions ADD COLUMN health VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE library_sessions ADD COLUMN last_validated_at TIMESTAMP(6) WITH TIME ZONE;
ALTER TABLE library_sessions ADD COLUMN last_successful_call_at TIMESTAMP(6) WITH TIME ZONE;
ALTER TABLE library_sessions ADD COLUMN last_failure_at TIMESTAMP(6) WITH TIME ZONE;
ALTER TABLE library_sessions ADD COLUMN failure_code VARCHAR(64);

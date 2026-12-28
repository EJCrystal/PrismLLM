-- Older writers put the whole request's output on the final attempt.
-- Mark new per-attempt observations without rewriting retained logs or historical indexes.
ALTER TABLE request_attempts ADD COLUMN output_tokens_per_attempt boolean NOT NULL DEFAULT false;

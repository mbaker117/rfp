-- What a call really cost (spec section 8.2). From here on input_tokens are those billed at the full rate, for every
-- provider; earlier OpenAI and DeepSeek rows also counted the cached ones there.
ALTER TABLE llm_call ADD COLUMN cache_write_tokens INTEGER NOT NULL DEFAULT 0;
-- Asked in a batch, at half the price.
ALTER TABLE llm_call ADD COLUMN batch BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_llm_call_created ON llm_call(created_at);

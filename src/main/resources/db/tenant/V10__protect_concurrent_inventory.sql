-- Detect concurrent stock updates so a losing sale and its outbox roll back together.
ALTER TABLE products ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

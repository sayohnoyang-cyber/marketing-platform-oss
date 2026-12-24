-- 秒杀全链路优化：票据归因列、用户方案配额点锁表、Outbox 批量抢占列与到期复合索引。
ALTER TABLE claim_ticket
    ADD COLUMN activity_id BIGINT NULL AFTER inventory_id,
    ADD COLUMN channel_id BIGINT NULL AFTER activity_id,
    ADD COLUMN visit_id BIGINT NULL AFTER channel_id;

CREATE TABLE IF NOT EXISTS offer_user_quota (
    user_id BIGINT NOT NULL,
    plan_id BIGINT NOT NULL,
    claim_seq INT NOT NULL DEFAULT 0,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, plan_id)
);

ALTER TABLE infra_outbox_event
    ADD COLUMN claim_token VARCHAR(64) NULL AFTER last_error;

DROP INDEX idx_outbox_due ON infra_outbox_event;
CREATE INDEX idx_outbox_due ON infra_outbox_event (status, next_retry_at, id);

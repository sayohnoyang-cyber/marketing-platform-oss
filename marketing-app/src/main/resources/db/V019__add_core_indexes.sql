-- 为高并发领券、核销、异步补偿与运营监控补齐复合二级索引，并记录异步领券失败原因。
ALTER TABLE claim_ticket
    ADD COLUMN failure_reason VARCHAR(256) NULL AFTER lease_until;

CREATE INDEX idx_claim_ticket_failed_redis ON claim_ticket (status, redis_applied, id);
CREATE INDEX idx_claim_ticket_status_lease ON claim_ticket (status, lease_until);
CREATE INDEX idx_claim_ticket_inventory_status ON claim_ticket (inventory_id, status);
CREATE INDEX idx_claim_ticket_voucher ON claim_ticket (voucher_id);

CREATE INDEX idx_issued_voucher_plan_inv ON issued_voucher (plan_id, inventory_id);
CREATE INDEX idx_issued_voucher_user_inv ON issued_voucher (user_id, inventory_id);

CREATE INDEX idx_campaign_intent_voucher ON campaign_claim_intent (voucher_id);
CREATE INDEX idx_campaign_intent_activity_voucher ON campaign_claim_intent (activity_id, voucher_id);

CREATE INDEX idx_outbox_type_aggregate ON infra_outbox_event (event_type, aggregate_id);

CREATE INDEX idx_grant_batch_merchant_id ON grant_batch (merchant_id, id);

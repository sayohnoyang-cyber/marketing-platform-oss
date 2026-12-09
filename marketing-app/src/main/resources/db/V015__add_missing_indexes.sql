-- V015: 为高频查询核心表补齐缺失联合索引，避免全表扫描（表名与列名已对齐 V012-V014 最新结构）。

-- 1. claim_ticket（领取票据）：支撑超时租约票据定时回收、按券反查票据及按 request_id 查询/前缀统计
CREATE INDEX idx_claim_ticket_status_lease ON claim_ticket (status, lease_until);
CREATE INDEX idx_claim_ticket_voucher ON claim_ticket (voucher_id);
CREATE INDEX idx_claim_ticket_request ON claim_ticket (request_id);

-- 2. campaign_claim_intent（活动领券意向）：支撑核销转化归因按 voucher_id 反查活动与渠道
CREATE INDEX idx_campaign_claim_intent_voucher ON campaign_claim_intent (voucher_id);

-- 3. issued_voucher（已发卡券）：支撑按用户+库存统计已领张数与按方案+库存汇总发放量
CREATE INDEX idx_issued_voucher_user_inventory ON issued_voucher (user_id, inventory_id);
CREATE INDEX idx_issued_voucher_plan_inventory ON issued_voucher (plan_id, inventory_id);

-- 4. infra_outbox_event（本地消息表）：支撑按事件类型与聚合根编号检索投递状态
CREATE INDEX idx_outbox_type_aggregate ON infra_outbox_event (event_type, aggregate_id);

-- 5. link（短链主表）：支撑重定向按 domain + short_uri + del_time 精确命中索引
CREATE INDEX idx_link_domain_uri_del ON link (domain, short_uri, del_time);

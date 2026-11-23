-- SYNTHETIC default rules so a fresh environment is usable. Real rules are managed by product as data.
INSERT INTO discount_rules (rule_id, type, params, priority) VALUES
 ('campaign-demo',       'CAMPAIGN_OVERRIDE', '{"percent": 30, "productIds": ["promo-sku-1"]}', 10),
 ('first-order-default', 'FIRST_ORDER',       '{"percent": 20}', 10),
 ('repeat-tier-default', 'REPEAT_TIER',       '{"BRONZE": 5, "SILVER": 10, "GOLD": 15}', 10);

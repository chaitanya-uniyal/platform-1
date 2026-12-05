\set id random(1, 5000000)
SELECT first_order_eligible, repeat_tier, version FROM entitlements WHERE user_id = 'usr-' || lpad(:id::text, 7, '0');

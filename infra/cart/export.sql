-- Run against the frozen source schema using mysql --batch --raw --skip-column-names.
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
SELECT 'owner', user_id FROM cart_owner ORDER BY user_id;
SELECT 'item', user_id, sku_id, quantity FROM cart_item ORDER BY user_id, sku_id;
SELECT 'end', (SELECT COUNT(*) FROM cart_owner), (SELECT COUNT(*) FROM cart_item);
COMMIT;

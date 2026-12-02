INSERT INTO permission (permission_code,permission_name)
VALUES ('cart:maintain','购物车重建及人工修正');

INSERT INTO role_permission (role_id,permission_id)
SELECT r.id,p.id FROM `role` r CROSS JOIN permission p
WHERE r.role_code='ADMIN' AND p.permission_code='cart:maintain';

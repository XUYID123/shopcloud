# ADR-0001 · Redis 与缓存失效

状态为现状追记。安全状态与可丢缓存有不同淘汰要求，分实例运行。权限、商品及购物车写在 MySQL 事务内记录失效，由提交后删除和定时补偿应对 Redis 故障。购物车使用 Hash 与加载代号阻止在途旧值回填，缓存故障时读取 MySQL。[Redis 证据](../middleware/README.md) · [购物车旁路缓存](../agent-engineering/tasks/cart-system.md)

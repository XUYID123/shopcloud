# 购物车 Redis 旁路缓存

本文记录初版实现。当前 Hash 数据模型、失效规则及功能见[购物车系统设计](cart-system.md)。

ROUTE-05。MySQL REQUIRED，继续负责购物车条目、每人 20 种规格上限和订单扣减回执。Redis REQUIRED，按用户缓存 SKU ID 和数量，商品名称、价格和可售状态每次仍由商品服务查询。RocketMQ NOT_REQUIRED，缓存失效由购物车库的持久任务补偿。

复用 SafeCacheTemplate。逻辑 Key 为 `cart:items:{userId}`，物理 Key 使用 `shop:cart:v1` 命名空间、逻辑 Key 的 SHA-256 和数据、锁、加载代号后缀。列表最多 20 条，序列化上限 4 KiB。非空数据的 TTL 为 30 秒加最多 10 秒抖动，空购物车 TTL 为 5 秒。并发未命中由公共模板合并加载。失效同时撤销在途回填资格。Redis 故障时回源 MySQL，由 JDBC 查询超时和连接池限制压力。

PUT、DELETE 和首次扣减在各自的业务事务内登记失效。事务提交后同步尝试删除缓存。后台轮询持久任务，补偿 Redis 故障或应用退出。任务以用户为主键合并，确认时核对令牌，以保留并发提交的新任务。缓存是最终一致的。提交到失效之间有短暂陈旧窗口，连续失效失败时 TTL 提供兜底。

本地使用缓存域 Redis，默认 6381。通过 `SHOP_CACHE_REDIS_HOST`、`SHOP_CACHE_REDIS_PORT`、`SHOP_CACHE_REDIS_USERNAME` 和 `SHOP_CACHE_REDIS_PASSWORD` 配置连接。Redisson 延迟连线，应用可在 Redis 不可用时启动并回源 MySQL。缓存命中后仍按原顺序组装列表。失效后台默认每秒最多处理 50 个用户，已同步删除的缓存也允许幂等删除。MySQL 新增 Flyway V3 保存补偿队列，旧表与迁移继续有效。通过 Redis 降级与失效重试日志、待处理任务数及最老任务时间观察陈旧窗口。

2026-11-29 在隔离 MySQL 和 Redis 上运行 `infra/cart/verify_split.py`，共 43 项 Java 测试通过。购物车 HTTP 测试覆盖命中、空值 TTL、增改删后失效、写入回滚、Redis 故障时读取 MySQL 与失效重试、扣减重放。公共模板覆盖并发旧值回填。订单签名 HTTP 重放最终只扣一次，旧版数据迁移继续通过。静态检查、密钥扫描和 10 项质量脚本测试均通过。

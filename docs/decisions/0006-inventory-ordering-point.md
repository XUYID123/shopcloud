# ADR-0006 · 库存预占的定序点

状态：已采纳。两条新链路默认关闭，[M3 的异步预占](../agent-engineering/tasks/m3-order-reservation.md)仍是缺省路径。

## 上下文

异步预占经事务 Outbox 投递到 RocketMQ，再由多个消费者并发消费。先提交订单的请求不保证先拿到批次行锁，同 SKU 竞争时"谁先下单"与"谁先锁到库存"可能相反；下单接口只能返回 `PREPARING`，客户端必须轮询。秒杀类瞬时流量则相反：即使定序正确，把建单与行锁压力全部压给 MySQL 也会打穿数据库。

## 选择

按场景分两条链路，共用同一套批次账本和 `InventoryReleaseRequested` 消费者，不新增库存状态。

- 日常下单：订单事务提交 `PREPARING` 后在事务外同步调用库存服务，在 `READ_COMMITTED` 本地事务内按 FEFO 锁批次，一次算完全订单分配。成功推进 `UNPAID`，拒绝置 `FAILED`，超时或 5xx 立即进入 `CLOSING`，由既有 `PAYMENT_CLOSE → CLOSED → RELEASE` 回收，不猜测库存是否已扣减。
- 秒杀：Redis Lua 单线程原子完成活动校验、每用户限购与余量扣减，命中后写请求记录与 Outbox 并返回 202，经独立 Topic 异步建单再复用同一同步预占接口完成批次分配；失败、取消或关单时用 `SET NX EX` 幂等回补 Redis。

## 候选

- 仅保留异步预占：成本最低，顺序不可控，接口无法同步给出确定结果。
- 全部改为同步预占：顺序确定，但洪峰直打 MySQL，且库存服务故障即全站无法下单。
- 分布式锁或 RocketMQ 顺序消息：顺序消息只保证同队列内有序，需按 SKU 分片并与建单事务耦合；分布式锁把顺序问题换成锁可用性问题，未消除洪峰。

## 影响

定序点从 MQ 前移到 MySQL 行锁与 Redis 单线程。代价是新增两套开关与密钥、秒杀链路引入 Redis 依赖，并需要在 MySQL 与 Redis 之间维持最终一致（`afterCommit` 实时回补加 5 秒扫描兜底）。同步链路把库存服务纳入下单可用性链路，因此保留异步预占作为可回退路径：关闭订单侧开关即回到原行为。

## 验证

[双链路记录](../agent-engineering/tasks/dual-path-inventory-reservation.md)记录了隔离 MySQL 与 Redis 下的并发不超卖、幂等重放、失败与关单回补结果。真实 Broker 秒杀建单联调、网关端到端抢购与洪峰压测待目标环境补做。

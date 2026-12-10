# 库存预占双链路

2026-12-08，ROUTE-05。交付日常下单的同步 FEFO 预占与秒杀活动的前置扣减两条链路，解决异步预占的先后顺序不确定与大促洪峰压力。两条链路并存，默认关闭；M3 的异步预占仍是缺省路径，见 [M3 下单与库存预占](m3-order-reservation.md)。接口见[内部同步接口](../../03-接口文档.md#7-内部同步接口)和[结算与订单](../../03-接口文档.md#4-结算与订单)。

## 方案审查

定序点从 MQ 前移到同步行锁与 Redis 单线程的取舍见 [ADR-0006](../decisions/0006-inventory-ordering-point.md)。

- MySQL REQUIRED（同步预占）。`shop-inventory` 的 `POST /internal/v1/inventory/reservations` 在 `READ_COMMITTED` 本地事务内复用 `plan()` 与既有 FEFO 批次锁定：先按 SKU 升序锁汇总，再按到期日和批次 ID 锁可售批次，全订单一次算完再写分配、差额与流水，任一 SKU 不足时整体拒绝、不留部分写入。同一 `orderNo` 携带相同 `requestHash` 直接重放既有预占结果，不同 `requestHash` 返回 409 `IDEMPOTENCY_CONFLICT`。同步路径不写 `rocketmq_outbox`，避免与异步 `RESERVE` 重复执行；释放仍复用原有 `InventoryReleaseRequested` 消费者，无需新增状态。
- MySQL REQUIRED（订单侧状态机）。下单仍在事务 1 内锁用户配额、复核报价版本、写订单与幂等绑定并提交为 `PREPARING`；同步预占在事务外执行，避免长事务占用行锁。结果为 `RESERVED` 时推进 `UNPAID` 并登记 15 分钟支付期限；`REJECTED` 时置 `FAILED` 并归还配额；超时或 5xx 等结果不明时立即调用 `timeoutPreparing(orderNo, RESERVE_TIMEOUT)` 进入 `CLOSING`，由既有 `PAYMENT_CLOSE → CLOSED → RELEASE` 回收，不猜测库存是否已扣减。`CLOSING` 与 `PREPARING` 在查询接口同样返回 202。
- MySQL REQUIRED（秒杀）。订单 Flyway V7 放开 `order_main.quote_id` 为可空并新增 `seckill_campaign_id`，新建 `seckill_campaign` 与 `seckill_request`。`seckill_request` 以 `(user_id, idempotency_key)` 和 `order_no` 双唯一键约束幂等，`redis_compensated` 与状态、`updated_at` 组成补偿扫描索引。状态为 `ACCEPTED → ORDER_CREATED`，失败或关单进入 `FAILED`、`CLOSED`；`FAILED`、`CLOSED` 且未补偿的行是 Redis 回补的唯一依据。
- Redis REQUIRED（仅秒杀）。`shop:seckill:v1:stock:{campaignId}`、`shop:seckill:v1:users:{campaignId}`、`shop:seckill:v1:released:{campaignId}:{orderNo}` 三组 Key 用 Hash Tag 绑定同一 Cluster Slot。`seckill-deduct.lua` 在单线程内一次完成活动预热校验、每用户限购判断与余量扣减，返回 1/0/-1/-2 四态；Redis 不可用时 fail-closed 返回 503 `DEPENDENCY_UNAVAILABLE`，不放行未扣减请求。`seckill-release.lua` 先用 `SET NX EX` 占位再归还库存与限购计数，重复消息不会虚增库存。活动创建时按活动结束时间加 7 天设置 TTL，避免长期堆积。
- RocketMQ REQUIRED（仅秒杀建单）。新增 Topic `shop-seckill-orders-v1`、消费组 `shop-order-seckill-v1` 与事件 `SeckillOrderRequested`。抢购接口在同一事务内写 `seckill_request` 与 Outbox 后返回 202，削峰交给消费端；消费端用 `JdbcMessageInbox` 按事件 ID 去重，未通过地址、商品或配额校验时置 `FAILED` 并登记补偿，依赖类故障直接抛出交由 Broker 重投。建单成功后若启用同步预占则复用同一 `reserveSynchronously` 完成 FEFO 分配，否则退化为既有异步 `RESERVE`。
- 事务与补偿 REQUIRED。Redis 回补有两条触发路径：终态写入的 `afterCommit` 实时回补，以及每 5 秒扫描 16 条未补偿终态记录的兜底任务；回补成功才置 `redis_compensated=1`，进程在事务提交后崩溃不会漏补。
- 权限、异常、日志与并发 REQUIRED。同步预占使用 `ScopedServiceJwt` 的 `order:inventory:reserve` scope，与只读的 `order:inventory:read` 分离；秒杀管理接口按网关 RBAC 的 `inventory:write`，抢购与查询沿用 `order:create`、`order:read:own`，示例规则见 `infra/security/examples/rbac-rules.json`。新增错误码 `STOCK_NOT_ENOUGH`（422）与 `SECKILL_LIMIT_EXCEEDED`（409）。操作日志使用 `INVENTORY_SYNC_RESERVE`、`SECKILL_CAMPAIGN_CREATE`、`SECKILL_ORDER_SUBMIT` 三个 BizLog action，消费日志记录订单号、事件 ID 与是否首次投递。
- 缓存与读模型 NOT_REQUIRED。两条链路都不新增业务缓存，查询仍读 MySQL 权威节点；Redis 只承担秒杀配额这一短期可变状态。

## 取消的同步快路径

2026-12-10 补齐。取消原本只有“转 `CLOSING` → 发 `PAYMENT_CLOSE` → 等 `PAYMENT_CLOSED`”的异步链路，用户拿 202 后要轮询才知道结果；与下单的同步预占不对称。现在增加一条同步快路径，异步链路完整保留为兜底。

- 支付侧 `POST /internal/v1/payments/orders/{orderNo}/close`，`ScopedServiceJwt` 校验 `order:payment:close`，与 `order:payment:read` 分离。MQ 消费与同步接口共用同一个 `doClose`：先 `claim` 控制行并按用户、金额、币种校验，已 `CLOSED` 直接返回、已 `PAID` 不关单，其余落 `payment_session` 关闭并照常发 `PAYMENT_CLOSED`。**回执不能省**——同步调用超时但支付侧实际关成功时，这条消息是订单侧唯一的救命绳。
- 订单侧 `OrderPaymentCloseClient`（Feign，`shop.order.sync-close.enabled`）在取消事务提交后调用，携带事务内锁到的用户、金额、币种。返回 `CLOSED` 时新开事务锁订单，确认仍是 `CLOSING` 后复用 `completeClose`（置 `CLOSED`、申请 `SUCCEEDED`、归还配额、发 `RELEASE`、秒杀单联动补偿），接口返回 200。
- 返回 `PAID`、超时、5xx 或响应不可解析时不做任何额外动作，保持 `CLOSING` 并返回 202；事务内已入队的 `PAYMENT_CLOSE` 继续走原异步路径。`PAID` 场景由随后的 `PAYMENT_SUCCEEDED` 把订单推成 `PAID`，`completePaid` 同步把申请置 `REJECTED(ALREADY_PAID)`。
- 幂等不变：取消申请仍以 `uk_cancel_order(order_no)` 唯一，重复请求返回同一 `cancellationNo`；`completeClose` 只在 `CLOSING` 生效，同步与异步谁先到都只结算一次。
- 配置：订单侧 `SHOP_ORDER_SYNC_CLOSE_ENABLED`、`SHOP_ORDER_SYNC_CLOSE_PAY_URL`、`SHOP_ORDER_SYNC_CLOSE_KEY_LOCATION`；支付侧 `SHOP_ORDER_SYNC_CLOSE_PUBLIC_KEY_LOCATION`（默认复用 `SHOP_ORDER_PAY_SIGNING_PUBLIC_KEY_LOCATION`）。两侧默认关闭，开启顺序为先支付后订单，回滚相反。
- 卡单兜底：V8 迁移给 `order_main` 增加 `close_requested_at`、`close_attempts` 与 `(order_status, close_requested_at)` 索引。`startClose` 写入时间戳并清零计数；每 30 秒扫描 `CLOSING` 且 `close_requested_at` 超过 60 秒的订单，重发 `PAYMENT_CLOSE` 后刷新时间戳、计数加一，每轮最多 4 单。重发只改这两个字段、不动订单状态，支付侧按订单号幂等，因此重复投递既不会多关一次也不会多次释放库存；计数同时用于 `ORDER_CLOSE_RESEND` 告警日志，便于发现长期无法关闭的订单。

## 模拟渠道

真实渠道的关单是“受理后异步确认”，与当前“本地立即关单”不同。为在接渠道前验证这条路径，支付服务增加渠道模式开关 `shop.pay.channel.mode`：

- `SYNC`（默认）：关单在本地事务内完成，`closeByOrder` 返回 `CLOSED`，订单当场结算。
- `ASYNC`：`closeByOrder` 只登记关单意图（`payment_control.close_requested` 与 `close_requested_at`，V2 迁移加列），返回 `CLOSING`。渠道确认任务每秒扫描超过 `shop.pay.channel.confirm-delay-ms`（默认 2000）仍未确认的请求，模拟渠道回调：落 `payment_control.state='CLOSED'`、发 `PAYMENT_CLOSED`，日志 `CHANNEL_CLOSE_CONFIRMED`。

`ASYNC` 下的链路与真实渠道一致：取消请求拿 202，订单停在 `CLOSING`，渠道确认后由 `PAYMENT_CLOSED` 收口；期间 `createMockEvent` 因 `closeRequested` 拒绝支付，模拟“关单中不可付款”。接真实渠道时只需把 `confirmChannelCloses` 的确认来源换成渠道回调或主动查询，订单侧与协议都不用改。

## 启用

1. 用 `java infra/security/GenerateInternalJwtKeys.java infra/local-secrets order-inventory` 生成或复用订单到库存的服务密钥对。
2. 库存服务设置 `SHOP_INVENTORY_SYNC_RESERVE_ENABLED=true`，并提供 `SHOP_INVENTORY_SYNC_RESERVE_PUBLIC_KEY_LOCATION`（默认复用 `SHOP_ORDER_INVENTORY_SIGNING_PUBLIC_KEY_LOCATION`）。
3. 订单服务设置 `SHOP_ORDER_SYNC_RESERVE_ENABLED=true`、`SHOP_ORDER_SYNC_RESERVE_INVENTORY_URL`（默认复用 `SHOP_ORDER_INVENTORY_URL`）与 `SHOP_ORDER_SYNC_RESERVE_KEY_LOCATION`（默认复用 `SHOP_ORDER_INVENTORY_SIGNING_PRIVATE_KEY_LOCATION`）。两项开关需先库存后订单开启，回滚顺序相反；只开订单侧会因验签失败把所有订单打成 `CLOSING`。
4. 秒杀需在订单服务设置 `SHOP_ORDER_SECKILL_ENABLED=true`，并配置 `SHOP_ORDER_REDIS_HOST/PORT/PASSWORD`（默认 6381 业务 Redis）。订单 Flyway V7 需先执行。网关已放行 `/api/v1/seckill/**` 与 `/api/v1/admin/seckill/**`。
5. 在 RocketMQ 创建 Topic `shop-seckill-orders-v1` 与消费组 `shop-order-seckill-v1`，并按现有方式配置 `SHOP_ORDER_ROCKETMQ_*`。未启用 RocketMQ 时抢购请求会停在 `ACCEPTED`，运营可查 `seckill_request` 与 `rocketmq_outbox` 积压。
6. 将示例规则中的 `seckill-campaign-create`、`seckill-order-create`、`seckill-order-read` 合入 RBAC 文档并按版本发布，已有权限快照按原 TTL 刷新。
7. 同步关单：支付服务设置 `SHOP_ORDER_SYNC_CLOSE_PUBLIC_KEY_LOCATION`（默认复用 `SHOP_ORDER_PAY_SIGNING_PUBLIC_KEY_LOCATION`），订单服务设置 `SHOP_ORDER_SYNC_CLOSE_ENABLED=true`、`SHOP_ORDER_SYNC_CLOSE_PAY_URL` 与 `SHOP_ORDER_SYNC_CLOSE_KEY_LOCATION`。先支付后订单开启，回滚相反。
8. 渠道模式：`SHOP_PAY_CHANNEL_MODE=SYNC|ASYNC`，默认 `SYNC`。演示真实渠道形态时设 `ASYNC`，并用 `SHOP_PAY_CHANNEL_CONFIRM_DELAY_MS` 控制模拟确认延迟。

## 验收

- 在隔离 MySQL 8.0（13309）与 Redis 5.0（16381）中运行 `mvnw.cmd -B -f pom.xml -pl shop-inventory,shop-order -am -Dtest=StockBatchIntegrationTests,ReservationIntegrationTests,SyncReservationIntegrationTests,ShopOrderApplicationTests,CheckoutQuoteServiceTests,OrderDependencyGuardTests,OrderCartCleanupIntegrationTests,SyncReserveOrderIntegrationTests,SeckillIntegrationTests -Dsurefire.failIfNoSpecifiedTests=false test`，库存 14 项、订单 14 项全部通过，退出码 0。
- 同步预占用例覆盖缺 JWT 与错误 scope 均返回 401、跨批次 FEFO 分配（先到期批次取满再取下一批）、同 hash 重放不重复扣减、换 hash 返回 409、8 线程并发不超卖（5 件库存恰好 2 成功 6 拒绝），以及同步预占后可被既有 `RELEASE` 正常释放。
- 订单侧用例覆盖同步预占成功推进 `UNPAID`、库存不足转 `FAILED` 并归还配额、预占超时进入 `CLOSING`，以及未启用开关时回落到异步 `RESERVE` 的既有行为。
- 秒杀用例覆盖活动创建与 Redis 预热、Lua 限购与售罄拒绝、异步建单后 FEFO 分配、失败与关单的幂等回补（重复回补不虚增库存）。
- 取消同步关单用例 6 项通过（`SyncCloseOrderIntegrationTests`，下游用 HTTP 桩）：关单成功在同一次请求内返回 200，订单 `CLOSED`、申请 `SUCCEEDED`、配额归零、`RELEASE` 入队；支付服务 503 时返回 202，订单停在 `CLOSING` 且 `PAYMENT_CLOSE` 已在 outbox；渠道已收款时返回 202 且不改订单；渠道返回 `CLOSING`（处理中）时保持 `CLOSING` 并返回 202；同幂等键重复取消返回同一 `cancellationNo` 且只结算一次；`CLOSING` 超过 60 秒后重发一次 `PAYMENT_CLOSE`、`close_attempts=1`，紧接着再扫不重复投递。订单侧回归 20 项、支付单测 2 项同时通过。
- 模拟渠道用例 1 项通过（`ChannelCloseIntegrationTests`，`ASYNC` 模式）：关单返回 `CLOSING` 且 `payment_control` 保持 `OPEN`、`close_requested=TRUE`、无回执；把请求时间拨到阈值前并触发确认后落 `CLOSED`、恰好一条 `PaymentClosed`；重复关单返回 `CLOSED` 且不重复发回执。
- 网关 `GatewayRoutingTests` 3 项通过，`/api/v1/seckill/**`、`/api/v1/admin/seckill/**` 正确路由到 shop-order；`shop-common` 与 `shop-messaging` 既有测试保持通过。
- 未验证：真实 RocketMQ Broker 下的秒杀建单联调、真实网关端到端抢购、目标硬件下的秒杀压测与 Redis Cluster 多分片行为。以上按 [M6 稳定性](m6-stability.md) 与容量计划在目标环境补做。

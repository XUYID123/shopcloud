# 会话交接

更新于 **2026-12-10**。M6 的运行配置、本机故障验收与容量样本见[稳定性与扩容记录](docs/agent-engineering/tasks/m6-stability.md)。正式容量验收需要按[实施计划](docs/04-实施与验收.md#4-容量验收方法)准备目标硬件、隔离数据集及副本拓扑，再运行稳态压测。

CRM 商品本机导入与只读页面验收已于 2026-11-20 交付。重启方式和验证证据见[客户商城与 CRM 商品导入](docs/agent-engineering/tasks/shop-web-catalog-import.md)。

库存预占双链路已于 2026-12-08 交付，同步预占与秒杀链路默认关闭。待补真实 Broker 秒杀建单联调、网关端到端抢购与目标环境洪峰压测；开启顺序为先库存后订单，回滚相反。见[库存预占双链路](docs/agent-engineering/tasks/dual-path-inventory-reservation.md)。

取消订单的同步关单已于 2026-12-10 补齐，与同步预占对称，默认关闭。开启后取消请求在支付服务确认关闭时直接返回 200 和 `CLOSED`，超时或渠道处理中仍返回 202 并回落到 `PAYMENT_CLOSE` 回执。`CLOSING` 卡单由 V8 迁移加 30 秒扫描、60 秒重发兜底，`ORDER_CLOSE_RESEND` 日志可用于发现长期无法关闭的订单。

支付服务新增渠道模式 `SHOP_PAY_CHANNEL_MODE`（默认 `SYNC`）。设 `ASYNC` 可模拟真实渠道“受理后异步确认”：关单返回 `CLOSING`，订单停在 `CLOSING`，确认任务到期后落 `CLOSED` 并回执。接微信/支付宝时替换 `confirmChannelCloses` 的确认来源即可，订单侧与协议不变。开启顺序为先支付后订单。

只在重要未完成任务需要交接时更新本页。其他任务按当前请求与[任务路由](docs/agent-engineering/workflows/task-routing.md)处理。

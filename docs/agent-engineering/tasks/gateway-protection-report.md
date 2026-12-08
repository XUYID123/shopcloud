# 网关限流和防刷观测

主流程为 ROUTE-10，结合 ROUTE-11。任务包括 Java 日志适配、隔离 HTTP 验证和 A–F 统计。授权范围为本机测试夹具、日志和统计产物。

| 检查项 | 判断 |
| --- | --- |
| MySQL 和事务 | NOT_REQUIRED。HTTP 替身接收购物车流量，采集与对账无业务持久化。 |
| Redis | REQUIRED。使用现有 Redis Lua 滑动窗口、临时封禁和购物车令牌桶。脚本返回值带判定时已知的计数和余量，Redis Key、TTL、更新条件和原子性沿用现有实现。Redis 不可用时使用原有 503 拒绝保护。 |
| RocketMQ | NOT_REQUIRED。网关判定和日志无队列或业务事件。 |
| 测试标记与身份 | REQUIRED。测试配置允许客户端标记参与统计，入口清除该头再转发。用户身份取自鉴权上下文，IP 取自已有可信代理解析器。 |
| 并发和对账 | REQUIRED。每个 HTTP 尝试生成 attempt_id，响应完成或异常提交用一次性状态输出 access。trace_id 与 attempt_id 共同关联判定和访问。Redis 脚本仍在同一次原子操作内消耗额度。 |

本机复现方法和 CSV 字段见[实验入口](../../../performance/gateway/README.md)。实测记录、未验证项和场景结论见[报告](../../../performance/gateway/report.md)。

## 验证记录

- 2026-12-02 使用 Java 17、Maven 离线缓存、Redis 5.0.14.1 和真实 WebFlux 进行本机测试。购物车下游为 HTTP 替身，权限使用独立 Redis 与测试用户和签名密钥。
- T1–T7 的 8000 次请求保留原始 JSON Lines。T7 重启 Redis 后的首次恢复探针返回 503，判定记录 TIMEOUT。T8–T9 在新建的隔离实例上续跑。首轮 T8 发现一条 Sentinel 429 被归类为网关错误，修正判定日志时机并复跑后，最终报告使用复跑结果。
- ClientIpResolver、网关访问日志、请求入口、网关异常处理与 Nacos 规则解析共通过 22 项定向测试。Sentinel 真实 429 日志关联与续跑测试通过 2 项。商品分类验收脚本通过 PowerShell 语法解析和结构化日志查询验证，完整的多服务验收需要 Docker 和 MySQL。
- 统计脚本通过缺失、重复、额外尝试、429 归类与分位数检查。以同一份输入重新生成报告和三份 CSV，逐字节一致。9400 次请求与 15 个接口分钟窗口全部对平。

本机证据位于 shop-gateway/target/gateway-observation-verified。首轮的故障与原始突发结果保留在 shop-gateway/target/gateway-observation-final。Redis 故障恢复时延、动态规则加载失败、验证码与真实下游容量仍无完整验收数字。

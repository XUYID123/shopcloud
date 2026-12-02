# 购物车服务拆分

MySQL REQUIRED。购物车用户行串行化修改，订单号唯一回执与数量扣减同事务。订单侧登记任务与预占结果同事务，短事务领取任务后释放锁再发 HTTP，超时后重试。Redis 与新增 RocketMQ 协议 NOT_REQUIRED，沿用网关 RBAC 与订单任务。内部调用以专用密钥绑定服务、请求路径和内容指纹。历史迁移保留，切换需要冻结旧购物车写入和清理 worker。

## 服务内部的 MVC 三层

购物车服务按 `controller`、`service`、`repository` 分层。Controller 接收公开购物车请求及内部扣减请求，Service 管理业务校验、写事务与扣减幂等，Repository 使用 JdbcTemplate 操作购物车库。请求 DTO、响应 VO、Feign 客户端和验签配置分别放入 `dto`、`vo`、`client`、`config`。

商品服务的购物车元数据入口经 ProductQueryService 调用 SkuMapper。订单清理任务由 OrderCartCleanup 编排，OrderStore 持久化任务，CartCleanupClient 调用购物车服务。分层整理沿用现有权限、异常映射、日志、事务隔离级别及重试机制。验收复用公开路由和跨服务扣减回归。

分层调整后，隔离环境重新执行 `infra/cart/verify_split.py`。18 项 Java 测试通过，校验旧版清理任务升级、重复导入及签名 HTTP 重试。购物车扣减提交后丢弃响应，重试完成时数量仍为 3 袋。静态门禁和密钥扫描通过。

## 本机启动

shop-cart 从自己的 compose.yaml 启动 MySQL，默认 3312 / flour_cart，HTTP 端口 8083。shop-order 继续使用 3310 / flour_order。Nacos 中注册 shop-cart，网关 shop-cart-api 指向 lb://shop-cart。前端购物袋目前保存在浏览器本地。本机旁路缓存使用网关 Compose 的缓存 Redis（默认 6381），配置和故障行为见[购物车旁路缓存](cart-cache-aside.md)。

从仓库根执行下列密钥生成命令。商品服务启用 SHOP_PRODUCT_CART_LOOKUP_ENABLED=true。购物车加载 cart-product 私钥、网关公钥和 order-cart-cleanup 公钥；商品服务加载 cart-product 公钥；订单服务加载 order-cart-cleanup 私钥。密钥通过服务配置注入。已有购物车 RBAC 规则使用 shop-cart-api 路由 ID。
```powershell
java infra/security/GenerateInternalJwtKeys.java infra/local-secrets cart-product
java infra/security/GenerateInternalJwtKeys.java infra/local-secrets order-cart-cleanup
```
按本地开发说明启动 Nacos、网关、用户及商品服务，再从 shop-cart 模块启动 ShopCartApplication。库存预占联调按 M3 配置启动订单、库存和 RocketMQ。内部 PUT /internal/v1/cart/deductions/{fingerprint} 由专用短期 JWT 绑定路径，指纹覆盖订单号、用户和按 SKU 排序的购买明细。注册应用名为 shop-cart。订单进程可以设置 SHOP_CART_CLEANUP_URL 指定测试地址，默认通过服务发现。

## 数据切换

1. 备份订单库，准备独立 flour_cart。用新服务在隔离流量下执行购物车 Flyway。历史订单 V1–V5 校验和保留；V6 给已有清理任务增加领取时间与 Trace 字段。待清理任务和完成标志均留在 flour_order。
2. 暂停购物车入口、旧订单实例和清理 worker，等待在途事务结束。保持切换窗口内只有一个写入方。保存冻结时的两个表和待处理订单号。
3. 用 MySQL 客户端从旧库运行 [export.sql](../../../infra/cart/export.sql)，使用 --batch --raw --skip-column-names 保存输出。脚本在一致性快照内导出用户、明细和计数。传给 [import_sql.py](../../../infra/cart/import_sql.py) 生成目标 SQL，生成成功后用目标库账号执行。两个 MySQL 实例可位于不同主机。以下为带 mysql_config_editor 登录配置的 shell 示例。任一阶段失败即停止，mysql 批处理保持默认遇错退出。
```sh
mysql --login-path=old-order --batch --raw --skip-column-names flour_order < infra/cart/export.sql > cart.tsv &&
python infra/cart/import_sql.py < cart.tsv > cart-import.sql &&
mysql --login-path=new-cart flour_cart < cart-import.sql
```
4. 导入事务逐项比对联合主键和数量，并核对两个表行数。冻结期间可重复执行。目标库出现多余行、数量冲突或已有扣减回执时终止导入。复核两个库的 COUNT(*)、SUM(quantity) 及导出明细。验收完成后启用新商品验签、购物车路由、新订单 worker，再开放流量。监控待处理任务数、最老未完成任务及失败日志。
5. 回滚前再次冻结加购、下单和预占结果处理。若新库尚未接流量，可直接恢复旧版本；已有新写入时，先让新 worker 处理积压并停止，核对购物车扣减回执与订单任务完成标志。对已扣减但未标记的订单，通过新 worker 重放确认。备份两侧后用暂存表把新库 cart_owner、cart_item 的完整快照同步回旧库，包含新增、修改及已删除项。逐行对账后恢复旧订单、旧商品签名配置与网关路由。保留回执和备份用于核查，避免恢复旧 worker 时重复扣减。

## 隔离验收结果

2026-11-28，执行 `python infra/cart/verify_split.py --maven <mvn> --maven-repo target/harness-maven-upgrade`。随机 Compose 项目运行 MySQL、两套 Redis 和独立购物车 JVM。共 18 项 Java 测试通过（网关 3、商品 1、购物车 7、订单及结算 7）。代理对同一签名请求依次返回 503、504、200，第二次在购物车已提交后丢弃成功响应。订单保持 UNPAID，任务最终完成，数据库数量从 5 袋变为 3 袋。

相同源快照连续导入两次，对账通过。另用 V5 测试库构造待清理订单，执行 V6 后用领取条件检索，命中原订单号。质量脚本回归 10 项通过，静态门禁与密钥扫描通过。此次验证直接投递库存预占成功事件，覆盖消费事务到购物车 MySQL 的路径。验证未操作现有业务数据。

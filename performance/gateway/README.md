# 网关限流与防刷验证

[实测报告](report.md) · [分钟指标](metrics_by_api.csv) · [限流榜单](top_limited.csv) · [标签对账](test_tag_summary.csv)

使用 JDK 17、Maven、Python 3.11 以上，以及本机 PATH 上的 redis-server。也可以用 GATEWAY_REPORT_REDIS 指向 Redis 服务端程序。

从仓库根目录执行。测试会创建两套仅绑定本机回环地址的临时 Redis 和一套随机端口网关。T7 停止并重启本次测试创建的限流 Redis。完整调度约需 13 分钟。

```powershell
$env:GATEWAY_REPORT_DIR = Join-Path (Get-Location).Path ('shop-gateway/target/gateway-observation-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Path $env:GATEWAY_REPORT_DIR | Out-Null
mvn -pl shop-gateway -am '-Dtest=GatewayProtectionReportTests' '-Dsurefire.failIfNoSpecifiedTests=false' "-Dlogging.file.path=$env:GATEWAY_REPORT_DIR" test
python performance/gateway/analyze_gateway_logs.py $env:GATEWAY_REPORT_DIR performance/gateway
Remove-Item Env:GATEWAY_REPORT_DIR
```

网关将三类 JSON Lines 写在 gateway-access.log，归档文件按 UTC 日期和体积滚动。客户端按场景写 Tn-client.jsonl，记录发送时间、标签、HTTP 状态、响应追踪标识和 Retry-After 是否存在。scenarios.json 记录每轮参数及边界。

- metrics_by_api.csv 每行对应一个接口及 UTC 自然分钟。比率值范围为 0～1。window_sent_matched 通过唯一客户端 trace 归属网关入口分钟。
- top_limited.csv 在各场景及 ALL 范围内分别按 IP 和已认证用户给出最多 20 项。total_requests 使用能归因到该对象的所有 access。
- test_tag_summary.csv 提供逐场景及 ALL 的检测和误限原始账。无样本或不适用的比率为空。

统计脚本支持活动和 gzip 归档日志。对账失败、缺少场景记录或发现额外尝试时，退出码非 0。场景业务预期的判断在 report.md。

如果 T7 已写完客户端和场景记录、测试随后停止，可在同一 GATEWAY_REPORT_DIR 设置 GATEWAY_REPORT_RESUME_AFTER_T7=true，重跑同一 Maven 测试命令来续跑最后两个场景。续跑使用新建的隔离进程，退出后可移除该环境变量。

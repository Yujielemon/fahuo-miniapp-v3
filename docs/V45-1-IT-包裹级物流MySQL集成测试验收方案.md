# V45-1-IT：包裹级物流 MySQL 集成测试验收方案

## 1. 目标

在 V45-1 多仓包裹级物流业务基线上，使用真实 MySQL 8.4 执行包裹面单和物流履约服务测试。测试必须调用实际业务服务，不能以 H2、Mock Repository 或只执行建表 SQL 代替。

本专项不连接真实快递100账号、不消耗商户额度、不调用真实物流网络。外部快递100接口由 Fake Provider 隔离；数据库、事务、行锁、唯一约束、回调记录和订阅 outbox 均使用 MySQL Testcontainers 实际执行。

## 2. 分支与基线

- 业务实现基线：V45-1 多仓包裹级物流分支。
- 集成测试父分支：`test/v45-1-partial-package-shipment`（PR #32）。
- 本专项分支：`test/v45-1-package-integration`。
- 本专项以 PR #32 的代码提交为父基线，不修改 PR #24、#25、#32 原有分支。
- 不合并、不部署、不修改正式环境。

## 3. 实际业务服务覆盖

测试类：`V45PackageWaybillServiceIntegrationTest`

| 测试场景 | 实际服务/验证内容 |
|---|---|
| 面单申请 | 调用 `PackageWaybillService.createLabel`，验证真实 MySQL 面单申请、运单写入及请求幂等 |
| 面单取消 | 调用 `cancel`，模拟外部超时，验证 UNKNOWN 状态、发货阻断、人工核对恢复及再次取消成功 |
| 打印确认 | 调用 `confirmPrint`，并验证云打印回调写入和重复回调幂等 |
| 包裹独立发货 | 调用 `confirmShipped`，先发仓 A 包裹，再发仓 B 包裹，核对订单聚合状态和每包裹独立运单 |
| 物流轨迹回调 | 调用 `AdminLogisticsService.applyKuaidi100Callback`，验证轨迹 JSON、事件匹配及重复回调幂等 |
| 手动轨迹查询 | 调用 `syncTrack`，验证查询结果入库及 60 秒频率限制 |
| 订阅 outbox | 调用 `PackageKuaidi100SubscriptionWorker.processDueJobs`，验证失败重试、成功收敛和每张运单一条订阅任务 |
| 双重发货并发 | 两个线程同时确认同一包裹发货，必须只有一个成功且只生成一条订阅任务 |
| 取消与发货并发 | 外部取消请求处于 PENDING 时并发发货，必须阻止发货；取消完成后包裹仍保持未发货 |
| 打印回调与发货并发 | 并发执行打印回调和发货，绝不允许未确认打印成功的包裹进入 SHIPPED |

## 4. MySQL 测试要求

1. 使用 Testcontainers 启动 MySQL 8.4，并执行项目完整 Flyway migration。
2. 订单、支付、库存扣减、仓库履约、包裹和物流表均来自项目真实迁移结构。
3. 面单申请、取消、打印、发货、回调和订阅任务均调用真实业务 Service。
4. 外部 API 只使用 Fake Provider；不得配置或使用生产 API Key、Customer、Secret。
5. Docker 不可用时测试必须失败，不允许 `disabledWithoutDocker=true` 导致整组测试被跳过。
6. 每个测试执行 MySQL 死锁计数和锁等待超时基线检查，并生成诊断证据。

## 5. CI 门禁

`.github/workflows/admin-backend-ci.yml` 必须执行：

- V45-1 专项 XML 报告必须存在。
- 专项测试必须恰好执行 4 项，跳过、失败、错误均为 0。
- 四个测试方法都必须生成 `pressure-accepted` 诊断文件。
- 四份证据中的 InnoDB deadlock 和 lock timeout 计数必须前后相同。
- 业务测试、后端构建、管理后台生产构建全部通过。

## 6. 三轮完整 CI 验收

三轮必须使用同一最终业务代码提交 SHA：

| 轮次 | 要求 |
|---|---|
| R1 | 完整 Maven verify、真实 MySQL 测试、XML、锁诊断、JAR、管理后台构建全部通过 |
| R2 | 同一业务代码 SHA 再次完整通过；不能只重跑失败 Job |
| R3 | 同一业务代码 SHA 第三次完整通过；不能在轮次间修改业务代码或测试代码 |

任何一轮失败，先记录失败 Job、测试方法、MySQL 诊断附件和根因；修复后冻结新 SHA，并从 R1 重新连续验收三轮。

## 7. 完成标准

只有以下条件全部满足，才允许标记 V45-1-IT 完成：

- 四项真实 MySQL Service 集成测试全部通过且无跳过。
- 多仓、多包裹不同承运商的运单状态相互独立。
- 面单申请、取消、打印、发货、回调和订阅任务状态闭环成立。
- 取消、打印、发货并发不存在错误发货或重复订阅任务。
- 三轮完整 CI 在同一冻结 SHA 上全部通过。
- PR 通过最终代码审查后，才进入后续合并审批；本专项测试通过本身不代表自动批准合并。

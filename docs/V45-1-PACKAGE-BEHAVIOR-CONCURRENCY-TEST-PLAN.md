# V45-1 包裹级业务行为与并发专项测试

## 测试基线
- 测试分支：`test/v45-1-package-behavior-concurrency`
- 被测功能分支：`feat/v45-1-package-logistics`
- 本分支从 V45-1 当前 HEAD `bf0127f5dab545444821325dde98cec6876673958f4dea01eaecff875920cbfa` 创建。
- 测试使用 MySQL 8.4 Testcontainers；不调用真实快递100或微信接口。

## 本轮新增
`V45PackageWaybillBehaviorConcurrencyTest` 覆盖以下数据库契约及竞争场景：

1. 同一包裹只能存在一个 ACTIVE 运单；不同包裹可独立使用不同承运商。
2. 面单请求幂等键在同一包裹内唯一，不同包裹可独立复用客户端请求键。
3. 相同物流回调摘要重复到达只保留一条事件，已 MATCHED 事件不会被重复投递重置。
4. 订单发货聚合必须统计全部仓库履约任务；另一个仓库尚未创建包裹时仍阻止订单提前完成。
5. 两个并发事务争抢同一包裹 ACTIVE 运单时，只有一个事务成功。
6. 每张运单只允许创建一个 TRACK_SUBSCRIBE Outbox 任务；过期 PROCESSING 租约可被回收。

## 测试边界与下一轮补齐
当前新增类是数据库契约/并发测试，不等同于完整的 Spring Service/API 端到端测试。下一轮必须补齐真实 `PackageWaybillService` 行为测试，使用隔离的 Fake Kuaidi100 client 验证：

- createLabel 成功、拒绝、超时 UNKNOWN，以及原请求 reconcile；
- 同包裹重复申请、不同包裹不同承运商；
- cancel UNKNOWN / print UNKNOWN 时 confirmShipped 必须拒绝；
- label callback、TRACK callback 的签名、幂等、错包裹隔离；
- 两个并发 confirmShipped、cancel-vs-ship、callback-vs-ship；
- 多仓订单仅在所有仓库履约任务完成后聚合为 SHIPPED；
- Worker 重试、死信、崩溃租约恢复及重复订阅。

## 验收门禁
- 本测试类必须在真实 MySQL 8.4 Testcontainers 中执行，不允许因 Docker 不可用而静默跳过。
- Maven XML 必须包含本测试类及完整测试数。
- MySQL 锁诊断附件必须证明无意外死锁、无锁等待超时。
- 管理后台构建与后端 JAR 必须在同一固定 HEAD 上成功。
- 连续三轮完整 CI 使用同一个最终测试代码 SHA；任何代码变更均重置三轮计数。
- 本测试 PR 合入 V45-1 开发分支后，再由 V45-1 主 PR 统一进行最终集成验收；不得提前合并或部署。

## 安全原则
- 不使用生产商户凭据、真实消费者资料或真实快递100额度。
- 不向真实承运商发起测试下单、取消或订阅。
- 任何 UNKNOWN 状态都不得被测试夹具直接改成成功；只能走明确的核对/恢复行为。

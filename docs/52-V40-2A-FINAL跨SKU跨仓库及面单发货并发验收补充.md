# V40-2A-FINAL｜跨 SKU、跨仓库与面单取消/发货并发验收补充

- 日期：2026-12-10
- 独立分支：fix/v40-2a-final-cross-warehouse-concurrency
- R3A 基线：PR #18 HEAD 9069ec6c191c684ae757056f451630aaf97fe7f83344f77e7dbe916c383e561e
- 上游：PR #17 → PR #18 → PR #19（R3A）
- R3A 修复提交：正向合入 PR #18 的父行锁范围整改，不改写 PR #18 原分支
- 原则：不修改 PR #11～#17 原有分支；不合并、不部署、不调用真实快递100或微信支付接口。

## 一、基线核查

PR #17 的最终提交 Run #835 已完成：
- Backend Maven build：success。
- Admin Vue production build：success。
- PR #17 原有 4 项快递100 MySQL 并发测试已纳入 XML 门禁。

继续审查发现，下单路径仍存在两处同商家订单不必要的排他锁：
1. WarehouseStockLocks.checkoutWarehouses() 对所有启用仓库逐个取得 FOR UPDATE，不同仓库的下单也会争用相同仓库父行。
2. ConsumerOrderService.findShippingFee(..., true) 对同一条 merchant_shipping_config 记录使用 FOR UPDATE，使不同客户、不同 SKU 的并发下单仍争用同一配置行。

## 二、锁粒度修正

### 1. 仓库配置读取

checkoutWarehouses() 先通过普通一致性读取发现候选仓库，不再锁定全部启用仓库；候选范围仅包含本次购物车 SKU 存在正可用库存（on_hand_qty > reserved_qty）的启用仓库。随后仅对候选仓库父行按 warehouse_id 升序取得 FOR SHARE，共享锁与仓库配置写操作的排他锁互斥。

安全边界：
- 下单事务仍先取得 sys_merchant 共享锁。
- 仓库配置写操作通过商家父行排他锁与下单共享锁互斥，因此下单期间启用仓库集合保持稳定。
- 实际库存仍按确定顺序，仅对本次订单涉及的 SKU 在候选仓库中的库存唯一索引行逐行 FOR UPDATE。
- 跨仓库存行继续按 warehouse_id、sku_id 升序锁定；库存预占仍使用带可用量条件的原子 UPDATE。

### 2. 运费配置读取

下单读取运费配置时由 FOR UPDATE 改为 FOR SHARE：
- 多笔下单可以同时持有共享锁。
- AdminSystemService.setShipping() 对运费配置的更新仍需取得排他行锁，因此不能在订单计算期间悄悄改变运费。
- 不改变运费金额、订单金额快照及支付规则。

## 三、新增真实 MySQL 并发测试

### A. 不同 SKU、不同仓库下单隔离

新增 differentSkuDifferentWarehouseCheckoutDoesNotWaitOnUnrelatedWarehouseLocks：
- 同一商家准备 SKU-A/仓库-A 与 SKU-B/仓库-B。
- 独立事务持有仓库 A 父行及 SKU-A 库存行锁。
- 两个真实 ConsumerOrderService.createOrder() 调用同步起跑。
- SKU-B/仓库-B 的订单必须在 A 锁释放前完成。
- SKU-A/仓库-A 的订单必须等待自己的库存行锁，释放后完成。
- 核验两笔订单的仓库归属、预占数量和库存完整性。
- 测试直接观察 MySQL performance_schema.data_lock_waits，确认等待发生在库存行，而不是仅依赖线程耗时猜测。

### B. 一个订单内不同 SKU 分配到不同仓库

新增 oneOrderWithDifferentSkusSplitsAcrossWarehousesAndPacksConcurrently：
- 同一购物车包含两个不同 SKU。
- SKU-A 仅仓库 A 有库存，SKU-B 仅仓库 B 有库存。
- 通过真实下单及支付回调服务生成多仓履约任务。
- 校验两个 SKU 分别归属正确仓库。
- 两个仓库的包裹创建与打包服务并发执行。
- 核验包裹状态、履约任务状态、库存扣减流水和库存余额。

### C. 面单取消与发货同时起跑

新增 simultaneousWaybillCancellationAndShipmentHaveOneConsistentWinner：
- 两个独立线程通过 CountDownLatch 同步起跑。
- 使用真实 MySQL、真实 Kuaidi100LabelService.cancel() 和 AdminShippingService.ship()。
- 快递100客户端使用可控假实现，模拟取消网络调用，不访问外部服务。
- 只接受两种线性化结果：
  1. 取消先取得订单锁：面单最终 VOID，发货被取消处理中或已作废单号阻止，任务仍 PACKED。
  2. 发货先取得订单锁：任务与订单最终 SHIPPED，面单取消返回 KUAIDI100_CANCEL_SHIPPED，不调用外部取消。
- 禁止取消成功与同一面单发货同时成立。

## Run #881 失败复盘与 R3A 修复

Run #881 的管理后台 Vue 构建通过；后端在 V40R4BusinessPressureTest 的 differentSkuDifferentWarehouseCheckoutDoesNotWaitOnUnrelatedWarehouseLocks 测试中超时。XML 为 8 tests / 0 failures / 1 error / 0 skipped。MySQL 诊断附件显示 SKU-B 在仓库 A 无可用库存、仓库 B 有可用库存时，下单仍对仓库 A 申请 FOR SHARE，等待测试事务持有的仓库 A FOR UPDATE 锁；无新增死锁或锁等待超时计数。

根因：候选仓库发现原先只检查是否存在 SKU 库存记录，没有排除 on_hand_qty <= reserved_qty 的空库存/全预占仓库。

R3A 修复：
- checkoutWarehouses() 候选查询增加 i.on_hand_qty > i.reserved_qty。
- 父行锁专项测试的候选发现 SQL 同步加入可用库存条件，并调整测试名称。
- WarehouseStockLocksTest 增加 SQL 断言，防止回归。
- 同仓库同 SKU 的精确库存行排他锁和条件预占 UPDATE 保持不变。

## 四、CI 验收门禁

更新 .github/workflows/admin-backend-ci.yml：
- Stage0 MySQL：24 项。
- V40-1B 数据库并发：12 项。
- V40-1A 迁移恢复：2 项。
- R4 + 跨 SKU/跨仓库业务并发：9 项，0 skipped。
- V40-2A-FINAL 面单状态竞争：5 项，0 skipped。
- R4 MySQL pressure-accepted 附件：9 份；父行锁范围附件：6 份；面单状态竞争套件附件：5 份。
- 每份附件均要求死锁计数、锁等待超时计数前后不增加。
- 上传 Surefire XML、MySQL 锁诊断和后端 JAR；管理后台生产构建必须通过。

## 五、Run #914 基线附件复核

Run #914 对应 PR #19 最终业务代码提交 `034c730e43c130c8eecd5bcf3040a511d06c1d38be2336d8214036eb3c08231a`，结果为 success。实际 XML 附件包含 18 份 Surefire XML，合计 100 tests / 0 failures / 0 errors / 0 skipped。专项报告计数为：Stage0 24、V40-1B 12、V40-1A 2、R4 9、面单竞争 5、父行锁范围 6；其余为后端单元及客户端测试。

MySQL 诊断附件共 22 份：R4 9 份、父行锁 6 份、面单竞争 5 份，以及预期死锁/锁等待超时诊断自测试各 1 份。后端 JAR、管理后台 dist 均已成功上传。

## 六、固定代码树与连续三轮 CI 规则

- 文档/工作流修正后，固定最终 Git Tree SHA；后续验收不再修改任何业务代码、测试代码、工作流或文档。
- 第一轮以最终修正提交触发的完整 PR CI 为准；后两轮通过只改变 commit 元数据、复用同一 tree SHA 的空提交触发 push CI。
- `admin-backend-ci.yml` 对 PR #19 专用分支启用 push 触发，且该分支 push 不使用 paths 过滤，确保空提交也能触发完整 CI。
- push 与 pull_request 使用不同 concurrency group，避免同一分支的两类事件互相取消；同一事件/分支仍启用 cancel-in-progress，故每轮必须等待前一轮完成后再触发下一轮。
- 三轮均须 Backend Maven、Admin Vue、100 项 XML 零失败/零错误/零跳过、全部 MySQL 诊断附件、JAR 和 dist 上传成功；每轮单独记录 Run 编号及 SHA/tree SHA。
- 若任何一轮失败、取消、缺附件或 tree SHA 不一致，连续三轮计数清零，从修复后的固定 tree 重新开始。

## 七、验收边界

- 测试使用 MySQL 8.4 Testcontainers 和真实业务服务。
- 快递100与微信支付均使用测试替身，不发起真实网络请求。
- 不执行生产数据库迁移，不部署。
- 本分支及 PR 保持独立；最终结果以本分支实际 CI、XML 和 MySQL 诊断附件为准。
- 连续至少三轮完整 CI 在同一 Git Tree SHA 下通过并完成附件复核前，不宣布最终合并验收通过。

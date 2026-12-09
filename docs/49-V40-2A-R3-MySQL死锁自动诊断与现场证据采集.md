# V40-2A-R3 MySQL 死锁自动诊断与现场证据采集

基线 9ad3025e1ef2051c5d64e81f7eff4d5ad0b62afdcabe0db0071d69175303acb2（R2），PR #15。仅修改测试、CI、文档，不变更生产事务、数据库权限、迁移、外部接口或 Runner。

- 三个 MySQL Testcontainers 套件注册 MysqlLockDiagnostics。测试前记录 Innodb_deadlocks 计数，测试异常原样抛出，结束时识别计数增长（包括被包装或捕获的死锁）。
- 独立测试容器 root 连接，连接/读/SQL 超时；500ms 尝试采样 performance_schema.data_lock_waits、data_locks、events_statements_current，最多 12 个非空样本、每次 40 条。仅临时容器使用 MYSQL_ROOT_HOST，不修改实际数据库权限。
- SHOW ENGINE INNODB STATUS 只在死锁计数较本测试基线上升时提取最新图。保留事务、线程、索引、表、锁模式、持有/等待、回滚受害者；SQL 使用服务端 STATEMENT_DIGEST_TEXT / DIGEST_TEXT。禁止保存原始 SQL、参数、物理记录、LOCK_DATA、主机、用户、密码或异常原文。
- 证据 target/mysql-lock-diagnostics/<测试类>/<方法>-<事件>.txt。CI always() 尝试上传 mysql-lock-diagnostics-<checkout SHA>，保留 7 天。既有 XML/JAR 门禁保留。
- 原 24/12/2 集成测试数量不变；主动死锁测试校验 1213、最新图、索引与回滚受害者，超时测试校验 1205 并生成证据。新增三项单元测试覆盖异常链、脱敏及摘要过滤；CI 增加两个预期证据文件门禁。
- expected-* 是故障注入的预期证据，unexpected-* / lifecycle-failure 需与原测试报告一起分析。最新图只能记录最后一次死锁，瞬时等待可能采不到；摘要不可用会省略。容器无法启动、Runner 强制结束或诊断权限失败可能没有完整证据。本提交待 CI 实测。

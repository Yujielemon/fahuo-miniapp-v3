# AGENTS.md — 发货小程序 V3.0 协作与测试机规则

本文件给所有在本仓库工作的 AI 代理（Muse、Codex 等）看。业务规则以
`docs/项目总纲与开发交接文档.md` 及各专项文档为准；本文件只定测试机、
隔离测试与交付流程，冲突时先指出再动手，不要自行改已确认的业务规则。

## 测试机分工（硬规则，2026-12-31 用户定）

### Apollo 是唯一的重测试机

- 发货小程序的 Maven 全量/定向测试、Testcontainers、MySQL 集成测试，
  统一在 Apollo 上跑。
- Apollo：济南家中虚拟机，16 vCPU / 约 20 GiB，SSH 30023，用户 `apollo`
  （`windows.jiejie.website`）。从 Muse VM 连接须先 unset
  `ALL_PROXY`/`HTTP_PROXY`/`HTTPS_PROXY` 等代理环境变量。
- Apollo 开关机状态多变，用前先探活，不要假设它开着；探不通就报告，
  不要改去法兰克福跑重测试。
- Apollo 上 8 台 GitHub Runner 共用一个资源切片（2026-12-31 已改
  16 核 / 20G 配额，实际受整机物理内存约束）。CI 与手工测试并行时
  注意整机负载，不要再叠加多组全量 Maven。
- Apollo 部署的是测试环境（test-api / test-admin，模拟付款开、
  多仓结账关）。隔离测试用 Testcontainers 或临时 MySQL 容器，
  **不得连业务库跑测试**，跑完清理临时容器。
- Apollo 上的代码副本先验明正身再当基线：核对能区分提交的标记
  （如 Stage0 迁移数断言、部署标记 SHA），不要把旧拼合副本当最新 main。
- 在 Apollo 上改文件：含单引号的字面量不要经单引号 SSH 命令下发
  heredoc（会丢单引号），改用 scp 传脚本文件再执行。

### 法兰克福只做轻量与文件交接，不跑重测试

- 法兰克福服务器只有 4 核 / 3.8G 内存。2026-12-31 三组 Maven 测试
  并行跑 Testcontainers MySQL 曾把内存打满进 swap、sshd 连不上；
  同日 V6 补跑时负载约 40。**禁止**在法兰克福跑 Maven 全量、
  Testcontainers、多组并行测试。
- 法兰克福的用途：Codex 任务单与补丁/报告交接
  （`/opt/fahuo/codex/` 读任务、`/opt/fahuo/source/` 回传）、
  轻量只读核查。回传文件后在机上复核 SHA-256。
- 连法兰克福直接 `ssh -p 58684 root@189.24.100.185`，不要加 unset
  代理前缀（不需要，且任务标题会误导用户以为在用它做代理）。
  密码登录按用户要求保留，不要擅自关。
- 法兰克福下行上限 30 Mbps、突发超限会限速且服务商不再受理申诉：
  只做小流量，不要大下载。
- 法兰克福上已停的 fahuo 后端与模拟盘不要自行恢复；恢复须用户明确说。

## 隔离测试与证据口径

- 先复现、再修复；不得删测试、降断言、关检查让 CI 变绿。
- 后端 CI 在 Apollo Runner 上因无 Docker 权限会跳过 MySQL 集成测试，
  CI 绿不等于集成测试跑过。报告必须披露实际执行/跳过数；
  被跳过的集成类要在 Apollo 隔离 MySQL 上补跑并给出实跑计数。
- 小程序 CI 不编译 WXML。WXML/WXSS 改动只有开发者工具/真机编译
  通过才算验证，报告里要明说未验。
- 保持 `FAHUO_MULTI_WAREHOUSE_CHECKOUT_ENABLED=false`；
  模拟付款只在测试环境开。未经用户明确授权不真实扣款、不部署。
- 不得把凭据写进仓库、报告或聊天；凭据只放服务器环境变量。

## PR 与合并

- main 受保护：所有变更走 PR，必需检查 Backend Maven build、
  Admin Vue production build、Mini Program static checks，
  管理员不绕过。固定 head SHA 上完整 CI 全绿才合并。
- 纯文档改动注意 workflow 的 paths 触发：根目录文件不在
  admin-backend-ci 的 paths 内，只改根目录文件不会触发 Admin 检查、
  PR 会被卡；需要时同步改 `docs/**` 下的索引页。
- 合并不等于部署授权；部署须用户另行明确说。
- 提交说明写清楚改了什么、为什么，不要只写编号。

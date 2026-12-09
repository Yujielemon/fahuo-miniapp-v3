# CI-01：七台 GitHub Actions Runner 统一整改

## 目标

让仓库中的七台 Linux x64 自托管 Runner 都能独立执行后端构建、商家后台构建和消费者小程序静态测试，不依赖宿主机预装 Maven、Java、Node.js 或 Python。

本次只调整 CI/CD 和测试执行边界，不部署测试服务器或生产环境，不合并 PR #10 / PR #11。

## 七台 Runner 与标签

| 编号 | Runner | 矩阵标签 |
|---|---|---|
| 01 | apollo-vm-runner | `fahuo-ci` |
| 02 | apollo-vm-runner-02 | `apollo-vm-runner-02-local` |
| 03 | apollo-vm-runner-03 | `apollo-vm-runner-03-local` |
| 04 | apollo-vm-runner-04 | `apollo-vm-runner-04-local` |
| 05 | apollo-vm-runner-05 | `apollo-vm-runner-05-local` |
| 06 | fahuo-4c4g-uslite-...-01 | `runner-01` |
| 07 | fahuo-4c4g-uslite-...-02 | `runner-02` |

普通 CI 使用 `[self-hosted, Linux, X64]`，七台机器均符合该标签条件。专门的七机验收工作流使用每台机器的独立自定义标签，确保不会只验证到其中一台。

## 环境准备策略

- Git Checkout 使用 `actions/checkout@v7`，支持本仓库 SHA-256 object format。
- Java 21 由 `actions/setup-java@v6` 安装。
- Node.js 24 由 `actions/setup-node@v7` 安装。
- Python 3.12 由 `actions/setup-python@v7` 安装，解决系统只有 `python3`、没有 `python` 命令的问题。
- Maven 3.9.11 由 `scripts/ci/install-maven.sh` 下载，并校验 SHA-512；不要求七台宿主机预装 Maven。
- npm 安装启用重试参数，降低临时网络抖动导致的失败。
- 所有自托管 Runner 都不需要安装 Docker。

运行时仍需要 Linux x64、Git、Bash、curl、tar、sha512sum，以及到 GitHub、Maven Central、npm registry 和 Java/Node/Python 发行源的网络访问。若某台机器的出站网络被防火墙或代理阻断，工作流不能凭空绕过网络限制，需要先修复该机器的代理/网络出口。

## 测试职责划分

### 七台自托管 Runner

每台机器执行：
1. SHA-256 仓库 Checkout。
2. Java 21、Maven、Node 24、npm、Python 3.12 工具链检查。
3. 后端编译及非 Docker 单元测试。
4. 商家管理后台 npm 安装及生产构建。
5. 小程序 JavaScript 语法检查。
6. 小程序 JSON、UI 契约及目录搜索行为测试。

七台机器的验收矩阵最多同时运行 3 个任务，避免五个 Apollo Runner 争抢同一资源池。

### GitHub 托管 Docker 测试节点

MySQL 8.4 / Testcontainers 集成测试在 `ubuntu-24.04` 上执行。该节点负责真实启动 MySQL 容器，并检查 Surefire XML 报告：
- tests 必须大于 0；
- skipped 必须为 0；
- failures 必须为 0；
- errors 必须为 0。

自托管构建使用 Maven profile `ci-no-docker`，只排除 `Stage0MysqlIntegrationTest` 这一组 Docker 集成测试；其他单元测试仍然执行。完整 MySQL 测试由独立的 Docker 节点执行，不允许把被跳过的集成测试标记为通过。

## 工作流

- `.github/workflows/admin-backend-ci.yml`：后端构建、后台 Vue 构建、独立 MySQL 集成测试。
- `.github/workflows/consumer-miniapp-ci.yml`：后端构建和消费者小程序静态测试。
- `.github/workflows/runner-validation.yml`：CI-01 专用七机验收矩阵，支持 push 和手动触发。

## 验收标准

CI-01 只有在以下条件全部满足后才能标记为完成：
1. 七机矩阵中的 7 个 Runner 任务全部成功。
2. 每台机器均完成后端非 Docker 测试。
3. 每台机器均完成后台 Vue 生产构建。
4. 每台机器均完成小程序 JS、JSON、UI 和目录搜索行为检查。
5. MySQL 8.4 集成测试报告显示 tests > 0、skipped = 0、failures = 0、errors = 0。
6. 两份正式 CI 工作流在 PR 事件上能够正常触发。

Runner 在线 / Idle 只代表连接状态，不等于构建验收通过。

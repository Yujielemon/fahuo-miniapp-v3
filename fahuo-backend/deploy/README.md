# 部署说明

- Nginx 对外监听测试端口 30000/30001。
- Spring Boot 应用只监听 127.0.0.1:8080。
- MySQL 和 Redis 保持本机监听，不开放公网。
- 生产环境密钥通过 systemd EnvironmentFile 或受控密钥管理注入。
- 不要将 .env、AccessKey、支付证书私钥、数据库密码提交到 Git。
- 环境 profile：本地/测试用 `dev`（不设置时默认 dev，API 文档公开、可用模拟支付）；生产部署必须显式 `SPRING_PROFILES_ACTIVE=prod`（systemd unit 与 env 文件双重指定），prod 默认关闭 API 文档、模拟支付误开会拒绝启动，prod 与 dev 同时激活也会拒绝启动。模拟支付与 API 文档公开都只允许纯 dev（激活 profile 恰好只有 dev，dev+staging 不行）。
- 生产入口标记：生产 systemd unit 的 ExecStart（及 Docker 版 command）必须给 jar 追加 `--fahuo.production-entry=true`，并保留 unit 的 `Environment=SPRING_PROFILES_ACTIVE=prod` 作为 env 漏写时的默认值。注意 systemd 中 EnvironmentFile 同名变量优先于 Environment=，env 文件误写 dev 会覆盖 unit 默认值；标记生效时后端检查最终激活 profile，缺 prod 或含 dev 直接终止启动。不要为了能启动而删掉标记，应改 env。
- 升级前检查（详见 `docs/发货小程序业务服务版安装流程.md` 第十五节清单）：旧 env 先核对 `SPRING_PROFILES_ACTIVE=prod`、模拟支付为 false，不要整份用 dev 的 `.env.example` 覆盖；unit 同步加标记并 daemon-reload；旧 jar + 旧 unit + 旧 env 三件套成套备份、回滚成套恢复；新版先在隔离环境（合成配置/临时库）验证生产入口的拒绝与正常启动，再上生产。

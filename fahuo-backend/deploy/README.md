# 部署说明

- Nginx 对外监听测试端口 30000/30001。
- Spring Boot 应用只监听 127.0.0.1:8080。
- MySQL 和 Redis 保持本机监听，不开放公网。
- 生产环境密钥通过 systemd EnvironmentFile 或受控密钥管理注入。
- 不要将 .env、AccessKey、支付证书私钥、数据库密码提交到 Git。

# 发货小程序 Docker 版安装流程（Compose 四容器）

> 适用：快速搭建、预览、测试环境，以及想整套搬迁的场景。部署方式与现有 USlite 预览环境一致——Docker Compose 四容器：MySQL / Redis / 后端 / nginx，配置在 `/opt/fahuo/`。
> 正式生产也可用，但注意数据卷与备份；与 systemd 业务服务版二选一，不要混装。

## 一、架构一览

```
消费者小程序 ──HTTPS──┐
管理员浏览器 ──HTTPS──┤→ nginx 容器 (80/443)
微信支付/快递100回调 ─┘    ├─ /api/、/actuator/health → backend 容器 :8080
                            ├─ 管理端静态文件 (admin-dist 卷)
                            └─ /uploads/ 上传图片 (uploads 卷)
backend → mysql 容器 :3306 / redis 容器 :6379（仅 Compose 内网，不映射公网）
```

原则：

- 公网只映射 nginx 的 80/443（和 SSH）；MySQL/Redis/后端端口不对外。
- 密钥只进服务器 `.env`（权限 600），不进 Git、不发聊天。
- 数据都在命名卷里，删容器不丢数据；`docker compose down -v` 会删卷，生产禁用。
- 多仓结账开关 `FAHUO_MULTI_WAREHOUSE_CHECKOUT_ENABLED` 保持 `false`。

## 二、服务器要求

| 项 | 最低 | 推荐 |
|---|---|---|
| 系统 | Ubuntu 24.04 LTS 64 位 | 同左 |
| CPU / 内存 | 2 核 / 4 GB | 4 核 / 8 GB |
| 磁盘 | 40 GB SSD | 80 GB SSD（镜像、图片与备份） |
| 带宽 | 3 Mbps | 5 Mbps 以上 |
| 域名 | 预览可用 IP+端口；正式必须已备案域名 | api 与 admin 两个子域名 |
| 备案 | 大陆服务器正式域名必须 ICP 备案（1–20 天，先办） | — |

软件：Docker Engine 24+ 与 Compose v2 插件；构建 jar/dist 可在本地或 CI 完成，服务器只跑容器。

## 三、前置材料

1. 域名 + ICP 备案（正式环境），DNS 解析到服务器。
2. HTTPS 证书（免费 DV 或 Let's Encrypt）。
3. 小程序 AppID / AppSecret。
4. 微信支付商户资料、快递100企业版+月结账号（可后开，开关先关）。
5. 客服微信号。

## 四、安装 Docker

```bash
sudo apt update
sudo apt install -y ca-certificates curl gnupg ufw
# 按 Docker 官方源安装（国内服务器可用阿里云镜像源加速拉镜像）
curl -fsSL https://get.docker.com | sudo sh
sudo systemctl enable --now docker
docker --version && docker compose version

# 防火墙：只开 SSH/80/443（注意 Docker 会绕过 ufw 的部分规则，
# 所以更要确保 compose 里只有 nginx 映射公网端口）
sudo ufw allow OpenSSH && sudo ufw allow 80/tcp && sudo ufw allow 443/tcp
sudo ufw enable
sudo timedatectl set-timezone Asia/Shanghai
```

镜像拉取慢时配置 registry mirror（`/etc/docker/daemon.json` 后重启 docker）。

## 五、目录结构

```bash
sudo mkdir -p /opt/fahuo/{app,admin-dist,nginx,ssl,backups}
cd /opt/fahuo
```

```
/opt/fahuo/
├── docker-compose.yml
├── .env                  # 密钥，权限 600
├── app/fahuo-app.jar     # 后端 jar（挂载进 backend 容器）
├── admin-dist/           # 管理端 dist（挂载进 nginx 容器）
├── nginx/default.conf    # nginx 配置
├── ssl/                  # 证书
└── backups/              # 备份落盘
```

## 六、.env 配置（权限 600）

```bash
sudo install -m 600 /dev/null /opt/fahuo/.env
sudo vi /opt/fahuo/.env
```

```ini
# 数据库 / Redis（密码强随机）
MYSQL_ROOT_PASSWORD=<root密码>
FAHUO_DB_PASSWORD=<应用账号密码>
FAHUO_REDIS_PASSWORD=<Redis密码>

# 登录令牌（openssl rand -base64 48）
FAHUO_JWT_SECRET_BASE64=<随机串>

# 首次初始化管理员（建好后改 false 并重启 backend）
FAHUO_BOOTSTRAP_ENABLED=true
FAHUO_BOOTSTRAP_MERCHANT_NAME=<商户名称>
FAHUO_BOOTSTRAP_ADMIN_PASSWORD=<管理员初始密码，登录后立即改>

# 微信小程序登录
WECHAT_MINIAPP_APP_ID=<AppID>
WECHAT_MINIAPP_APP_SECRET=<AppSecret>

# 微信支付 / 快递100（资料齐了再开）
WECHAT_PAY_ENABLED=false
WECHAT_NEW_PAYMENTS_ENABLED=false
KUAIDI100_ENABLED=false
```

## 七、docker-compose.yml

`/opt/fahuo/docker-compose.yml`：

```yaml
services:
  mysql:
    image: mysql:8.4
    container_name: fahuo-mysql
    restart: unless-stopped
    command: --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci
    environment:
      MYSQL_ROOT_PASSWORD: ${MYSQL_ROOT_PASSWORD}
      MYSQL_DATABASE: fahuo_v3
      MYSQL_USER: fahuo_app
      MYSQL_PASSWORD: ${FAHUO_DB_PASSWORD}
    volumes:
      - mysql-data:/var/lib/mysql
    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "localhost", "-p${MYSQL_ROOT_PASSWORD}"]
      interval: 10s
      timeout: 5s
      retries: 10

  redis:
    image: redis:7-alpine
    container_name: fahuo-redis
    restart: unless-stopped
    command: redis-server --requirepass ${FAHUO_REDIS_PASSWORD} --appendonly yes
    volumes:
      - redis-data:/data

  backend:
    image: eclipse-temurin:21-jre
    container_name: fahuo-backend
    restart: unless-stopped
    depends_on:
      mysql:
        condition: service_healthy
      redis:
        condition: service_started
    working_dir: /app
    # --fahuo.production-entry=true：生产入口标记，最终 profile 缺 prod 或含 dev 时拒绝启动
    command: java -Xms512m -Xmx1536m -jar /app/fahuo-app.jar --fahuo.production-entry=true
    environment:
      SPRING_PROFILES_ACTIVE: prod
      FAHUO_DB_URL: jdbc:mysql://mysql:3306/fahuo_v3?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
      FAHUO_DB_USERNAME: fahuo_app
      FAHUO_DB_PASSWORD: ${FAHUO_DB_PASSWORD}
      FAHUO_REDIS_HOST: redis
      FAHUO_REDIS_PORT: "6379"
      FAHUO_REDIS_PASSWORD: ${FAHUO_REDIS_PASSWORD}
      FAHUO_JWT_SECRET_BASE64: ${FAHUO_JWT_SECRET_BASE64}
      FAHUO_JWT_ISSUER: fahuo-backend
      FAHUO_CONSUMER_MERCHANT_CODE: fahuo
      FAHUO_MULTI_WAREHOUSE_CHECKOUT_ENABLED: "false"
      FAHUO_STORAGE_PROVIDER: local
      FAHUO_UPLOAD_ROOT: /var/lib/fahuo/uploads
      FAHUO_UPLOAD_TMP: /var/lib/fahuo/upload-tmp
      FAHUO_PUBLIC_FILE_BASE_URL: https://api.<甲方域名>
      FAHUO_BOOTSTRAP_ENABLED: ${FAHUO_BOOTSTRAP_ENABLED}
      FAHUO_BOOTSTRAP_MERCHANT_CODE: fahuo
      FAHUO_BOOTSTRAP_MERCHANT_NAME: ${FAHUO_BOOTSTRAP_MERCHANT_NAME}
      FAHUO_BOOTSTRAP_ADMIN_USERNAME: admin
      FAHUO_BOOTSTRAP_ADMIN_PASSWORD: ${FAHUO_BOOTSTRAP_ADMIN_PASSWORD}
      FAHUO_BOOTSTRAP_ADMIN_DISPLAY_NAME: 系统管理员
      WECHAT_MINIAPP_APP_ID: ${WECHAT_MINIAPP_APP_ID}
      WECHAT_MINIAPP_APP_SECRET: ${WECHAT_MINIAPP_APP_SECRET}
      WECHAT_PAY_ENABLED: ${WECHAT_PAY_ENABLED}
      WECHAT_NEW_PAYMENTS_ENABLED: ${WECHAT_NEW_PAYMENTS_ENABLED}
      WECHAT_PAY_NOTIFY_URL: https://api.<甲方域名>/api/v1/payments/wechat/notify
      KUAIDI100_ENABLED: ${KUAIDI100_ENABLED}
      KUAIDI100_CALLBACK_URL: https://api.<甲方域名>/api/v1/logistics/kuaidi100/callback
      TZ: Asia/Shanghai
    volumes:
      - ./app:/app:ro
      - uploads:/var/lib/fahuo/uploads
      - upload-tmp:/var/lib/fahuo/upload-tmp

  nginx:
    image: nginx:1.27-alpine
    container_name: fahuo-nginx
    restart: unless-stopped
    depends_on:
      - backend
    ports:
      - "80:80"
      - "443:443"
    volumes:
      - ./nginx/default.conf:/etc/nginx/conf.d/default.conf:ro
      - ./admin-dist:/usr/share/nginx/admin:ro
      - ./ssl:/etc/nginx/ssl:ro
      - uploads:/usr/share/nginx/uploads:ro

volumes:
  mysql-data:
  redis-data:
  uploads:
  upload-tmp:
```

注意：MySQL 账号只在数据卷首次初始化时创建；之后改 `.env` 里的密码不会自动改库内密码，要进库 `ALTER USER` 同步。

## 八、nginx 配置

`/opt/fahuo/nginx/default.conf`（正式域名版；预览版可只留一个 80 server、用 IP+端口访问）：

```nginx
server {
    listen 80;
    server_name api.<甲方域名> admin.<甲方域名>;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl;
    http2 on;
    server_name api.<甲方域名>;

    ssl_certificate     /etc/nginx/ssl/api.crt;
    ssl_certificate_key /etc/nginx/ssl/api.key;
    ssl_protocols TLSv1.2 TLSv1.3;
    client_max_body_size 12m;

    location /api/ {
        proxy_pass http://backend:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }

    location /actuator/health {
        proxy_pass http://backend:8080;
        proxy_set_header Host $host;
    }

    location /uploads/ {
        alias /usr/share/nginx/uploads/;
        expires 7d;
    }
}

server {
    listen 443 ssl;
    http2 on;
    server_name admin.<甲方域名>;

    ssl_certificate     /etc/nginx/ssl/admin.crt;
    ssl_certificate_key /etc/nginx/ssl/admin.key;
    ssl_protocols TLSv1.2 TLSv1.3;

    root /usr/share/nginx/admin;
    index index.html;

    location / {
        try_files $uri $uri/ /index.html;
    }

    location /api/ {
        proxy_pass http://backend:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

证书放 `/opt/fahuo/ssl/`，私钥权限 600。管理端必须用域名访问，不要用 IP。

## 九、构建与上传产物

以 main 最新合并提交为准，先记下提交号：

```bash
# 本地或 CI 构建
cd fahuo-backend && mvn -B -ntp -pl fahuo-app -am package -DskipTests
cd ../fahuo-admin && npm ci && npm run build

# 上传
scp fahuo-app/target/fahuo-app-*.jar 服务器:/opt/fahuo/app/fahuo-app.jar
scp -r fahuo-admin/dist/* 服务器:/opt/fahuo/admin-dist/
```

## 十、启动与验证

```bash
cd /opt/fahuo
docker compose pull
docker compose up -d
docker compose ps
docker compose logs -f backend   # 确认 Flyway 迁移成功（当前到 V50）、无 ERROR
curl -s https://api.<甲方域名>/actuator/health   # {"status":"UP"}
```

首次启动建好管理员后，把 `.env` 里 `FAHUO_BOOTSTRAP_ENABLED` 改回 `false`，执行 `docker compose up -d backend` 重建后端容器。

常用运维命令：

```bash
docker compose ps                  # 状态
docker compose logs -f backend     # 后端日志
docker compose restart backend     # 重启后端
docker compose down                # 停全部（保留数据卷）
# 千万不要 docker compose down -v   # 会删数据卷
```

## 十一、小程序侧配置

1. `miniprogram/env.js` baseUrl 改为 `https://api.<甲方域名>`，重新上传并提交审核。
2. 微信公众平台服务器域名：request / uploadFile / downloadFile 合法域名都填 `https://api.<甲方域名>`。
3. 隐私保护指引声明「收货地址」用途（chooseAddress 前提，免费）。
4. 手机号快速验证需非个人主体微信认证（约 300 元/年，1000 次免费后 0.03 元/次）。
5. 订阅消息模板 ID 选好后填入配置。

## 十二、上线验收清单

- [ ] `docker compose ps` 四容器均为 running，mysql healthy
- [ ] `https://api.域名/actuator/health` 返回 UP
- [ ] 管理端域名可打开、初始管理员能登录、已改密码、bootstrap 已关
- [ ] 小程序真机微信登录成功
- [ ] 建商品、设价格运费（运费未配置拦截下单，0.00 为包邮）
- [ ] 下单全流程走一遍；分享卡片审核转单走一遍
- [ ] 订单导出可下载；千牛模板对齐后再验导入
- [ ] 商品图片显示正常（无 403）
- [ ] 后端日志无 ERROR

## 十三、备份

每日备份数据库 + 上传文件到 `/opt/fahuo/backups/`，保留 14 天：

`/usr/local/bin/fahuo-backup.sh`：

```bash
#!/bin/bash
set -e
cd /opt/fahuo
DATE=$(date +%F-%H%M)
source .env
docker compose exec -T mysql mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" \
  --single-transaction fahuo_v3 | gzip > backups/db-$DATE.sql.gz
docker run --rm -v fahuo_uploads:/data -v /opt/fahuo/backups:/backup alpine \
  tar czf /backup/uploads-$DATE.tar.gz -C /data .
find backups -mtime +14 -delete
```

> 卷名前缀以 `docker volume ls` 实际输出为准（默认是目录名 `fahuo_` + 卷名）。

```bash
sudo chmod 700 /usr/local/bin/fahuo-backup.sh
echo '30 3 * * * root /usr/local/bin/fahuo-backup.sh' | sudo tee /etc/cron.d/fahuo-backup
```

备份再同步一份到对象存储；定期抽查能解压、能导入。整卷备份可用 `docker run --rm -v fahuo_mysql-data:/data ... tar`，但数据库优先用 mysqldump 逻辑备份。

## 十四、升级流程

升级前检查（生产入口守卫，P0-7）：compose 里 backend 的 command 须带 `--fahuo.production-entry=true`、environment 里 `SPRING_PROFILES_ACTIVE: prod`、模拟支付保持 false（只允许纯 dev）；旧 `.env` 若沿用了 dev 模板值先改 prod，不要整份覆盖。旧 jar + 旧 compose 文件 + 旧 .env 三件套成套备份，回滚成套恢复。新版先在隔离环境（合成配置/临时库）验证生产入口拒绝 dev/混合 profile/模拟支付误开、正常 prod health UP，再上生产。业务服务版完整清单见 `docs/发货小程序业务服务版安装流程.md` 第十五节。

1. 记下当前线上提交号；新版本以 main 合并提交为准，CI 全绿才部署。
2. 备份：数据库全量 + 旧 jar + 旧 admin-dist（带日期命名）。
3. 上传新 jar 到 `app/fahuo-app.jar.new`、新 dist 到临时目录，校验大小与校验和。
4. 换 jar：`mv app/fahuo-app.jar.new app/fahuo-app.jar && docker compose restart backend`。
5. 换管理端：替换 `admin-dist/` 内容后 `docker compose restart nginx`。
   > 注意：admin-dist 是 bind mount，若整目录替换（删旧建新），nginx 容器可能仍指向旧 inode 出现 403/旧页面；替换后必须重启 nginx 容器，必要时 `docker compose up -d --force-recreate nginx`。
6. 看后端日志确认 Flyway 迁移成功、零 ERROR；验证 health、管理端新功能、小程序接口。
7. 记录部署提交号与时间。

镜像升级（mysql/redis/nginx/jre 大版本）单独做：先备份，改 compose 镜像 tag，`docker compose pull && docker compose up -d`，逐个验证；MySQL 大版本升级不可逆，务必先全量备份。

## 十五、回滚

- 应用回滚：成套恢复旧 jar / admin-dist + 旧 compose 文件 + 旧 .env，重启 backend / nginx，验证 health。
- 数据库迁移只增不改，旧 jar 多数可跑新库；若报错，用升级前 mysqldump 恢复（会丢备份点后数据，先与甲方确认）。
- 恢复命令示例：

```bash
cd /opt/fahuo
gunzip -c backups/db-<日期>.sql.gz | docker compose exec -T mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" fahuo_v3
```

- 回滚后记录原因，不要直接在生产改代码。

## 十六、常见问题

| 现象 | 先查 |
|---|---|
| backend 反复重启 | `docker compose logs backend`；多为 DB 未就绪、env 密码不对，或生产入口守卫拒绝启动（profile 不是 prod / 含 dev / prod 下模拟支付 true），改配置不要删 `--fahuo.production-entry=true` |
| 改了 .env 不生效 | 需 `docker compose up -d` 重建容器，restart 不读新 env |
| 改了 DB 密码连不上 | 库内密码未同步，进 mysql `ALTER USER` |
| 管理端 403/旧页面 | admin-dist 整目录替换后未重启 nginx（inode 问题），force-recreate |
| 图片 403 | uploads 卷权限、nginx alias 路径 |
| 小程序登录报未配置 | .env 里 AppID/Secret、改后是否重建 backend |
| 端口被占 | `ss -tlnp` 看 80/443 是否被宿主机 nginx 占用，二选一 |
| 磁盘涨满 | `docker system df`，清理旧镜像 `docker image prune`（勿删卷） |
| SSH 连不上 | 别反复重试；等几分钟单次试连，或走云厂商控制台 |

## 十七、与业务服务版的区别

| 项 | Docker 版（本文） | systemd 业务服务版 |
|---|---|---|
| 部署 | Compose 四容器，整套搬迁方便 | jar+systemd、宿主机 MySQL/Redis/nginx |
| 适用 | 预览、测试、快速搭建 | 正式生产（现有 Apollo 方式） |
| 数据 | 命名卷 | 宿主机目录 |
| 升级 | 换 jar/dist + 重启容器 | 换 jar/dist + 重启服务 |

两版 env 变量名一致，迁移时把数据库 dump、uploads、.env 带过去即可。

## 十八、未联调项（装好不等于开通）

- 微信支付商户（主体须与小程序一致）+ 真实扣款验证
- 快递100企业版 + 快递公司月结账号 + 云打印机
- 千牛导出模板对齐（甲方千牛账号下载模板后按列名改导出）
- 手机号快速验证（主体微信认证后）
- 订阅消息模板 ID、客服微信号
- 发票功能未做（已定暂缓）

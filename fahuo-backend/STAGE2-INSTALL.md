# 发货小程序 V3.0 第二阶段补丁：认证与权限中心

这是覆盖补丁，不是完整新项目。解压到现有项目根目录：
`/opt/fahuo/source/fahuo-backend`

## 本次实现

- Flyway V1：商家、员工、角色、权限、Refresh Token、登录日志表
- Spring Security 无状态认证
- JWT Access Token：15分钟
- Refresh Token：7天、随机令牌、数据库仅存 SHA-256 摘要、刷新轮换
- BCrypt 员工密码
- 连续5次密码错误锁定15分钟
- 一次性初始化商家和超级管理员
- 登录、刷新、退出、当前用户接口
- 员工列表、创建、启用/禁用、角色列表接口

## 1. 备份当前配置

```bash
cd /opt/fahuo/source/fahuo-backend
cp fahuo-auth/pom.xml fahuo-auth/pom.xml.bak
cp fahuo-system/pom.xml fahuo-system/pom.xml.bak
cp fahuo-app/src/main/resources/application.yml fahuo-app/src/main/resources/application.yml.bak
```

## 2. 解压补丁

将 ZIP 上传至 `/opt/fahuo/source/`，然后：

```bash
cd /opt/fahuo/source/fahuo-backend
unzip -o /opt/fahuo/source/fahuo-auth-stage2-patch.zip
```

## 3. 备份当前测试数据库

```bash
sudo mysqldump fahuo_v3_test > /root/fahuo_v3_test_before_auth.sql
```

确认备份文件存在且非空：

```bash
ls -lh /root/fahuo_v3_test_before_auth.sql
```

## 4. 生成 JWT 密钥

```bash
openssl rand -base64 48
```

将结果保存在密码管理器中，不要发到聊天或提交 Git。

## 5. 配置首次初始化环境变量

编辑：

```bash
sudo nano /etc/fahuo/fahuo.env
```

保留原有 MySQL/Redis 配置，追加以下内容并替换为自己的值：

```ini
FAHUO_JWT_SECRET_BASE64=粘贴刚生成的密钥
FAHUO_BOOTSTRAP_ENABLED=true
FAHUO_BOOTSTRAP_MERCHANT_CODE=你的商家编码
FAHUO_BOOTSTRAP_MERCHANT_NAME=你的商家名称
FAHUO_BOOTSTRAP_ADMIN_USERNAME=你的管理员账号
FAHUO_BOOTSTRAP_ADMIN_PASSWORD=你自己生成的高强度密码
FAHUO_BOOTSTRAP_ADMIN_DISPLAY_NAME=系统管理员
```

要求：
- 商家编码：2至32位，仅字母、数字、下划线、短横线。
- 管理员账号：3至32位。
- 管理员密码：12至64位。
- 不要使用简单示例密码。

设置权限：

```bash
sudo chown root:fahuo /etc/fahuo/fahuo.env
sudo chmod 640 /etc/fahuo/fahuo.env
```

## 6. 编译

```bash
cd /opt/fahuo/source/fahuo-backend
mvn clean package -DskipTests
```

必须看到 `BUILD SUCCESS` 再继续。

## 7. 部署

```bash
sudo systemctl stop fahuo-backend

sudo install -o fahuo -g fahuo -m 640 \
  fahuo-app/target/fahuo-app-1.0.0-SNAPSHOT.jar \
  /opt/fahuo/app/fahuo-app.jar

sudo systemctl start fahuo-backend
sudo systemctl status fahuo-backend --no-pager
```

首次启动会执行 Flyway V1 建表。因为 `FAHUO_BOOTSTRAP_ENABLED=true`，应用还会创建商家、默认角色和第一个超级管理员。

查看首次初始化日志：

```bash
sudo journalctl -u fahuo-backend -n 100 --no-pager
```

## 8. 关闭一次性初始化开关

确认日志显示首次管理员初始化完成后，立即编辑环境文件：

```bash
sudo nano /etc/fahuo/fahuo.env
```

修改：

```ini
FAHUO_BOOTSTRAP_ENABLED=false
```

删除 `FAHUO_BOOTSTRAP_ADMIN_PASSWORD` 这一行。保留 JWT、数据库、Redis 配置。然后：

```bash
sudo systemctl restart fahuo-backend
```

初始化 Runner 在数据库已有商家主体时也会跳过，不会重复创建。

## 9. 验证接口

未登录访问受保护接口，应返回401：

```bash
curl -i http://127.0.0.1:8080/api/v1/system/staff
```

登录：

```bash
curl -i -X POST http://127.0.0.1:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"merchantCode":"你的商家编码","username":"你的管理员账号","password":"你的管理员密码"}'
```

登录响应中含有 accessToken 和 refreshToken。请在本地保存，不要把完整响应发给别人。

查询当前用户：

```bash
curl -i http://127.0.0.1:8080/api/v1/auth/me \
  -H 'Authorization: Bearer 你的accessToken'
```

查看角色：

```bash
curl -i http://127.0.0.1:8080/api/v1/system/roles \
  -H 'Authorization: Bearer 你的accessToken'
```

查看员工：

```bash
curl -i http://127.0.0.1:8080/api/v1/system/staff \
  -H 'Authorization: Bearer 你的accessToken'
```

## 接口清单

- POST `/api/v1/auth/login`
- POST `/api/v1/auth/refresh`
- POST `/api/v1/auth/logout`
- GET `/api/v1/auth/me`
- GET `/api/v1/system/staff`
- POST `/api/v1/system/staff`
- PATCH `/api/v1/system/staff/{staffId}/status`
- GET `/api/v1/system/roles`

## 说明与未完成项

当前实现是第一版认证基础模块。微信登录、短信登录、密码找回、MFA、角色权限可视化配置、数据范围权限、完整操作日志链路、Refresh Token 重用检测和设备会话管理仍需后续开发。

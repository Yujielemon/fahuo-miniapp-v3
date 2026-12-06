# 发货小程序 V3.0 后端工程

## 技术基线

- Java 21
- Spring Boot 4.2.0
- MyBatis-Plus 3.5.18（Spring Boot 4 Starter）
- MySQL 8.4
- Redis 7.x
- Maven
- SpringDoc OpenAPI 3.2.1

## 模块结构

- fahuo-common：公共响应、异常及通用组件
- fahuo-auth：登录认证
- fahuo-system：商家、员工、角色及权限
- fahuo-product：商品、SKU、价格
- fahuo-customer：客户及地址
- fahuo-order：购物车及订单
- fahuo-payment：支付及退款
- fahuo-warehouse：仓库及库存
- fahuo-shipping：发货、面单及物流
- fahuo-purchase：采购及供应商
- fahuo-finance：财务及对账
- fahuo-analytics：经营分析
- fahuo-notification：消息通知
- fahuo-app：唯一 Spring Boot 启动入口

当前工程骨架不包含正式业务表。数据库结构将在确认 V3.1 SQL 迁移脚本后通过 Flyway 管理。

## 构建

要求 JDK 21、Maven 3.9+。

```bash
mvn -version
mvn clean package -DskipTests
```

## 本地启动

先设置环境变量（不要把真实密码提交到 Git）：

```bash
export FAHUO_DB_USERNAME='fahuo_app'
export FAHUO_DB_PASSWORD='你的MySQL密码'
export FAHUO_REDIS_PASSWORD='你的Redis密码'
mvn -pl fahuo-app -am spring-boot:run
```

应用仅监听 `127.0.0.1:8080`，由 Nginx 反向代理访问。

## 初始检查接口

- `GET http://127.0.0.1:8080/api/v1/system/health`
- `GET http://127.0.0.1:8080/actuator/health`
- `GET http://127.0.0.1:8080/swagger-ui.html`

当前仅提供基础健康检查；认证、业务 API 和数据库表结构将在后续阶段实现。

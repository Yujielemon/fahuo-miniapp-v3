# 发货小程序 V3.0 第三阶段补丁：商家后台系统管理中心

这是基于第二阶段认证模块的增量补丁。请先确认第二阶段三个接口正常。

## 本阶段新增
- 员工资料编辑、密码重置、角色分配
- 自定义角色创建、编辑、删除、权限分配
- 权限字典、角色权限查询
- 商家主体资料查询与修改
- 操作审计日志记录与查询
- Flyway V2 新增权限并授予现有超级管理员

系统预置的8个角色不能通过普通接口删除或修改；超级管理员权限不能通过普通角色接口清空。数据范围均从 JWT merchantId 取得，不接受客户端传入 merchantId。

## 1. 备份
```bash
cd /opt/fahuo/source
tar -czf /root/fahuo-backend-before-stage3.tar.gz fahuo-backend
sudo mysqldump fahuo_v3_test > /root/fahuo_v3_test_before_stage3.sql
ls -lh /root/fahuo-backend-before-stage3.tar.gz /root/fahuo_v3_test_before_stage3.sql
```
确认备份文件存在且非空。

## 2. 上传并解压
上传 ZIP 到 `/opt/fahuo/source/fahuo-system-stage3-patch.zip`，然后：
```bash
cd /opt/fahuo/source/fahuo-backend
unzip -o /opt/fahuo/source/fahuo-system-stage3-patch.zip
```

## 3. 编译
```bash
mvn clean package -DskipTests
```
必须先看到 `BUILD SUCCESS`。若失败，不要停止服务或覆盖 JAR，先保存错误日志。

## 4. 部署
```bash
sudo systemctl stop fahuo-backend
sudo install -o fahuo -g fahuo -m 640 \
  fahuo-app/target/fahuo-app-1.0.0-SNAPSHOT.jar \
  /opt/fahuo/app/fahuo-app.jar
sudo systemctl start fahuo-backend
sudo systemctl status fahuo-backend --no-pager
```

## 5. 检查 V2
```bash
sudo journalctl -u fahuo-backend -n 120 -l --no-pager
mysql -u fahuo_app -p fahuo_v3_test -e \
"SELECT version,description,success FROM flyway_schema_history ORDER BY installed_rank;"
```
确认 V1、V2 的 success 都为 1。再检查：
```bash
mysql -u fahuo_app -p fahuo_v3_test -e \
"SHOW TABLES LIKE 'sys_operation_log'; SELECT permission_code FROM sys_permission ORDER BY permission_code;"
```

## 6. 验证
重新登录获取 Access Token，不要分享完整响应或令牌：
```bash
read -rsp "Access Token: " ACCESS_TOKEN
echo
curl -i http://127.0.0.1:8080/api/v1/system/roles -H "Authorization: Bearer $ACCESS_TOKEN"
curl -i http://127.0.0.1:8080/api/v1/system/permissions -H "Authorization: Bearer $ACCESS_TOKEN"
curl -i http://127.0.0.1:8080/api/v1/system/roles/1/permissions -H "Authorization: Bearer $ACCESS_TOKEN"
curl -i http://127.0.0.1:8080/api/v1/system/merchant -H "Authorization: Bearer $ACCESS_TOKEN"
curl -i "http://127.0.0.1:8080/api/v1/system/operation-logs?limit=20" -H "Authorization: Bearer $ACCESS_TOKEN"
unset ACCESS_TOKEN
```

## 7. 新接口
员工：
- PUT `/api/v1/system/staff/{id}`，JSON `{"displayName":"员工姓名","phone":"手机号"}`
- POST `/api/v1/system/staff/{id}/reset-password`，JSON `{"newPassword":"12至64位强密码"}`
- PUT `/api/v1/system/staff/{id}/roles`，JSON `{"roleIds":[8]}`
- 原 GET/POST `/staff` 和 PATCH `/staff/{id}/status` 保留。

角色：
- GET `/api/v1/system/permissions`
- GET `/api/v1/system/roles`
- GET `/api/v1/system/roles/{id}/permissions`
- POST `/api/v1/system/roles`，JSON `{"roleCode":"CONTENT_EDITOR","roleName":"内容编辑"}`
- PUT `/api/v1/system/roles/{id}`，JSON `{"roleName":"内容编辑","status":1}`
- DELETE `/api/v1/system/roles/{id}`
- PUT `/api/v1/system/roles/{id}/permissions`，JSON `{"permissionIds":[1,2,3]}`。ID 必须取自权限字典接口；空数组可清空自定义角色权限。

商家：
- GET/PUT `/api/v1/system/merchant`，PUT JSON `{"merchantName":"商家名称"}`

审计：
- GET `/api/v1/system/operation-logs?limit=50`，limit 为1至200。

## 安全边界及后续工作
- 系统预置角色不可删除或修改，超级管理员权限不可通过普通接口清空。
- 不允许通过员工管理接口修改自己的角色、禁用自己或重置自己的密码。
- 不允许移除商家最后一个有效超级管理员。
- 密码重置、禁用员工、角色调整会撤销目标员工 Refresh Token；已签发的无状态 Access Token 最长仍可能存活至15分钟到期，本阶段未实现 Access Token 黑名单。
- 操作日志不记录密码或令牌。
- 本补丁是后端 API，不包含网页前端。
- 完整数据范围权限、菜单树、个人改密/MFA、日志分页检索与导出仍需后续开发。

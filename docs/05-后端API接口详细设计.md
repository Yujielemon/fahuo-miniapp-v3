# 发货小程序 V3.0｜后端 API 接口详细设计

- 文档编号：FAHUO-API-001
- 版本：V1.0（接口目录及契约草案）
- 日期：2026-12-05
- 状态：接口边界草案；最终字段、鉴权方案及错误码待技术栈确认

> 本文档建立前后端统一接口目录和关键契约。具体字段、枚举、分页格式、鉴权令牌和签名实现需在技术栈确认后冻结。所有价格、库存、订单和支付关键判断均由后端完成。

## 1. 接口设计原则

- 统一前缀：`/api/v1`（建议）。
- 使用 HTTPS。
- JSON 作为主要请求/响应格式。
- 资源命名保持一致，避免同一业务在不同模块使用不同术语。
- 消费者接口和管理端接口分组。
- 管理员权限由服务端校验。
- 对创建订单、支付、退款、库存调整和发货等写操作实施幂等或防重复机制。
- 时间使用带时区的标准格式，内部存储统一 UTC 或明确统一时区策略。
- 金额使用十进制定点数或最小货币单位整数，不使用二进制浮点数。
- 错误响应统一包含业务错误码、消息及请求追踪标识。

## 2. 建议通用响应结构

成功：

```json
{
  "success": true,
  "code": "OK",
  "message": "success",
  "data": {},
  "request_id": "trace-id"
}
```

失败：

```json
{
  "success": false,
  "code": "ORDER_STOCK_NOT_ENOUGH",
  "message": "商品库存不足",
  "data": null,
  "request_id": "trace-id"
}
```

分页响应建议包含 items、page、page_size、total。

## 3. 身份认证与权限边界

### 3.1 消费者

- 微信登录凭证由小程序提交后端。
- 后端通过微信服务端能力换取并验证用户身份。
- 后端签发自身会话凭证。
- 用户只能访问自己的购物车、地址和订单。
- openid、unionid 等身份标识按必要性和平台规则存储。

### 3.1.1 微信登录、客户绑定及会话管理

1. 小程序调用 `wx.login()` 获取一次性 code，并只将 code 提交到本系统后端。
2. 后端使用服务器环境变量 `WECHAT_MINIAPP_APP_ID`、`WECHAT_MINIAPP_APP_SECRET` 调用微信 `auth.code2Session`，验证 code 并取得 openid、session_key；满足平台条件时也可能取得 unionid。
3. 后端按当前配置的消费者商家主体查询 `customer.wx_openid`。首次登录时自动创建一条客户记录；再次登录复用同一客户 ID。
4. 微信 openid 与 customer 通过数据库唯一键 `(merchant_id, wx_openid)` 绑定。unionid 仅在微信返回且本地尚未记录时补充。
5. 后端签发本系统消费者 JWT 和随机刷新令牌。JWT 主体类型为 `CONSUMER`，包含服务端确认的 customerId、merchantId；不包含 openid、session_key 或 AppSecret。
6. 刷新令牌仅以 SHA-256 摘要存入 `customer_refresh_token`，每次刷新均轮换旧令牌；退出登录撤销当前刷新令牌。

安全边界：
- `session_key` 只在服务端接收，不落库、不返回给小程序、不写入日志。
- 微信 AppSecret 只通过后端环境变量配置，禁止写入小程序代码、Git 仓库或 API 响应。
- 客户端不得提交 openid、unionid、customerId、merchantId 或身份类型来决定登录身份；这些字段全部由服务端验证和数据库映射。
- 当前自动绑定规则是：同一商家主体内，一个小程序 openid 对应一条 customer 记录。没有 openid 的历史客户记录不会按昵称或客户端传入的客户编号自动合并；后续需要手机号授权时，再通过微信手机号凭证完成安全的历史客户关联。
- 员工 JWT 与消费者 JWT 使用不同主体类型及 Spring Security authority，消费者令牌不能访问商家后台接口。
- 访问令牌有效期默认 15 分钟，刷新令牌默认 7 天；刷新令牌使用后立即轮换，重复使用旧令牌会被拒绝。

接口：

`POST /api/v1/auth/wechat/login`

请求：
```json
{ "code": "wx.login 返回的一次性 code" }
```

`POST /api/v1/auth/wechat/refresh`

请求：
```json
{ "refreshToken": "服务端签发的刷新令牌" }
```

`POST /api/v1/auth/wechat/logout`

需要消费者 Bearer Access Token，请求：
```json
{ "refreshToken": "当前刷新令牌" }
```

`GET /api/v1/consumer/me`

需要消费者 Bearer Access Token，返回 customerId、merchantId、displayName、phone、createdAt，不返回 openid 或 unionid。

### 3.2 商家管理员

- 管理端登录后取得管理会话。
- 每个管理接口执行服务端权限检查。
- 角色、菜单权限和数据范围统一控制。
- 财务、退款、库存调整、价格变更等敏感操作单独授权并记录日志。

### 3.3 第三方回调

- 微信支付回调必须验签并校验商户、订单号、金额和支付状态。
- 物流及其他第三方回调需验证来源、签名或使用受控查询机制。
- 回调必须幂等，并记录必要的通知处理结果。

## 4. 消费者端接口目录

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| POST | /auth/wechat/login | 微信登录并绑定客户身份 | 公开入口，服务端校验凭证 |
| POST | /auth/wechat/refresh | 刷新消费者会话 | 刷新令牌 |
| POST | /auth/wechat/logout | 退出消费者登录并撤销刷新令牌 | 消费者 |
| GET | /consumer/me | 获取当前消费者及客户资料 | 消费者 |
| GET | /products/search?q= | 按款式/规格编号搜索 | 可公开查询或登录后查询，待定 |
| GET | /products/{productId} | 商品详情 | 消费者 |
| GET | /skus/{skuId} | 规格详情及可售状态 | 消费者 |
| POST | /pricing/quote | 消费者统一价格试算（公开接口） | 公开，无需登录 |
| GET | /consumer/cart | 获取当前消费者购物车及实时价格 | 消费者 |
| POST | /consumer/cart/items | 添加商品规格（同 SKU/活动上下文累加） | 消费者 |
| PUT | /consumer/cart/items/{itemId}/quantity | 修改购物车商品数量 | 消费者 |
| PUT | /consumer/cart/items/{itemId}/selection | 单项选择/取消选择 | 消费者 |
| PUT | /consumer/cart/selection | 全选/取消全选 | 消费者 |
| DELETE | /consumer/cart/items/{itemId} | 删除购物车单项 | 消费者 |
| DELETE | /consumer/cart/items | 清空购物车 | 消费者 |
| GET | /consumer/addresses | 地址列表 | 消费者 |
| POST | /consumer/addresses | 新增地址 | 消费者 |
| PUT | /consumer/addresses/{addressId} | 修改地址 | 消费者 |
| DELETE | /consumer/addresses/{addressId} | 删除地址 | 消费者 |
| GET | /consumer/orders/confirmation | 订单确认预览及实时核价/库存检查 | 消费者 |
| POST | /consumer/orders | 从购物车已选商品创建订单 | 消费者 |
| GET | /consumer/orders/{orderNo} | 订单详情 | 订单所有人 |
| GET | /orders | 订单列表 | 消费者 |
| GET | /orders/{orderNo} | 订单详情 | 订单所有人 |
| POST | /orders/{orderNo}/cancel | 申请取消（规则待确认） | 订单所有人 |
| POST | /payments/wechat/prepay | 创建微信支付参数 | 订单所有人 |
| GET | /payments/{paymentNo} | 查询支付状态 | 订单所有人 |
| GET | /orders/{orderNo}/logistics | 查询物流 | 订单所有人 |

## 5. 管理后台接口目录

### 5.1 登录、权限及首页

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | /admin/auth/login | 管理员登录 |
| POST | /admin/auth/logout | 管理员退出 |
| GET | /admin/me | 当前管理员及权限 |
| GET | /admin/menus | 当前管理员可见菜单 |
| GET | /admin/dashboard/summary | 首页指标摘要 |

### 5.2 商品与价格

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | /admin/products | 商品列表 |
| POST | /admin/products | 新增商品 |
| GET | /admin/products/{id} | 商品详情 |
| PATCH | /admin/products/{id} | 修改商品 |
| POST | /admin/products/{id}/publish | 上架 |
| POST | /admin/products/{id}/unpublish | 下架 |
| POST | /admin/products/{id}/skus | 新增规格 |
| PATCH | /admin/skus/{id} | 修改规格 |
| GET | /admin/price-rules | 价格规则列表 |
| POST | /admin/price-rules | 新增价格规则 |
| GET | /admin/price-rules/{id} | 规则详情 |
| PATCH | /admin/price-rules/{id} | 修改规则 |
| POST | /admin/price-rules/{id}/enable | 启用规则 |
| POST | /admin/price-rules/{id}/disable | 停用规则 |
| POST | /admin/pricing/quote | 后台价格试算 |
| GET | /admin/customer-prices | 客户专属价格列表 |
| POST | /admin/customer-prices | 新增客户专属价格 |
| PUT | /admin/customer-prices/{id} | 修改客户专属价格 |
| PATCH | /admin/customer-prices/{id}/status | 启停客户专属价格 |
| GET | /admin/live-price-activities | 直播活动价格列表 |
| GET | /admin/live-price-activities/{id} | 直播活动详情 |
| POST | /admin/live-price-activities | 新建直播活动 |
| PUT | /admin/live-price-activities/{id} | 修改草稿活动 |
| PATCH | /admin/live-price-activities/{id}/status | 启停直播活动 |

### 5.3 客户与订单

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | /admin/customers | 客户列表 |
| GET | /admin/customers/{id} | 客户详情 |
| PATCH | /admin/customers/{id} | 客户资料维护 |
| GET | /admin/orders | 订单列表 |
| GET | /admin/orders/{orderNo} | 订单详情 |
| POST | /admin/orders/{orderNo}/notes | 添加内部备注 |
| GET | /admin/orders/{orderNo}/timeline | 订单操作时间线 |

### 5.4 仓库、库存及发货

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | /admin/warehouses | 仓库列表 |
| POST | /admin/warehouses | 新增仓库 |
| PATCH | /admin/warehouses/{id} | 修改仓库 |
| GET | /admin/inventory | 库存查询 |
| POST | /admin/inventory/adjustments | 库存调整 |
| GET | /admin/inventory/transactions | 库存流水 |
| POST | /admin/shipments | 创建发货/包裹 |
| GET | /admin/shipments | 发货记录 |
| GET | /admin/shipments/{id} | 发货详情 |
| POST | /admin/shipments/{id}/label | 申请/生成面单 |
| POST | /admin/shipments/{id}/dispatch | 确认发货 |
| GET | /admin/shipments/{id}/logistics | 物流轨迹 |

### 5.5 财务、采购及系统

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | /admin/finance/payments | 收款记录 |
| GET | /admin/finance/refunds | 退款记录 |
| POST | /admin/finance/reconciliations | 发起对账 |
| GET | /admin/finance/reconciliations/{id} | 对账结果 |
| GET | /admin/suppliers | 供应商列表 |
| POST | /admin/suppliers | 新增供应商 |
| GET | /admin/purchase-orders | 采购订单列表 |
| POST | /admin/purchase-orders | 创建采购订单 |
| GET | /admin/analytics/sales | 销售统计 |
| GET | /admin/analytics/products | 商品统计 |
| GET | /admin/analytics/inventory | 库存统计 |
| GET | /admin/users | 管理员列表 |
| GET | /admin/roles | 角色列表 |
| GET | /admin/operation-logs | 操作日志 |

上述目录是接口边界建议；具体采购审批、退款操作及分析指标需要业务规则确认后补齐。

## 6. 关键接口契约示例

### 6.1 商品搜索

`GET /api/v1/products/search?q=款式或规格编号`

建议返回：

- product_id
- product_name
- style_code
- cover_image
- matched_by（style_code / sku_code）
- matched_sku（命中规格时返回）
- sellable_status

### 6.2 消费者端统一价格试算

`POST /api/v1/pricing/quote`

该接口供商品详情、购物车等消费者端场景调用。一次请求最多试算 50 个规格，单个规格购买数量为 1 至 999。直播活动上下文按商品行传入，可不传。

请求示例：

```json
{
  "items": [
    {
      "skuId": 1001,
      "quantity": 2,
      "livestreamActivityId": 3001
    },
    {
      "skuId": 1002,
      "quantity": 1
    }
  ]
}
```

安全约束：
- 消费者端不得传入 `customerId` 或 `quotedAt`。客户身份和报价时间不能由客户端自行指定。
- 报价时间由服务端统一取当前时间；直播活动必须处于启用状态且当前时间在活动有效期内才会命中。
- 未登录消费者按匿名身份计算，不命中客户专属价；携带有效消费者 Bearer Token 时，后端从已验证的 ConsumerPrincipal 读取 customerId 和 merchantId，自动启用 C，不接受客户端传入 customerId。
- 商品规格和直播活动均按当前消费者商城配置的商家隔离校验；不能跨商家查询。
- 报价结果仅用于展示和购物车预览，不锁定库存、不构成订单。创建订单时必须重新计算价格和库存。

价格计算：
- A：商品基础价。
- B：SKU 独立基础价；未设置时继承商品基础价。
- C：已登录消费者按 ConsumerPrincipal 中的 customerId 命中客户专属价；匿名报价不命中 C。
- D：传入直播活动 ID 且活动启用、当前时间处于有效期时命中活动价；活动结束后自动回落。
- C 与 D 同时命中时，服务端比较两者并取较低价；相同金额同时记录两种来源，不叠加两次优惠。

成功响应示例：

```json
{
  "code": "SUCCESS",
  "message": "操作成功",
  "data": {
    "status": "READY",
    "items": [
      {
        "productId": 10,
        "productName": "测试商品",
        "skuId": 1001,
        "skuCode": "STYLE-BLACK-XL",
        "quantity": 2,
        "livestreamActivityId": 3001,
        "productBasePrice": 100.00,
        "skuBasePrice": 110.00,
        "customerPrice": null,
        "livestreamPrice": 85.00,
        "unitPrice": 85.00,
        "lineAmount": 170.00,
        "priceSource": "LIVESTREAM_ACTIVITY",
        "priceAvailable": true,
        "unavailableReason": null
      }
    ],
    "totalAmount": 170.00,
    "quotedAt": "2026-12-06T21:00:00"
  },
  "timestamp": "2026-12-06T13:00:00Z"
}
```

- `status=READY`：所有商品行均有可用价格，返回合计金额。
- `status=PRICE_UNAVAILABLE`：至少一行未配置有效价格；该行的 `unitPrice/lineAmount` 为 null，整个 `totalAmount` 为 null，消费者端不得继续确认购买。
- `priceSource`：`PRODUCT_BASE`、`SKU_BASE`、`CUSTOMER_SPECIAL`、`LIVESTREAM_ACTIVITY` 或 `CUSTOMER_AND_LIVESTREAM`。
- 参数错误返回 `VALIDATION_ERROR` 或对应业务错误码；SKU 不存在、已下架或不属于当前商城时返回资源错误。

### 6.2.1 消费者购物车

购物车所有接口均要求消费者 Bearer Access Token，完整路径以 `/api/v1` 为前缀。服务端从已验证的 `ConsumerPrincipal` 读取 customerId 和 merchantId，禁止客户端提交客户身份或价格字段。

**添加商品：**

`POST /api/v1/consumer/cart/items`

请求：
```json
{
  "skuId": 1001,
  "quantity": 2,
  "livestreamActivityId": 3001
}
```

- `livestreamActivityId` 可省略；提供时，活动必须属于当前商家、处于启用有效期，且活动商品范围必须覆盖该 SKU。
- 同一 customer、SKU 和直播活动上下文重复添加时累加数量；不同直播活动上下文作为不同购物车行保存。
- 新增商品默认选中。
- 单个购物车行数量为 1～999；购物车最多保存 50 种规格。
- 商品必须属于当前商家且处于上架、SKU 启用状态。已存在购物车中的商品若后续下架，不会静默删除，读取时标记为不可购买。

**读取购物车：**

`GET /api/v1/consumer/cart`

返回购物车明细及服务器重新计算的价格，主要字段：
- `cartId`、`itemCount`、`selectedItemCount`、`totalQuantity`、`selectedQuantity`。
- `items[]`：itemId、productId、skuId、商品名称、款式编号、规格编号、颜色、尺码、图片、quantity、selected、livestreamActivityId。
- `unitPrice`、`lineAmount`、`priceSource`、`priceAvailable`、`unavailableReason`。
- `selectedAmount)：当前已选商品合计；只要有任一已选商品缺少有效价格，该字段为 null，`selectedPriceAvailable=false`，`pricingStatus=PRICE_UNAVAILABLE`。
- 无购物车时返回空 items、0 数量和 0.00 合计，不要求客户端先创建购物车。

**修改数量：**

`PUT /api/v1/consumer/cart/items/{itemId}/quantity`

请求：`{"quantity": 3}`。数量必须为 1～999，修改后返回完整购物车及重新计算的金额。

**选择商品：**

- `PUT /api/v1/consumer/cart/items/{itemId}/selection`
- `PUT /api/v1/consumer/cart/selection`

请求：`{"selected": true}`。前者修改单项，后者全选或取消全选。

**删除商品：**

- `DELETE /api/v1/consumer/cart/items/{itemId}`：删除单项。
- `DELETE /api/v1/consumer/cart/items`：清空购物车商品。

**价格与库存安全规则：**
- 购物车只保存 SKU、数量、直播活动上下文和选中状态，不保存客户端报价作为成交价。
- 每次读取或修改购物车后，服务端通过统一 Scheme E 价格中心重新计算 A/B/C/D；客户专属价从当前登录身份获取。
- 活动结束或停用后不再命中 D，价格中心自动回落到仍然有效的客户价或基础价。
- 购物车报价不锁库存、不扣减库存、不构成订单。订单创建阶段必须对已选商品再次计算价格、校验库存并保存成交价快照。
- 商品或 SKU 后续不可售时，购物车保留该行并返回不可售状态，消费者需要删除或等待商品恢复上架。

### 6.3 订单确认与创建

**订单确认预览：**

`GET /api/v1/consumer/orders/confirmation?addressId=123`

`addressId` 可省略；省略时优先选择客户默认地址。返回：
- 当前购物车中已选商品明细；商品和规格名称、款式编号、SKU 编号及规格快照字段。
- 服务端通过 Scheme E 重新计算的单价、行金额和价格来源。
- 地址列表及当前选择的地址。
- 每个 SKU 跨仓可用数量、单仓可用数量及是否满足本订单。
- 商品金额、已配置运费、应付金额。
- `canCreateOrder` 与 `blockingReasons[])，说明缺少地址、价格、库存或运费配置等阻断原因。
- 预览接口只读，不锁库存、不创建订单；最终创建时会再次校验。

**创建订单：**

`POST /api/v1/consumer/orders`

请求：
```json
{
  "addressId": 123,
  "idempotencyKey": "mini-m9abc123-4f9d8c7b6a",
  "remark": "请尽快发货"
}
```

请求中不接收商品价格、商品金额、运费、应付金额、customerId 或 merchantId。服务端仅使用当前消费者购物车中已选商品及服务端客户身份。

**事务与校验顺序：**
1. 验证 ConsumerPrincipal、客户状态及当前商家主体。
2. 锁定 customer 行，同一消费者的下单请求串行处理；按 merchant/customer/idempotencyKey 查询是否已有订单，有则返回原订单。
3. 锁定购物车和已选明细，检查商品/SKU 仍可售，数量在 1～999，商品行不超过 50。
4. 锁定并读取当前客户自己的收货地址，生成不可变地址快照。
5. 重新调用 Scheme E 价格中心计算 A/B/C/D 最终成交价；任何一行无有效价格均拒绝创建。
6. 读取明确启用的商家运费配置；未配置时返回 `SHIPPING_FEE_NOT_CONFIGURED`。显式配置 `0.00` 才代表包邮，不将缺少配置解释为免费。
7. 按 SKU 汇总所需数量，锁定活动仓库库存行并选择一个能够满足本订单全部 SKU 数量的仓库；无法由单一仓库满足时返回 `ORDER_STOCK_NOT_ENOUGH`。当前阶段不自动跨仓拆单。
8. 在同一数据库事务内增加 reserved_qty，写入订单、订单明细价格/商品/规格快照、库存预占明细和库存流水。
9. 只删除本次已下单的购物车已选明细，未选商品保留。
10. 返回订单编号、待付款状态、商品金额、运费、应付金额、仓库及支付截止时间。

**金额规则：**
- `item_amount` 为服务端逐行成交价乘数量后求和。
- 当前未接入优惠活动，`discount_amount=0.00`。
- `payable_amount=item_amount-discount_amount+shipping_fee`。
- 金额使用 DECIMAL/BigDecimal；客户端传入的任何金额字段均不参与计算。
- 运费暂时只读取商家明确启用的固定金额配置。正式运费规则仍需专项确认，不能把该技术占位当作最终运费方案。

**幂等规则：**
- `idempotencyKey` 必填，8～64 位。
- 数据库按 `merchant_id + customer_id + idempotency_key` 唯一约束。
- 同一消费者重复提交相同幂等键，返回原订单，不重复预占库存或重复删除购物车。
- 小程序在网络超时后使用同一个幂等键重试。

**成功响应关键字段：**
- `orderNo`、`orderStatus=PENDING_PAYMENT`、`paymentStatus=UNPAID`。
- `itemAmount`、`discountAmount`、`shippingFee`、`payableAmount`、`currency=CNY)。
- `warehouseId`、`warehouseName)。
- `createdAt`、`paymentDeadlineAt`。
- `addressSnapshot`、`items[])（成交单价、数量、行金额、价格来源和规格快照）。

**订单详情：**

`GET /api/v1/consumer/orders/{orderNo}`

必须同时按当前 ConsumerPrincipal 的 merchantId 和 customerId 查询，禁止跨客户访问。地址及商品均从订单快照读取，不依赖客户后续修改的地址簿或商品主数据。

### 6.4 微信预支付与状态查询（V12 已实现）

**发起或恢复微信支付：**

`POST /api/v1/consumer/orders/{orderNo}/payments/wechat`

- 要求消费者 Bearer Token。
- 请求不接收金额、OpenID、商户号、prepay_id 或渠道订单号。
- 后端从 ConsumerPrincipal 确定客户，从订单表读取 payable_amount 和 payment_deadline_at，从 customer 表读取 wx_openid。
- 通过微信支付 API v3 JSAPI 下单，生成服务端 out_trade_no（32位UUID），返回 `timeStamp`、`nonceStr`、`package`、`signType`、`paySign`。
- 同一订单重复请求时复用当前有效 prepay 参数；未知请求结果先向微信查单/关单，再决定是否创建新的支付尝试。
- 订单必须处于 PENDING_PAYMENT / UNPAID，且未超过15分钟付款截止时间；金额必须大于0。

**查询支付状态：**

`GET /api/v1/consumer/orders/{orderNo}/payment-status`

- 要求消费者 Bearer Token，并按当前 merchantId/customerId 校验订单归属。
- 服务端优先读取本地支付状态；存在有效支付尝试时可主动向微信查单并同步成功结果。
- 小程序 `wx.requestPayment` 的 success/fail 回调均不能直接改变订单支付状态，最终以服务端查单或微信支付异步通知为准。

### 6.5 微信支付异步通知（V12 已实现）

`POST /api/v1/payments/wechat/notify`

该地址是公网 HTTPS 服务端 webhook，不要求消费者登录。服务端使用微信支付官方 Java SDK 处理原始请求体和通知头，完成平台证书验签及 AES-256-GCM 通知资源解密。

入账前必须校验：
1. 交易状态为 SUCCESS。
2. 商户号、AppID 与服务端配置一致。
3. out_trade_no 能关联本地支付尝试。
4. 通知金额与支付尝试金额完全一致，币种为 CNY。
5. 付款 OpenID 与该订单所属客户绑定的 wx_openid 一致。
6. 支付成功时间与订单15分钟付款期限相符。

正常成功时，在一个数据库事务内将预占库存转为实物库存扣减，写入 DEDUCT 库存流水，订单更新为 PAID / PAID。重复通知通过支付交易号及支付状态幂等处理。

如果微信已收款但订单已关闭、支付成功时间超期或库存预占状态异常，订单进入 PAYMENT_REVIEW 并记录原因，不伪造库存扣减；后续需人工核实及退款处理。

## 7. 订单超时与库存接口协作

- 订单创建时设置 payment_deadline_at = created_at + 15 分钟；当前服务端通过定时任务每30秒扫描一次到期订单。
- 超时任务扫描待付款且已到期订单。
- 关闭操作必须进行状态条件判断，防止已付款订单被关闭。
- 有微信支付尝试时，超时任务先查微信支付状态；NOTPAY 时调用微信关单，确认远端已不能支付后才关闭本地订单并释放预占库存。
- 微信状态为 SUCCESS 时先完成支付结算；USERPAYING、ACCEPT 或网络结果不确定时暂不释放库存。
- 没有微信支付尝试的订单可以直接按本地15分钟超时规则关闭。
- 支付回调、主动查单和超时任务按订单行锁与支付记录锁顺序处理；正常支付成功时库存预占转为实物扣减。

## 8. 建议错误码

| 错误码 | 含义 |
|---|---|
| AUTH_UNAUTHORIZED | 未登录或凭证无效 |
| AUTH_FORBIDDEN | 无权限 |
| RESOURCE_NOT_FOUND | 资源不存在 |
| PRODUCT_UNAVAILABLE | 商品不可售 |
| SKU_UNAVAILABLE | 规格不可售 |
| PRICE_RULE_CONFLICT | 价格规则冲突 |
| PRICE_CHANGED | 价格发生变化，需要重新确认 |
| ORDER_EXPIRED | 订单已超时 |
| ORDER_STATUS_INVALID | 订单状态不允许此操作 |
| ORDER_STOCK_NOT_ENOUGH | 单仓库存不足或无法由单一仓库满足订单 | 
| SHIPPING_FEE_NOT_CONFIGURED | 商家尚未配置运费，禁止创建待付款订单 |
| IDEMPOTENCY_KEY_INVALID | 幂等键格式不正确 |
| CUSTOMER_ADDRESS_NOT_FOUND | 收货地址不存在或不属于当前消费者 |
| PAYMENT_AMOUNT_MISMATCH | 支付金额不匹配 |
| PAYMENT_CALLBACK_INVALID | 支付回调验证失败 |
| PAYMENT_REVIEW | 微信已收款，但订单状态/库存需要人工核实 |
| WECHAT_PAY_NOT_CONFIGURED | 微信支付商户参数尚未配置 |
| IDEMPOTENCY_CONFLICT | 幂等键冲突 |
| VALIDATION_ERROR | 参数校验失败 |
| INTERNAL_ERROR | 服务端内部错误 |

## 9. 安全与审计

- 管理接口必须执行服务端角色/权限检查。
- 用户资源必须校验归属，避免越权访问。
- 支付、退款、库存调整和价格修改必须记录审计日志。
- 回调验签失败不得更新业务状态。
- 日志不得记录密钥、完整支付凭证或不必要的个人敏感信息。
- 对登录、搜索、下单、支付等接口设置适当频率限制。
- 上传文件需检查类型、大小及访问权限。

## 10. 待冻结事项

1. 后端框架、API 版本及统一响应结构。
2. 微信登录和管理端认证方案。
3. 管理端 RBAC 及数据权限矩阵。
4. 商品规格和价格规则完整字段。
5. 方案 E 的全部价格规则；客户专属价与直播活动价同时命中时取较低价。
6. 最终运费规则及优惠活动规则；当前只支持显式固定运费配置作为结算门槛。
7. 订单状态及取消/退款 API。
8. 库存扣减时点、库存调整/入库管理 API；当前已实现订单预占与超时释放。
9. 多仓库分配和拆单 API。
10. 物流、电子面单及本地打印接口。
11. 采购入库、退货和财务对账完整接口。
12. 全量请求/响应 JSON Schema 和错误码字典。

---
本文件为 API 目录及核心契约草案；正式联调前必须生成完整字段级接口规范，并与数据库最终版同步。

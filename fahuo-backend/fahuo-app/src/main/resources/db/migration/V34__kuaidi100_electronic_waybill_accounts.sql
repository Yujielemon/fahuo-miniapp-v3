-- V34: Kuaidi100 carrier accounts, warehouse policy, electronic waybill order/cancel and durable callbacks.
-- Credentials are encrypted by the application; plaintext partner credentials are never stored.

CREATE TABLE logistics_carrier (
    carrier_code VARCHAR(24) NOT NULL,
    carrier_name VARCHAR(64) NOT NULL,
    supports_cod TINYINT NOT NULL DEFAULT 0,
    supports_pay_on_delivery TINYINT NOT NULL DEFAULT 0,
    supports_insurance TINYINT NOT NULL DEFAULT 0,
    supports_cancel TINYINT NOT NULL DEFAULT 0,
    supports_child_waybill TINYINT NOT NULL DEFAULT 0,
    supports_return_receipt TINYINT NOT NULL DEFAULT 0,
    status TINYINT NOT NULL DEFAULT 1,
    sort_order INT NOT NULL DEFAULT 100,
    source_name VARCHAR(32) NOT NULL DEFAULT 'KUAIDI100',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (carrier_code),
    KEY idx_logistics_carrier_active (status, sort_order, carrier_code),
    CONSTRAINT ck_logistics_carrier_flags CHECK (
        supports_cod IN (0,1) AND supports_pay_on_delivery IN (0,1)
        AND supports_insurance IN (0,1) AND supports_cancel IN (0,1)
        AND supports_child_waybill IN (0,1) AND supports_return_receipt IN (0,1)
        AND status IN (0,1)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100电子面单承运商能力字典';

INSERT INTO logistics_carrier
(carrier_code,carrier_name,supports_cod,supports_pay_on_delivery,supports_insurance,supports_cancel,supports_child_waybill,supports_return_receipt,sort_order)
VALUES
('annengwuliu','安能快运',1,1,1,1,1,1,10),
('baishiwuliu','百世快运',0,1,1,1,1,1,20),
('baitengwuliu','百腾物流',1,1,0,1,0,1,30),
('benniaosuyun','笨鸟速运',0,1,0,1,1,0,40),
('cccc58','中集冷云',0,1,1,1,0,1,50),
('cdxinchen56','鑫宸物流',0,1,0,1,0,0,60),
('cfss','银雁专送',0,1,1,1,0,0,70),
('chaoyun','超运快递',0,1,0,1,0,0,80),
('czlbwl','凌邦物流',0,1,0,1,0,0,90),
('debangkuaidi','德邦快递',1,1,1,1,1,1,100),
('debangwuliu','德邦物流',1,1,1,1,1,1,110),
('douyue','逗悦快运',0,1,1,1,0,1,120),
('dsukuaidi','D速快递',1,1,0,1,1,0,130),
('dushisc','渡石冷链',0,1,0,1,0,0,140),
('ems','EMS',1,1,1,1,0,0,150),
('ewe','EWE全球快递',1,1,0,1,0,0,160),
('fengwang','丰网速运',0,0,0,1,0,0,170),
('flysman','飞力士',0,1,0,1,0,0,180),
('frd','富润德',0,1,0,1,0,1,190),
('gaotian56','高田物流',0,1,0,1,0,0,200),
('honghua','鸿华物流',0,1,0,1,0,0,210),
('huisenky','汇森速运',1,1,1,1,1,1,220),
('huitongkuaidi','百世汇通',1,0,0,1,0,0,230),
('idamalu','大马鹿',1,1,1,0,0,0,240),
('jd','京东快递',1,1,1,1,1,1,250),
('jiayiwuliu','佳怡物流',0,0,0,0,1,0,260),
('jiayunmeiwuliu','加运美速递',1,1,0,1,1,1,270),
('jingdongkuaiyun','京东快运',1,1,1,1,1,1,280),
('jinguangsudikuaijian','京广速递',1,1,0,1,1,0,290),
('jtexpress','极兔速递',1,1,1,1,0,0,300),
('kqtwl','凯骐通物流',0,1,1,1,0,1,310),
('kuayue','跨越速运',1,1,1,0,1,1,320),
('lbex','龙邦快递',1,0,1,1,1,0,330),
('lianhaowuliu','联昊通速递',1,1,1,1,1,1,340),
('nezhasuyun','哪吒速运',0,1,1,1,0,0,350),
('pjbest','品骏快递',1,1,1,0,1,0,360),
('rongyu','融跃物流',0,1,1,1,0,0,370),
('shengtai','晟泰物流',0,1,1,1,0,1,380),
('shentong','申通快递',1,1,1,0,0,0,390),
('shunfeng','顺丰速运',1,1,1,1,1,1,400),
('shunfengkuaiyun','顺丰快运',1,1,1,1,1,1,410),
('shunfenglengyun','顺丰冷运',0,1,1,1,1,1,420),
('suer','速尔快递',1,1,1,0,1,1,430),
('sunjex','新杰物流',0,1,0,1,0,0,440),
('suteng','速腾快递',1,1,0,1,1,1,450),
('sxjdfreight','顺心捷达',1,1,1,1,1,1,460),
('tiandihuayu','天地华宇',0,1,1,1,1,0,470),
('weitepai','微特派',1,1,0,1,0,0,480),
('xinfengwuliu','信丰物流',1,1,1,1,1,1,490),
('xlair','快弟来了',0,1,1,1,0,0,500),
('yimidida','壹米滴答',1,1,0,1,1,1,510),
('youshuwuliu','优速快递',1,1,1,1,1,1,520),
('youzhengdsbk','邮政电商标快',0,0,1,1,1,1,530),
('youzhengguonei','邮政快递包裹',0,0,1,1,1,1,540),
('ytchengnuoda','圆通承诺达',1,1,1,1,1,0,550),
('yuantong','圆通速递',1,1,1,0,0,0,560),
('yuantongguoji','圆通国际',1,1,1,1,0,0,570),
('yunda','韵达快递',1,1,1,1,0,1,580),
('yundadiantongda','韵达点通达',1,1,1,1,0,0,590),
('yundakuaiyun','韵达快运',1,1,1,1,1,1,600),
('yztex','一站通速运',0,1,0,1,0,0,610),
('zhaijisong','宅急送',0,0,0,0,1,0,620),
('zhengqian','正乾物流',0,1,0,1,0,0,630),
('zhongtongkuaiyun','中通快运',1,1,1,1,1,1,640),
('zhongtong','中通快递',1,1,1,1,0,1,650),
('zhongyouex','众邮快递',1,1,1,1,0,0,660),
('datianwuliu','大田物流',0,0,0,1,0,0,670),
('city56','城市映急',0,0,0,1,0,0,680),
('pingandatengfei','平安达腾飞',1,1,0,1,1,1,690),
('rcwl','融诚物流',0,0,0,0,0,0,700),
('quanyikuaidi','全一快递',0,0,0,1,0,0,710),
('danniao','菜鸟速递',0,0,0,0,0,0,720)
ON DUPLICATE KEY UPDATE
 carrier_name=VALUES(carrier_name),supports_cod=VALUES(supports_cod),
 supports_pay_on_delivery=VALUES(supports_pay_on_delivery),supports_insurance=VALUES(supports_insurance),
 supports_cancel=VALUES(supports_cancel),supports_child_waybill=VALUES(supports_child_waybill),
 supports_return_receipt=VALUES(supports_return_receipt),status=1,sort_order=VALUES(sort_order);

-- Kuaidi100's official electronic-waybill cancellation document publishes a narrower supported list.
-- Do not infer cancellation support merely because a carrier supports label creation.
UPDATE logistics_carrier
SET supports_cod=0,supports_pay_on_delivery=0,supports_insurance=0,
    supports_child_waybill=0,supports_return_receipt=0,
    supports_cancel=CASE WHEN carrier_code IN (
    'annengwuliu','baishiwuliu','huisenky','debangkuaidi','jd','jinguangsudikuaijian',
    'jtexpress','kuayue','quanyikuaidi','shunfeng','shunfengkuaiyun','suteng','sxjdfreight',
    'ytchengnuoda','yunda','yundadiantongda','yundakuaiyun','jingdongkuaiyun',
    'youzhengdsbk','youzhengguonei','ems','zhongtongkuaiyun','dushisc','honghua',
    'zhengqian','shentong','shunfenglengyun','pingandatengfei'
) THEN 1 ELSE 0 END;

CREATE TABLE logistics_carrier_account (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    carrier_code VARCHAR(24) NOT NULL,
    account_name VARCHAR(96) NOT NULL,
    credentials_ciphertext MEDIUMTEXT NOT NULL COMMENT 'AES-GCM encrypted JSON; never store plaintext carrier credentials',
    enabled TINYINT NOT NULL DEFAULT 1,
    created_by BIGINT UNSIGNED NOT NULL,
    updated_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_carrier_account_merchant_id (merchant_id,id),
    UNIQUE KEY uk_logistics_carrier_account_scope (merchant_id,id,warehouse_id,carrier_code),
    UNIQUE KEY uk_logistics_carrier_account_name (merchant_id,warehouse_id,carrier_code,account_name),
    KEY idx_logistics_carrier_account_enabled (merchant_id,warehouse_id,carrier_code,enabled),
    CONSTRAINT fk_logistics_carrier_account_warehouse FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id),
    CONSTRAINT fk_logistics_carrier_account_carrier FOREIGN KEY(carrier_code) REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_logistics_carrier_account_enabled CHECK(enabled IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按仓库隔离的快递100电子面单账号';

CREATE TABLE warehouse_sender_profile (
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    sender_name VARCHAR(64) NOT NULL,
    sender_mobile VARCHAR(24) NOT NULL,
    sender_company VARCHAR(128) NULL,
    province VARCHAR(64) NOT NULL,
    city VARCHAR(64) NOT NULL,
    district VARCHAR(64) NOT NULL,
    detail_address VARCHAR(255) NOT NULL,
    updated_by BIGINT UNSIGNED NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(merchant_id,warehouse_id),
    CONSTRAINT fk_warehouse_sender_profile FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='仓库寄件人资料';

CREATE TABLE warehouse_logistics_policy (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    carrier_code VARCHAR(24) NOT NULL,
    account_id BIGINT UNSIGNED NOT NULL,
    priority_no INT NOT NULL,
    auto_select TINYINT NOT NULL DEFAULT 1,
    enabled TINYINT NOT NULL DEFAULT 1,
    pay_type VARCHAR(16) NOT NULL DEFAULT 'SHIPPER',
    exp_type VARCHAR(96) NULL,
    print_type VARCHAR(12) NOT NULL DEFAULT 'IMAGE',
    template_id VARCHAR(96) NULL,
    child_template_id VARCHAR(96) NULL,
    back_template_id VARCHAR(96) NULL,
    printer_siid VARCHAR(96) NULL,
    default_cargo VARCHAR(96) NOT NULL DEFAULT '服装',
    default_weight DECIMAL(10,3) NULL,
    updated_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_warehouse_logistics_carrier (merchant_id,warehouse_id,carrier_code),
    UNIQUE KEY uk_warehouse_logistics_priority (merchant_id,warehouse_id,priority_no),
    KEY idx_warehouse_logistics_policy (merchant_id,warehouse_id,enabled,auto_select,priority_no),
    CONSTRAINT fk_warehouse_logistics_policy_account FOREIGN KEY(merchant_id,account_id,warehouse_id,carrier_code)
      REFERENCES logistics_carrier_account(merchant_id,id,warehouse_id,carrier_code),
    CONSTRAINT fk_warehouse_logistics_policy_warehouse FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id),
    CONSTRAINT ck_warehouse_logistics_policy_priority CHECK(priority_no BETWEEN 1 AND 99),
    CONSTRAINT ck_warehouse_logistics_policy_flags CHECK(auto_select IN (0,1) AND enabled IN (0,1)),
    CONSTRAINT ck_warehouse_logistics_policy_pay_type CHECK(pay_type IN ('SHIPPER','CONSIGNEE','MONTHLY','THIRDPARTY')),
    CONSTRAINT ck_warehouse_logistics_policy_print_type CHECK(print_type IN ('NON','IMAGE','HTML','CLOUD','ORDERFIRST')),
    CONSTRAINT ck_warehouse_logistics_policy_weight CHECK(default_weight IS NULL OR default_weight > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='仓库快递优先级及电子面单产品策略';

ALTER TABLE logistics_waybill
    ADD COLUMN account_id BIGINT UNSIGNED NULL AFTER provider_order_no,
    ADD COLUMN kuaidi100_task_id VARCHAR(64) NULL AFTER account_id,
    ADD COLUMN kd_com_order_num VARCHAR(128) NULL AFTER kuaidi100_task_id,
    ADD COLUMN label_url VARCHAR(1024) NULL AFTER label_sha256,
    ADD COLUMN label_order_status VARCHAR(16) NULL AFTER label_url,
    ADD COLUMN print_status VARCHAR(16) NULL AFTER label_order_status,
    ADD COLUMN cancel_status VARCHAR(16) NULL AFTER print_status,
    ADD COLUMN provider_error_code VARCHAR(32) NULL AFTER print_status,
    ADD COLUMN provider_error_message VARCHAR(255) NULL AFTER provider_error_code,
    ADD COLUMN label_created_at DATETIME(3) NULL AFTER provider_error_message,
    ADD COLUMN cancelled_at DATETIME(3) NULL AFTER label_created_at,
    ADD UNIQUE KEY uk_waybill_merchant_id (merchant_id,id),
    ADD KEY idx_waybill_kuaidi_task (kuaidi100_task_id),
    ADD CONSTRAINT fk_waybill_carrier_account FOREIGN KEY(merchant_id,account_id) REFERENCES logistics_carrier_account(merchant_id,id);

ALTER TABLE logistics_waybill DROP CHECK ck_waybill_provider;
ALTER TABLE logistics_waybill ADD CONSTRAINT ck_waybill_provider CHECK(provider IN ('WECHAT','EXTERNAL','KUAIDI100'));
ALTER TABLE logistics_waybill ADD CONSTRAINT ck_waybill_label_order_status CHECK(label_order_status IS NULL OR label_order_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN','CANCELLED'));
ALTER TABLE logistics_waybill ADD CONSTRAINT ck_waybill_print_status CHECK(print_status IS NULL OR print_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN'));
ALTER TABLE logistics_waybill ADD CONSTRAINT ck_waybill_cancel_status CHECK(cancel_status IS NULL OR cancel_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN'));

CREATE TABLE logistics_label_order (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    task_id BIGINT UNSIGNED NOT NULL,
    request_key VARCHAR(64) NOT NULL,
    order_id VARCHAR(64) NOT NULL,
    carrier_code VARCHAR(24) NOT NULL,
    account_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    tracking_no VARCHAR(64) NULL,
    kuaidi100_task_id VARCHAR(64) NULL,
    kd_com_order_num VARCHAR(128) NULL,
    label_url VARCHAR(1024) NULL,
    provider_code VARCHAR(32) NULL,
    provider_message VARCHAR(255) NULL,
    request_snapshot JSON NULL,
    request_payload_ciphertext MEDIUMTEXT NULL COMMENT 'AES-GCM encrypted full provider payload for safe 48h idempotent reconciliation',
    response_snapshot JSON NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_label_request (merchant_id,request_key),
    UNIQUE KEY uk_logistics_label_order_id (merchant_id,order_id),
    KEY idx_logistics_label_task (merchant_id,task_id,id),
    KEY idx_logistics_label_pending (status,updated_at,id),
    CONSTRAINT fk_logistics_label_task FOREIGN KEY(task_id) REFERENCES shipping_task(id),
    CONSTRAINT fk_logistics_label_account FOREIGN KEY(merchant_id,account_id) REFERENCES logistics_carrier_account(merchant_id,id),
    CONSTRAINT fk_logistics_label_carrier FOREIGN KEY(carrier_code) REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_logistics_label_status CHECK(status IN ('PENDING','SUCCESS','FAILED','UNKNOWN','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100电子面单下单幂等记录';

CREATE TABLE logistics_provider_job (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    waybill_id BIGINT UNSIGNED NOT NULL,
    job_type VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 8,
    next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_error VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_provider_job (merchant_id,waybill_id,job_type),
    KEY idx_logistics_provider_job_due (status,next_attempt_at,id),
    CONSTRAINT fk_logistics_provider_job_waybill FOREIGN KEY(merchant_id,waybill_id) REFERENCES logistics_waybill(merchant_id,id),
    CONSTRAINT ck_logistics_provider_job_type CHECK(job_type IN ('TRACK_SUBSCRIBE')),
    CONSTRAINT ck_logistics_provider_job_status CHECK(status IN ('PENDING','PROCESSING','RETRY','SUCCEEDED','DEAD'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='物流第三方接口持久化任务队列';

CREATE TABLE logistics_callback_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    event_type VARCHAR(24) NOT NULL,
    event_hash CHAR(64) NOT NULL,
    carrier_code VARCHAR(24) NULL,
    tracking_no VARCHAR(64) NULL,
    provider_task_id VARCHAR(64) NULL,
    event_status VARCHAR(24) NULL,
    processed_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_callback_event_hash (merchant_id,event_hash),
    KEY idx_logistics_callback_tracking (merchant_id,carrier_code,tracking_no,created_at),
    CONSTRAINT fk_logistics_callback_event_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
    CONSTRAINT ck_logistics_callback_event_type CHECK(event_type IN ('TRACK','LABEL_PRINT','LABEL_EXCEPTION'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100回调去重及审计';

INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES
('LOGISTICS_ACCOUNT_MANAGE','管理快递100电子面单账号','API','/api/v1/admin/logistics/kuaidi100/accounts','POST',1),
('LOGISTICS_POLICY_MANAGE','管理仓库快递优先级','API','/api/v1/admin/logistics/kuaidi100/policies','PUT',1),
('LOGISTICS_LABEL_CREATE','申请快递100电子面单','API','/api/v1/admin/logistics/kuaidi100/label-orders','POST',1),
('LOGISTICS_LABEL_CANCEL','取消快递100电子面单','API','/api/v1/admin/logistics/kuaidi100/waybills/{id}/cancel','POST',1),
('LOGISTICS_LABEL_PRINT','复打快递100电子面单','API','/api/v1/admin/logistics/kuaidi100/waybills/{id}/reprint','POST',1)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),status=VALUES(status);

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
ON p.permission_code IN ('LOGISTICS_ACCOUNT_MANAGE','LOGISTICS_POLICY_MANAGE','LOGISTICS_LABEL_CREATE','LOGISTICS_LABEL_CANCEL','LOGISTICS_LABEL_PRINT')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;

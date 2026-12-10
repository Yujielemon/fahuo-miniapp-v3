-- V49 快递100扩展接入：拦截改址记录、地图轨迹节流缓存、自定义打印任务，
-- 以及短信 outbox 任务类型（复用 logistics_provider_job，不另建短信表）。
-- 短信去重靠 logistics_provider_job 的 uk_logistics_provider_job
-- (merchant_id, waybill_id, job_type)，同一运单同一模板只会有一条任务。

CREATE TABLE kuaidi100_intercept_order (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    waybill_id BIGINT UNSIGNED NOT NULL,
    order_no VARCHAR(32) NOT NULL,
    carrier_code VARCHAR(24) NOT NULL,
    tracking_no VARCHAR(64) NOT NULL,
    intercept_type VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'REQUESTED',
    provider_code VARCHAR(32) NULL,
    provider_message VARCHAR(255) NULL,
    intercept_result INT NULL,
    intercept_result_desc VARCHAR(255) NULL,
    return_tracking_no VARCHAR(64) NULL,
    request_json JSON NULL,
    callback_json JSON NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    KEY idx_intercept_waybill (merchant_id,waybill_id,id),
    KEY idx_intercept_tracking (merchant_id,carrier_code,tracking_no),
    CONSTRAINT fk_intercept_waybill FOREIGN KEY(merchant_id,waybill_id) REFERENCES logistics_waybill(merchant_id,id),
    CONSTRAINT ck_intercept_type CHECK(intercept_type IN ('RETURN_SEND_STATION','RETURN_SEND_ADDR','MODIFY_ADDR')),
    CONSTRAINT ck_intercept_status CHECK(status IN ('REQUESTED','INTERCEPTING','SUCCESS','FAILED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100拦截改址记录';

-- 地图轨迹查询节流缓存：快递100要求同一单至少间隔半小时、24 小时不超 48 次。
-- 30 分钟内重复查询直接返回缓存的 trailUrl 与节点，不再调接口、不再计费。
CREATE TABLE kuaidi100_map_track_query (
    merchant_id BIGINT UNSIGNED NOT NULL,
    waybill_id BIGINT UNSIGNED NOT NULL,
    trail_url VARCHAR(1024) NULL,
    nodes_json JSON NULL,
    queried_at DATETIME(3) NOT NULL,
    PRIMARY KEY(merchant_id,waybill_id),
    CONSTRAINT fk_maptrack_waybill FOREIGN KEY(merchant_id,waybill_id) REFERENCES logistics_waybill(merchant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100地图轨迹查询节流缓存';

-- 自定义打印（发货单）任务记录。复打走 method=printOld，回调走打印状态回调。
-- 不复用 logistics_print_job：那张表的 mode CHECK 只允许 LOCAL/CLOUD，
-- 且要求面单 PDF 摘要，与自定义打印模板任务语义不同。
CREATE TABLE kuaidi100_custom_print_job (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    waybill_id BIGINT UNSIGNED NOT NULL,
    order_no VARCHAR(32) NOT NULL,
    print_type VARCHAR(16) NOT NULL,
    template_id VARCHAR(96) NOT NULL,
    provider_task_id VARCHAR(64) NULL,
    label_url VARCHAR(1024) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'REQUESTED',
    provider_code VARCHAR(32) NULL,
    provider_message VARCHAR(255) NULL,
    custom_param_json JSON NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    KEY idx_custom_print_waybill (merchant_id,waybill_id,id),
    UNIQUE KEY uk_custom_print_task (merchant_id,provider_task_id),
    CONSTRAINT fk_custom_print_waybill FOREIGN KEY(merchant_id,waybill_id) REFERENCES logistics_waybill(merchant_id,id),
    CONSTRAINT ck_custom_print_status CHECK(status IN ('REQUESTED','SUCCESS','FAILED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100自定义打印（发货单）任务';

-- 短信 outbox：复用 logistics_provider_job，放宽 job_type CHECK。
ALTER TABLE logistics_provider_job DROP CHECK ck_logistics_provider_job_type;
ALTER TABLE logistics_provider_job ADD CONSTRAINT ck_logistics_provider_job_type
    CHECK(job_type IN ('TRACK_SUBSCRIBE','SMS_SHIPPED','SMS_SIGNED'));

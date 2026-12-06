-- Do not assume any stacking behavior until the full Scheme E rule catalogue is restored.
ALTER TABLE price_rule
    MODIFY COLUMN stacking_policy VARCHAR(24) NOT NULL DEFAULT 'UNSPECIFIED'
    COMMENT '待按方案E规则清单映射的叠加策略编码';

-- V35: complete the domestic carrier parameter dictionary supplied for Kuaidi100.
-- Product types and credential requirements are dictionary data, not hard-coded in controllers.
-- Cancellation capability remains the narrower list from Kuaidi100's dedicated cancellation API document.

INSERT INTO logistics_carrier
(carrier_code,carrier_name,supports_cod,supports_pay_on_delivery,supports_insurance,supports_cancel,supports_child_waybill,supports_return_receipt,sort_order)
VALUES
('drxb','德润鲜邦冷链',0,0,0,0,0,0,730),
('feisu','飞速物流',0,0,0,0,0,0,740),
('kaiyuan','开源物流',0,0,0,0,0,0,750)
ON DUPLICATE KEY UPDATE carrier_name=VALUES(carrier_name),status=1,sort_order=VALUES(sort_order);

CREATE TABLE logistics_carrier_product (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    carrier_code VARCHAR(24) NOT NULL,
    exp_type VARCHAR(96) NOT NULL,
    sort_order INT NOT NULL DEFAULT 100,
    status TINYINT NOT NULL DEFAULT 1,
    source_name VARCHAR(32) NOT NULL DEFAULT 'KUAIDI100',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_carrier_product (carrier_code,exp_type),
    KEY idx_logistics_carrier_product_active (carrier_code,status,sort_order,id),
    CONSTRAINT fk_logistics_carrier_product_carrier FOREIGN KEY(carrier_code)
        REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_logistics_carrier_product_status CHECK(status IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100承运商产品类型expType字典';

INSERT INTO logistics_carrier_product(carrier_code,exp_type,sort_order) VALUES
('annengwuliu','标准快递',10),('annengwuliu','标准快运',20),('annengwuliu','Mini电商大件',30),('annengwuliu','定时达',40),('annengwuliu','普惠达',50),('annengwuliu','Mini电商小件',60),
('baishiwuliu','标准快递',10),
('baitengwuliu','慢件',10),('baitengwuliu','快件',20),('baitengwuliu','航空',30),
('drxb','鲜惠达',10),('drxb','填仓宝',20),('drxb','鲜必达',30),
('benniaosuyun','标准快递',10),('cccc58','标准快递',10),('cdxinchen56','标准快递',10),('cfss','标准快递',10),('chaoyun','标准快递',10),('czlbwl','标准快递',10),
('debangkuaidi','标准快递',10),('debangkuaidi','大件快递360',20),('debangkuaidi','特快专递',30),('debangkuaidi','特快当日',40),('debangkuaidi','特快次日',50),('debangkuaidi','航空大件隔日达',60),('debangkuaidi','特快冷链',70),('debangkuaidi','DP联运（K）',80),('debangkuaidi','DP联运（L大宗）',90),('debangkuaidi','精准大票电商',100),('debangkuaidi','微小件特惠',110),('debangkuaidi','泡货特惠',120),('debangkuaidi','重货特惠',130),('debangkuaidi','小件特快',140),('debangkuaidi','大件特快',150),('debangkuaidi','小件标快',160),('debangkuaidi','大件标快',170),('debangkuaidi','小件特惠',180),('debangkuaidi','大件特惠',190),('debangkuaidi','新精准汽运',200),('debangkuaidi','新精准卡航',210),('debangkuaidi','新精准重货',220),
('debangwuliu','精准泡货',10),('debangwuliu','精准大票',20),('debangwuliu','整车配送',30),('debangwuliu','精准专车',40),('debangwuliu','精准拼车',50),
('douyue','标准快递',10),('dsukuaidi','标准快递',10),
('dushisc','保温箱',10),('dushisc','常温零担',20),('dushisc','常温整车',30),('dushisc','冷链整车',40),('dushisc','冷链零担',50),('dushisc','干冰箱',60),
('ems','标准快递',10),('ems','代收到付',20),
('ewe','标准快递',10),('ewe','经济奶粉',20),('ewe','标准杂货',30),('ewe','经济杂货',40),('ewe','快速奶粉',50),('ewe','杂货',60),
('fengwang','标准快递',10),('fengwang','特惠',20),('flysman','慢件',10),('flysman','快件',20),('frd','标准快递',10),('gaotian56','标准快递',10),('honghua','标准快递',10),('huisenky','标准快递',10),
('idamalu','标准当日达',10),('idamalu','特惠当日达',20),('idamalu','标准快递',30),('idamalu','全国达',40),
('jd','标准快递',10),('jd','特惠送',20),('jd','京东标快',30),('jd','京东到付',40),('jd','特快送',50),('jd','城际闪送',60),('jd','同城当日达',70),('jd','次晨达',80),('jd','微小件',90),('jd','生鲜专送',100),('jd','生鲜特快',110),('jd','生鲜特惠',120),('jd','生鲜标快',130),('jd','函速达',140),('jd','特惠小包',150),('jd','特惠包裹',160),('jd','医药冷链',170),('jd','特惠小件',180),('jd','冷链专送',190),('jd','医药专送',200),('jd','电商特惠',210),('jd','京东特惠',220),('jd','电商标快',230),
('jiayiwuliu','标准快递',10),('jiayunmeiwuliu','标准快递',10),
('jingdongkuaiyun','标准快递',10),('jingdongkuaiyun','零担',20),('jingdongkuaiyun','整车直达',30),('jingdongkuaiyun','特惠重货',40),('jingdongkuaiyun','特快零担',50),('jingdongkuaiyun','航空代理',60),('jingdongkuaiyun','航空直客',70),('jingdongkuaiyun','铁路直客',80),('jingdongkuaiyun','特惠整车',90),('jingdongkuaiyun','特惠拼车',100),('jingdongkuaiyun','同城直配',110),('jingdongkuaiyun','冷链卡班',120),('jingdongkuaiyun','冷链专车',130),('jingdongkuaiyun','冷链城配',140),('jingdongkuaiyun','送货到仓',150),('jingdongkuaiyun','医药零担',160),('jingdongkuaiyun','医药整车',170),('jingdongkuaiyun','特快重货',180),('jingdongkuaiyun','医药大票零担',190),('jingdongkuaiyun','冷链小票',200),('jingdongkuaiyun','特惠专配',210),('jingdongkuaiyun','航空重货',220),
('jinguangsudikuaijian','标准快递',10),('jtexpress','标准快递',10),('jtexpress','兔优达',20),('kqtwl','标准快递',10),
('kuayue','标准快递',10),('kuayue','陆运件',20),('kuayue','同城次日',30),('kuayue','同城即日',40),('kuayue','隔日达',50),('kuayue','次日达',60),('kuayue','当天达',70),('kuayue','次晨达',80),('kuayue','省内次日',90),('kuayue','省内即日',100),('kuayue','航空件',110),('kuayue','空运',120),('kuayue','专运',130),
('lbex','标准快递',10),('lianhaowuliu','标准快递',10),('lianhaowuliu','生鲜递件',20),('nezhasuyun','标准快递',10),
('pjbest','标准快递',10),('pjbest','标准快运',20),('pjbest','整车运输',30),('rongyu','标准快递',10),('rongyu','生鲜件',20),('shengtai','标准快递',10),
('shentong','标准快递',10),('shentong','生鲜件',20),
('shunfeng','顺丰特快',10),('shunfeng','顺丰标快',20),('shunfeng','电商特惠',30),('shunfeng','顺丰即日',40),('shunfeng','电商速配',50),('shunfeng','顺丰宝平邮',60),('shunfeng','顺丰宝挂号',70),('shunfeng','医药常温',80),('shunfeng','医药专递',90),('shunfeng','物流普运',100),('shunfeng','冷运到家',110),('shunfeng','生鲜速配',120),('shunfeng','生鲜专递',130),('shunfeng','大闸蟹专递',140),('shunfeng','汽配专线',150),('shunfeng','重货快运',160),('shunfeng','国际特惠（试点）',170),('shunfeng','行邮专列',180),('shunfeng','医药专运（常温）',190),('shunfeng','医药专运（温控）',200),('shunfeng','国际特惠-文件',210),('shunfeng','国际特惠-B类包裹',220),('shunfeng','国际特惠-D类包裹',230),('shunfeng','国际特惠（保税）',240),('shunfeng','国际特惠（商家代理）',250),('shunfeng','电商专配',260),('shunfeng','顺丰国际标快（包裹）',270),('shunfeng','顺丰干配',280),('shunfeng','专线普运',290),('shunfeng','小票零担',300),('shunfeng','顺丰微小件',310),('shunfeng','限时次日',320),('shunfeng','特惠专配',330),('shunfeng','高铁专送',340),('shunfeng','大票直送',350),('shunfeng','陆运包裹',360),('shunfeng','商务标快',370),('shunfeng','电商退货',380),('shunfeng','丰网速运',390),('shunfeng','电商标快',400),('shunfeng','冷运标快',410),('shunfeng','极速包裹',420),('shunfeng','极置店配',430),('shunfeng','极置店配（专线）',440),('shunfeng','前置小时达',450),('shunfeng','前置当天达',460),('shunfeng','快运标准达D类',470),('shunfeng','顺丰卡航',480),('shunfeng','顺丰卡航（D类）',490),('shunfeng','极速配',500),('shunfeng','入仓电标',510),('shunfeng','O2O店配',520),('shunfeng','前置标快',530),('shunfeng','同城半日达',540),('shunfeng','同城次日达',550),('shunfeng','顺丰空配（新）',560),('shunfeng','填舱标快',570),('shunfeng','填舱电标',580),('shunfeng','纯重特配',590),('shunfeng','精温专递',600),('shunfeng','跨城急件',610),('shunfeng','特快包裹（新）',620),('shunfeng','标快零担',630),('shunfeng','专享即日',640),('shunfeng','前置次日达',650),('shunfeng','电商微小件',660),('shunfeng','温控包裹',670),('shunfeng','填舱大件',680),('shunfeng','计划城配-共配',690),('shunfeng','生鲜专递',700),('shunfeng','商圈店配',710),
('shunfengkuaiyun','顺丰标快',10),('shunfengkuaiyun','顺丰特快',20),('shunfengkuaiyun','小票零担',30),('shunfengkuaiyun','物流普运',40),('shunfengkuaiyun','专线普运',50),('shunfengkuaiyun','重货专运',60),('shunfengkuaiyun','大票零担',70),('shunfengkuaiyun','快运标准达',80),('shunfengkuaiyun','标准零担',90),('shunfengkuaiyun','大票直送',100),('shunfengkuaiyun','整车直达',110),('shunfengkuaiyun','特惠专配',120),('shunfengkuaiyun','特惠件',130),('shunfengkuaiyun','纯重特配',140),('shunfengkuaiyun','顺丰干配',150),
('shunfenglengyun','精温专递',10),('shunfenglengyun','精温定达',20),('shunfenglengyun','精温定航',30),('shunfenglengyun','精温整车',40),('shunfenglengyun','精温特快',50),
('suer','标准快递',10),('sunjex','标准快递',10),('suteng','标准快递',10),('sxjdfreight','标准快递',10),
('tiandihuayu','标准快递',10),('tiandihuayu','定日达',20),('tiandihuayu','经济快运',30),
('weitepai','标准快递',10),('weitepai','次日达',20),('weitepai','今夜达',30),('weitepai','当日达',40),
('xinfengwuliu','标准快递',10),('xlair','国内特快',10),('yimidida','标准快递',10),('youshuwuliu','标准快递',10),
('youzhengdsbk','邮政电商标快',10),('youzhengguonei','邮政快递包裹',10),('ytchengnuoda','标准快递',10),
('yuantong','标准快递',10),('yuantong','圆准达',20),('yuantong','圆准达月结',30),('yuantong','航空件',40),('yuantong','同城特快',50),
('yuantongguoji','标准快递',10),('yunda','标准快递',10),('yunda','国际件',20),('yunda','智橙网',30),('yunda','经济件',40),('yunda','优先转',50),('yunda','韵必达',60),('yunda','优递达',70),
('yundadiantongda','标准快递',10),('yundakuaiyun','标准快递',10),('yundakuaiyun','标准快运',20),('yundakuaiyun','电商件',30),('yundakuaiyun','168大件',40),
('yztex','标准快递',10),('zhaijisong','标准快递',10),('zhengqian','标准快递',10),('zhongtongkuaiyun','标准快递',10),('zhongtongkuaiyun','标准快运',20),
('zhongtong','标准快递',10),('zhongtong','标快',20),('zhongtong','尊享',30),('zhongtong','两小时',40),('zhongtong','中通好快',50),('zhongtong','中通标快',60),
('zhongyouex','标准快递',10),('datianwuliu','标准快递',10),
('city56','中心-中心',10),('city56','中心-城市映急库房',20),('city56','城市映急库房-中心',30),('city56','中心-非城市映急库房',40),('city56','非城市映急库房-中心',50),
('pingandatengfei','标准快递',10),('rcwl','标准快递',10)
ON DUPLICATE KEY UPDATE sort_order=VALUES(sort_order),status=1;

-- Cancellation is intentionally not overwritten here: V34 already follows the narrower
-- dedicated Kuaidi100 cancellation API support list, not the broader label feature matrix.
-- These five flags are sourced from the parameter dictionary's network-waybill capability matrix.
UPDATE logistics_carrier SET
 supports_cod=CASE WHEN carrier_code IN (
 'annengwuliu','baitengwuliu','debangkuaidi','debangwuliu','dsukuaidi','ems','ewe','huisenky','huitongkuaidi',
 'idamalu','jd','jiayunmeiwuliu','jingdongkuaiyun','jinguangsudikuaijian','jtexpress','kuayue','lbex',
 'lianhaowuliu','pjbest','shentong','shunfeng','shunfengkuaiyun','suer','suteng','sxjdfreight','weitepai',
 'xinfengwuliu','yimidida','youshuwuliu','ytchengnuoda','yuantong','yuantongguoji','yunda','yundadiantongda',
 'yundakuaiyun','zhongtongkuaiyun','zhongtong','zhongyouex','pingandatengfei','rcwl'
 ) THEN 1 ELSE 0 END,
 supports_pay_on_delivery=CASE WHEN carrier_code IN (
 'annengwuliu','baishiwuliu','baitengwuliu','benniaosuyun','cccc58','cdxinchen56','cfss','chaoyun','czlbwl',
 'debangkuaidi','debangwuliu','douyue','dsukuaidi','dushisc','ems','ewe','flysman','frd','gaotian56','honghua',
 'huisenky','idamalu','jd','jingdongkuaiyun','jinguangsudikuaijian','jtexpress','kqtwl','kuayue','lianhaowuliu',
 'nezhasuyun','pjbest','rongyu','shengtai','shentong','shunfeng','shunfengkuaiyun','shunfenglengyun','suer',
 'sunjex','suteng','sxjdfreight','tiandihuayu','weitepai','xinfengwuliu','xlair','yimidida','youshuwuliu',
 'ytchengnuoda','yuantong','yuantongguoji','yunda','yundadiantongda','yundakuaiyun','yztex','zhengqian',
 'zhongtongkuaiyun','zhongtong','zhongyouex','kqtwl','pingandatengfei','rcwl'
 ) THEN 1 ELSE 0 END,
 supports_insurance=CASE WHEN carrier_code IN (
 'annengwuliu','baishiwuliu','benniaosuyun','cccc58','cfss','debangkuaidi','debangwuliu','douyue','ems','huisenky',
 'idamalu','jd','jingdongkuaiyun','jtexpress','kqtwl','kuayue','lbex','lianhaowuliu','nezhasuyun','pjbest','rongyu',
 'shengtai','shentong','shunfeng','shunfengkuaiyun','shunfenglengyun','suer','sxjdfreight','tiandihuayu','xinfengwuliu',
 'xlair','youshuwuliu','ytchengnuoda','yuantong','yuantongguoji','yunda','yundadiantongda','yundakuaiyun',
 'youzhengdsbk','youzhengguonei','zhongtongkuaiyun','zhongtong','zhongyouex','city56'
 ) THEN 1 ELSE 0 END,
 supports_child_waybill=CASE WHEN carrier_code IN (
 'annengwuliu','baishiwuliu','benniaosuyun','debangkuaidi','debangwuliu','huisenky','jd','jiayiwuliu',
 'jiayunmeiwuliu','jingdongkuaiyun','jinguangsudikuaijian','kuayue','lbex','lianhaowuliu','pjbest','shunfeng',
 'shunfengkuaiyun','shunfenglengyun','suer','suteng','sxjdfreight','tiandihuayu','xinfengwuliu','yimidida',
 'youshuwuliu','youzhengdsbk','youzhengguonei','yundakuaiyun','yztex','zhaijisong','zhongtongkuaiyun',
 'pingandatengfei','rcwl'
 ) THEN 1 ELSE 0 END,
 supports_return_receipt=CASE WHEN carrier_code IN (
 'annengwuliu','baishiwuliu','baitengwuliu','cccc58','douyue','frd','huisenky','jiayunmeiwuliu','kqtwl',
 'kuayue','lianhaowuliu','shengtai','shunfeng','shunfengkuaiyun','shunfenglengyun','suer','suteng',
 'sxjdfreight','tiandihuayu','xinfengwuliu','yimidida','youshuwuliu','yunda','yundakuaiyun',
 'youzhengdsbk','youzhengguonei','zhongtongkuaiyun','zhongtong','pingandatengfei','rcwl'
 ) THEN 1 ELSE 0 END;

CREATE TABLE logistics_carrier_credential_field (
    carrier_code VARCHAR(24) NOT NULL,
    field_code VARCHAR(24) NOT NULL,
    field_label VARCHAR(64) NOT NULL,
    is_required TINYINT NOT NULL DEFAULT 1,
    default_value VARCHAR(256) NULL,
    sort_order INT NOT NULL DEFAULT 100,
    PRIMARY KEY(carrier_code,field_code),
    CONSTRAINT fk_logistics_carrier_credential_field_carrier FOREIGN KEY(carrier_code)
        REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_logistics_carrier_credential_field_code CHECK(
        field_code IN ('partnerId','partnerKey','partnerSecret','partnerName','net','tbNet','code','checkMan')
    ),
    CONSTRAINT ck_logistics_carrier_credential_field_required CHECK(is_required IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='快递100各承运商电子面单账号字段要求';

-- partnerId is the normal account identifier. Yunda Diantongda is the documented exception:
-- its dictionary uses a network code and courier code, with no partnerId.
INSERT INTO logistics_carrier_credential_field(carrier_code,field_code,field_label,is_required,default_value,sort_order)
SELECT carrier_code,'partnerId','电子面单账号/客户编码',1,NULL,10
FROM logistics_carrier WHERE carrier_code<>'yundadiantongda'
ON DUPLICATE KEY UPDATE field_label=VALUES(field_label),is_required=1;

INSERT INTO logistics_carrier_credential_field(carrier_code,field_code,field_label,is_required,default_value,sort_order) VALUES
('annengwuliu','partnerId','安能客户编码',1,NULL,10),('annengwuliu','partnerKey','密钥',1,NULL,20),
('debangkuaidi','partnerId','客户编码',1,NULL,10),('debangwuliu','partnerId','客户编码',1,NULL,10),
('ems','partnerId','协议客户号',1,NULL,10),('ems','partnerKey','电商客户标识',1,NULL,20),
('huitongkuaidi','partnerId','操作编码',1,NULL,10),('huitongkuaidi','partnerKey','密钥',1,NULL,20),
('baishiwuliu','partnerId','账户信息',1,NULL,10),('baishiwuliu','partnerKey','账户密码',1,NULL,20),
('jd','partnerId','商家编码',1,NULL,10),('kuayue','partnerId','客户编码',1,NULL,10),
('pjbest','partnerId','月结账号',1,NULL,10),('pjbest','partnerKey','客户编码',1,NULL,20),
('shentong','partnerId','客户名称',1,NULL,10),('shentong','partnerKey','客户密码',1,NULL,20),
('shentong','net','网点',1,NULL,30),('shentong','code','承载编号',1,'44',40),
('shunfeng','partnerId','月结账号',1,NULL,10),('shunfeng','partnerKey','顾客编码',1,NULL,20),
('shunfeng','partnerSecret','校验码',1,NULL,30),('shunfeng','code','承载编号',1,'sf_secret',40),
('shunfengkuaiyun','partnerId','月结账号',1,NULL,10),
('xinfengwuliu','partnerId','客户平台ID',1,NULL,10),('xinfengwuliu','partnerKey','客户平台验证码',1,NULL,20),
('xinfengwuliu','net','仓库ID',1,NULL,30),
('youshuwuliu','partnerId','发件客户编号',1,NULL,10),('youshuwuliu','partnerKey','客户校验码',1,NULL,20),
('youzhengguonei','partnerId','协议客户号',1,NULL,10),('youzhengguonei','partnerKey','电商客户标识',1,NULL,20),
('yuantong','partnerId','商家代码',1,NULL,10),('yuantong','partnerKey','商家密钥',1,NULL,20),
('yuantongguoji','partnerId','商家代码',1,NULL,10),('yuantongguoji','partnerKey','商家密钥',1,NULL,20),
('yunda','partnerId','韵达白马账号',1,NULL,10),('yunda','partnerKey','联调密码',1,NULL,20),
('zhaijisong','partnerId','月结账号',1,NULL,10),
('zhongtong','partnerId','电子面单账号',1,NULL,10),('zhongtong','partnerKey','打单密钥',1,NULL,20),
('zhongtong','net','网点编码',1,NULL,30),('zhongtong','code','承载编号',1,'ztoOpen',40),
('zhongtongkuaiyun','partnerId','合作方代码',1,NULL,10),
('ewe','partnerId','代理店验证用户名',1,NULL,10),('ewe','partnerKey','验证密码',1,NULL,20),
('ytchengnuoda','partnerId','客户编码',1,NULL,10),('ytchengnuoda','partnerKey','客户密钥',1,NULL,20),
('weitepai','partnerId','客户编码',1,NULL,10),('weitepai','partnerKey','验证码',1,NULL,20),
('dsukuaidi','partnerId','商家ID',1,NULL,10),('dsukuaidi','partnerKey','商家密码',1,NULL,20),('dsukuaidi','net','网点编码',1,NULL,30),
('cfss','partnerId','项目编码',1,NULL,10),
('jtexpress','partnerId','客户编码',1,NULL,10),('jtexpress','partnerKey','客户密码',1,NULL,20),
('huisenky','partnerId','商家编号',1,NULL,10),('huisenky','partnerKey','订购申请编号',1,NULL,20),
('huisenky','partnerName','月结客户编码',1,NULL,30),('huisenky','checkMan','业务员编码',1,NULL,40),
('zhongyouex','partnerId','客户编码',1,NULL,10),('zhongyouex','code','网点编号',1,NULL,20),
('jiayunmeiwuliu','partnerId','客户编号',1,NULL,10),('jiayunmeiwuliu','partnerName','客户名称',1,NULL,20),
('jiayunmeiwuliu','net','寄件网点编号',1,NULL,30),('jiayunmeiwuliu','checkMan','取件员编号',1,NULL,40),
('idamalu','partnerId','客户编码',1,NULL,10),('idamalu','partnerKey','客户密码',1,NULL,20),
('sxjdfreight','partnerId','商户ID',1,NULL,10),('sxjdfreight','partnerKey','服务订购号',1,NULL,20),('sxjdfreight','net','网点编号',1,NULL,30),
('yimidida','partnerId','商家编号',1,NULL,10),('yimidida','partnerKey','订购申请编号',1,NULL,20),
('jingdongkuaiyun','partnerId','客户账户号码',1,NULL,10),('jingdongkuaiyun','checkMan','事业部编码',1,NULL,20),
('yundadiantongda','code','网点编码',1,NULL,10),('yundadiantongda','checkMan','快递员编码',1,NULL,20),
('suteng','partnerId','客户编码',1,NULL,10),('suteng','net','网点名称（数字或者汉字）',1,NULL,20),('suteng','checkMan','快递员姓名',1,NULL,30),
('lianhaowuliu','partnerId','客户编号',1,NULL,10),('lianhaowuliu','checkMan','业务员编码',1,NULL,20),
('jiayiwuliu','partnerId','商家ID',1,NULL,10),('jiayiwuliu','partnerKey','商家密码',1,NULL,20),('jiayiwuliu','net','网点编号',1,NULL,30),
('jinguangsudikuaijian','partnerId','客户编码',1,NULL,10),
('yundakuaiyun','partnerId','合作商ID',1,NULL,10),('yundakuaiyun','partnerKey','密码',1,NULL,20),
('tiandihuayu','partnerId','客户编号',1,NULL,10),('tiandihuayu','net','出发部门',1,NULL,20),('tiandihuayu','checkMan','出发部门编号',1,NULL,30),
('cccc58','partnerId','月结账号',1,NULL,10),('cccc58','partnerKey','秘钥',1,NULL,20),
('shunfenglengyun','partnerId','客户编码',1,NULL,10),('shunfenglengyun','partnerKey','项目码',1,NULL,20),
('shunfenglengyun','partnerName','月结编码',1,NULL,30),('shunfenglengyun','checkMan','货主编码',1,NULL,40),
('kqtwl','partnerId','月结账号',1,NULL,10),
('baitengwuliu','partnerId','客户编码',1,NULL,10),('baitengwuliu','partnerKey','密码',1,NULL,20),
('benniaosuyun','partnerId','客户编码',1,NULL,10),('benniaosuyun','partnerKey','密码',1,NULL,20),
('douyue','partnerId','月结账号',1,NULL,10),
('datianwuliu','partnerId','客户编码',1,NULL,10),('datianwuliu','partnerKey','密码',1,NULL,20),
('city56','partnerId','付费账号',1,NULL,10),
('feisu','partnerId','月结账号',1,NULL,10),
('drxb','partnerId','月结账户',1,NULL,10),
('kaiyuan','partnerId','uName',1,NULL,10),('kaiyuan','partnerKey','uToken',1,NULL,20),
('pingandatengfei','partnerId','客户编号',1,NULL,10),('pingandatengfei','partnerKey','KEY',1,NULL,20),
('rcwl','partnerId','月结账户',1,NULL,10),('rcwl','partnerName','客户名称',1,NULL,20),
('honghua','partnerId','网点ID',1,NULL,10),('honghua','partnerName','用户名',1,NULL,20),
('zhengqian','partnerId','网点ID',1,NULL,10),('zhengqian','partnerName','用户名',1,NULL,20),
('dushisc','partnerId','月结账号',1,NULL,10),('dushisc','partnerSecret','月结密码',1,NULL,20)
ON DUPLICATE KEY UPDATE field_label=VALUES(field_label),is_required=VALUES(is_required),
 default_value=VALUES(default_value),sort_order=VALUES(sort_order);

UPDATE logistics_carrier_credential_field SET field_label='客户编码'
WHERE carrier_code IN ('gaotian56','sunjex','debangkuaidi','debangwuliu') AND field_code='partnerId';
UPDATE logistics_carrier_credential_field SET field_label='客户编码'
WHERE carrier_code='nezhasuyun' AND field_code='partnerId';

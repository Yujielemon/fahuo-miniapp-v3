package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class ConsumerPackageLogisticsService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Kuaidi100LogisticsGateway gateway;
    private final ObjectMapper json;

    public ConsumerPackageLogisticsService(JdbcTemplate jdbc,PlatformTransactionManager manager,
            Kuaidi100LogisticsGateway gateway,ObjectMapper json) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(manager);
        this.gateway=gateway;
        this.json=json==null?new ObjectMapper():json;
    }

    public List<PackageShipment> list(ConsumerPrincipal principal,String orderNo) {
        long orderId=ownedOrder(principal,orderNo);
        return jdbc.query("""
                SELECT p.id,p.package_no,p.status,w.warehouse_name,p.shipped_at,
                       l.provider,l.carrier_code,c.carrier_name,l.tracking_no,l.sync_status,l.track_json,l.track_at,
                       CASE WHEN l.sync_at IS NULL THEN 0
                            ELSE GREATEST(0,60-TIMESTAMPDIFF(SECOND,l.sync_at,NOW(3))) END AS refresh_remaining
                FROM order_fulfillment f
                JOIN logistics_package p ON p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id
                JOIN warehouse w ON w.merchant_id=f.merchant_id AND w.id=f.warehouse_id
                LEFT JOIN logistics_waybill l ON l.merchant_id=p.merchant_id AND l.fulfillment_id=p.fulfillment_id
                    AND l.package_id=p.id AND l.status='ACTIVE'
                LEFT JOIN logistics_carrier c ON c.carrier_code=l.carrier_code
                WHERE f.merchant_id=? AND f.order_id=? AND p.status<>'CANCELLED'
                ORDER BY f.id,p.id
                """,(r,n)->new PackageShipment(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),
                r.getObject(5,java.time.LocalDateTime.class),r.getString(6),r.getString(7),r.getString(8),
                r.getString(9),r.getString(10),readTracks(r.getString(11)),
                r.getObject(12,java.time.LocalDateTime.class),
                gateway!=null&&gateway.enabled()&&("SHIPPED".equals(r.getString(3))||"SIGNED".equals(r.getString(3)))
                        &&"KUAIDI100".equals(r.getString(6)),
                r.getInt(13)),principal.merchantId(),orderId);
    }

    public RefreshResult refresh(ConsumerPrincipal principal,String orderNo) {
        if(gateway==null||!gateway.enabled())
            throw BusinessException.conflict("LOGISTICS_SYNC_DISABLED","商家暂未启用快递100物流自动查询");
        List<Target> targets=tx.execute(status->{
            long orderId=ownedOrder(principal,orderNo);
            List<Target> candidates=jdbc.query("""
                    SELECT p.id,l.id,l.carrier_code,l.tracking_no,o.recipient_phone_snapshot
                    FROM sales_order o
                    JOIN order_fulfillment f ON f.merchant_id=o.merchant_id AND f.order_id=o.id
                    JOIN logistics_package p ON p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id
                    JOIN logistics_waybill l ON l.merchant_id=p.merchant_id AND l.fulfillment_id=p.fulfillment_id
                        AND l.package_id=p.id AND l.status='ACTIVE' AND l.provider='KUAIDI100'
                    WHERE o.merchant_id=? AND o.id=? AND p.status IN ('SHIPPED','SIGNED')
                    ORDER BY p.id FOR UPDATE
                    """,(r,n)->new Target(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),
                    r.getString(5),null),principal.merchantId(),orderId);
            List<Target> ready=new ArrayList<>();
            for(Target target:candidates) {
                String key=UUID.randomUUID().toString();
                int changed=jdbc.update("""
                        UPDATE logistics_waybill SET sync_at=NOW(3),sync_key=?,sync_status='QUERYING'
                        WHERE merchant_id=? AND id=? AND status='ACTIVE'
                          AND (sync_at IS NULL OR sync_at<DATE_SUB(NOW(3),INTERVAL 60 SECOND))
                        """,key,principal.merchantId(),target.waybillId());
                ready.add(target.withResult(changed==1?key:null,changed==1?"QUERYING":"THROTTLED"));
            }
            return ready;
        });
        if(targets==null||targets.isEmpty())return new RefreshResult("NO_SHIPPED_PACKAGES",0,0,List.of());

        List<RefreshItem> results=new ArrayList<>();
        int success=0,attempted=0;
        for(Target target:targets) {
            if(target.syncKey()==null) {
                results.add(new RefreshItem(target.packageId(),"THROTTLED",0));
                continue;
            }
            attempted++;
            try {
                List<Track> tracks=gateway.query(target.carrierCode(),target.trackingNo(),target.recipientPhone());
                if(tracks==null||tracks.size()>200||tracks.stream().anyMatch(t->t==null||t.time()<=0||t.type()<0
                        ||t.description()==null||t.description().length()>120))
                    throw new IllegalStateException("物流轨迹响应无效");
                String value=json.writeValueAsString(tracks);
                int changed=jdbc.update("""
                        UPDATE logistics_waybill SET sync_status='SUCCESS',track_json=?,track_at=NOW(3)
                        WHERE merchant_id=? AND id=? AND sync_key=?
                        """,value,principal.merchantId(),target.waybillId(),target.syncKey());
                if(changed==1) {
                    success++;
                    results.add(new RefreshItem(target.packageId(),"SUCCESS",tracks.size()));
                } else results.add(new RefreshItem(target.packageId(),"SUPERSEDED",0));
            } catch(Exception ex) {
                jdbc.update("""
                        UPDATE logistics_waybill SET sync_status='FAILED'
                        WHERE merchant_id=? AND id=? AND sync_key=?
                        """,principal.merchantId(),target.waybillId(),target.syncKey());
                results.add(new RefreshItem(target.packageId(),"FAILED",0));
            }
        }
        boolean skipped=results.stream().anyMatch(item->"THROTTLED".equals(item.syncStatus())
                ||"SUPERSEDED".equals(item.syncStatus()));
        String state=success>0&&(success<results.size()||skipped)?"PARTIAL":
                success>0?"SUCCESS":attempted==0?"THROTTLED":"FAILED";
        return new RefreshResult(state,success,attempted,results);
    }

    private long ownedOrder(ConsumerPrincipal principal,String orderNo) {
        if(principal==null||principal.customerId()<1||principal.merchantId()<1)
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED","请先登录");
        if(orderNo==null||!orderNo.matches("[A-Za-z0-9._:-]{1,32}"))
            throw BusinessException.badRequest("LOGISTICS_ORDER_INVALID","订单编号无效");
        Long id=jdbc.query("""
                SELECT id FROM sales_order
                WHERE merchant_id=? AND customer_id=? AND order_no=?
                """,r->r.next()?r.getLong(1):null,principal.merchantId(),principal.customerId(),orderNo);
        if(id==null)throw BusinessException.notFound("ORDER_NOT_FOUND","订单不存在");
        return id;
    }

    private List<Track> readTracks(String value) {
        if(value==null||value.isBlank())return List.of();
        try {
            List<Track> tracks=json.readValue(value,new TypeReference<List<Track>>(){});
            return tracks==null?List.of():tracks;
        } catch(Exception ex) {
            return List.of();
        }
    }

    private record Target(long packageId,long waybillId,String carrierCode,String trackingNo,
            String recipientPhone,String syncKey,String state) {
        Target(long packageId,long waybillId,String carrierCode,String trackingNo,String recipientPhone,String syncKey) {
            this(packageId,waybillId,carrierCode,trackingNo,recipientPhone,syncKey,null);
        }
        Target withResult(String key,String status) {
            return new Target(packageId,waybillId,carrierCode,trackingNo,recipientPhone,key,status);
        }
    }

    public record PackageShipment(long packageId,String packageNo,String packageStatus,String warehouseName,
            java.time.LocalDateTime shippedAt,String provider,String carrierCode,String carrierName,String trackingNo,
            String syncStatus,List<Track> tracks,java.time.LocalDateTime trackAt,boolean refreshSupported,
            int refreshRemainingSeconds) {}
    public record RefreshItem(long packageId,String syncStatus,int trackCount) {}
    public record RefreshResult(String syncStatus,int successCount,int attemptedCount,List<RefreshItem> items) {}
}

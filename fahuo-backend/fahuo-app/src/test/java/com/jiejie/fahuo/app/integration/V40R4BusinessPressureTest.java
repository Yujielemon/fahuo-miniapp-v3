package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.*;
import com.jiejie.fahuo.app.wechat.*;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** R4 bounded CI pressure: real migrated schema and production services, fake provider only.
 * No retry of failed worker calls, no Docker-less acceptance, no production data.
 */
@Testcontainers(disabledWithoutDocker=true)
class V40R4BusinessPressureTest {
    @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_r4_pressure").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));
    @RegisterExtension static final MysqlLockDiagnostics DIAGNOSTICS=new MysqlLockDiagnostics(MYSQL);
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private TransactionTemplate tx;
    private int serial;

    @BeforeEach void migrate(){
        jdbc=new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        tm=new DataSourceTransactionManager(jdbc.getDataSource());
        tx=new TransactionTemplate(tm);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private long id(String sql,Object... args){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,args));}
    private String state(String sql,Object... args){return jdbc.queryForObject(sql,String.class,args);}
    private BigDecimal money(String sql,Object... args){return jdbc.queryForObject(sql,BigDecimal.class,args);}
    private String key(String prefix){return prefix+"-r4-"+(++serial)+"-000000";}
    private record Buyer(ConsumerPrincipal principal,long address,String openid){}
    private record Fixture(long m,long sku,long a,long b,long actor,long reviewer,
                           ConsumerAddressService addresses,ConsumerOrderService orders,
                           ConsumerPaymentService payments,AdminWarehouseService warehouses,
                           AdminFulfillmentService fulfillment){}
    private Fixture fixture(String merchant,long stockA,long stockB){
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)",merchant,merchant);
        long m=id("SELECT id FROM sys_merchant WHERE merchant_code=?",merchant);
        for(String staff:List.of("actor","reviewer"))
            jdbc.update("INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at) VALUES(?,?,'test-only-hash',?,1,0,NOW(3))",m,staff,staff);
        long actor=id("SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",m);
        long reviewer=id("SELECT id FROM sys_staff WHERE merchant_id=? AND username='reviewer'",m);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'R4-STYLE','R4 fixture',1,0,50.00)",m);
        long product=id("SELECT id FROM product WHERE merchant_id=? AND style_code='R4-STYLE'",m);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'R4-SKU','black','M',1)",m,product);
        long sku=id("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='R4-SKU'",m);
        var logs=new OperationLogService(jdbc);
        var warehouses=new AdminWarehouseService(jdbc,tm,logs);
        long a=warehouses.saveWarehouse(m,null,actor,new AdminWarehouseService.WarehouseCommand("A","A",null,1,true,0)).id();
        long b=warehouses.saveWarehouse(m,null,actor,new AdminWarehouseService.WarehouseCommand("B","B",null,1,false,1)).id();
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value) VALUES(?,?,?,?,0,?,?),(?,?,?,?,0,?,?)",
                m,a,sku,stockA,stockA,BigDecimal.valueOf(stockA*20L),m,b,sku,stockB,stockB,BigDecimal.valueOf(stockB*20L));
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",m);
        var addresses=new ConsumerAddressService(jdbc,merchant);
        var quotes=new ConsumerPriceQuoteService(jdbc,new SchemeEPricingService(jdbc),merchant);
        var orders=new ConsumerOrderService(jdbc,quotes,addresses,merchant);
        var payments=new ConsumerPaymentService(jdbc,new WechatPayGateway(){
            public boolean isEnabled(){return true;}
            public String appId(){return "wx-r4-test";}
            public String merchantId(){return "1900000001";}
            public PaymentInvocation createPrepay(String n,int f,String o,String d,String t){throw new UnsupportedOperationException();}
            public Transaction query(String n){throw new UnsupportedOperationException();}
            public void close(String n){throw new UnsupportedOperationException();}
            public Transaction parseNotification(String s,String n,String sig,String t,String typ,String body){throw new UnsupportedOperationException();}
        },orders,new ObjectMapper(),tm,merchant);
        var admin=new AdminOrderService(jdbc,tm,orders,logs);
        return new Fixture(m,sku,a,b,actor,reviewer,addresses,orders,payments,warehouses,new AdminFulfillmentService(jdbc,tm,admin,logs));
    }
    private Buyer buyer(Fixture f,int quantity){
        String n=key("buyer");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?, ?,1)",f.m,n,n,n);
        long c=id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",f.m,n);
        var principal=new ConsumerPrincipal(c,f.m,n);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",f.m,c);
        long cart=id("SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",f.m,c);
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",f.m,cart,f.sku,quantity);
        var address=tx.execute(s->f.addresses.create(principal,new ConsumerAddressService.AddressCommand("测试","13800138000","浙江省","杭州市","西湖区","测试地址",null,true)));
        return new Buyer(principal,address.id(),n);
    }
    private ConsumerOrderService.OrderView checkout(Fixture f,Buyer b,String k){
        return tx.execute(s->f.orders.createOrder(b.principal,b.address,k,""));
    }
    private Transaction payment(Fixture f,Buyer b,ConsumerOrderService.OrderView o){
        String trade=String.format(Locale.ROOT,"%032d",o.orderId());
        jdbc.update("INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status) VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')",
                f.m,o.orderId(),b.principal.customerId(),trade,o.payableAmount());
        var amount=new TransactionAmount();amount.setCurrency("CNY");amount.setTotal(o.payableAmount().movePointRight(2).intValueExact());
        var payer=new TransactionPayer();payer.setOpenid(b.openid);
        var t=new Transaction();t.setAppid("wx-r4-test");t.setMchid("1900000001");t.setOutTradeNo(trade);
        t.setTransactionId(String.format(Locale.ROOT,"42%030d",o.orderId()));t.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        t.setTradeType(Transaction.TradeTypeEnum.JSAPI);t.setAmount(amount);t.setPayer(payer);
        t.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());return t;
    }
    private void expire(ConsumerOrderService.OrderView o){
        jdbc.update("UPDATE sales_order SET created_at=DATE_SUB(NOW(3),INTERVAL 16 MINUTE),payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?",o.orderId());
    }
    private long onHand(Fixture f){return id("SELECT SUM(on_hand_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,f.sku);}
    private long reserved(Fixture f){return id("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,f.sku);}
    private void integrity(Fixture f){
        assertEquals(0,id("SELECT COUNT(*) FROM inventory WHERE merchant_id=? AND (reserved_qty<0 OR on_hand_qty<0 OR reserved_qty>on_hand_qty)",f.m));
    }
    private void txnCount(Fixture f,long order,String type,long expected){
        assertEquals(expected,id("SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type=?",f.m,order,type));
    }

    /** Every submitted task starts behind one barrier; all exceptions propagate, bounded globally. */
    private static <T> List<T> run(List<Callable<T>> tasks)throws Exception{
        ExecutorService pool=Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready=new CountDownLatch(tasks.size()),start=new CountDownLatch(1);
        List<Future<T>> futures=new ArrayList<>();
        try{
            for(Callable<T> call:tasks)futures.add(pool.submit(()->{
                ready.countDown();if(!start.await(15,TimeUnit.SECONDS))throw new IllegalStateException("start barrier timeout");
                return call.call();
            }));
            assertTrue(ready.await(15,TimeUnit.SECONDS),"all workers ready");
            start.countDown();long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
            List<T> result=new ArrayList<>();
            for(Future<T> f:futures)result.add(f.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS));
            return result;
        }finally{
            start.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS),"workers stopped");
        }
    }

    @Test void simultaneousCheckoutCannotOversellAndReplaysExactlyOnceAcrossTenants()throws Exception{
        for(int workers:List.of(2,5,10)){
            Fixture f=fixture("checkout-"+workers,workers-1,0);
            Fixture other=fixture("other-"+workers,1,0);
            List<Buyer> buyers=new ArrayList<>();List<String> keys=new ArrayList<>();
            List<Callable<Long>> calls=new ArrayList<>();
            for(int i=0;i<workers;i++){
                Buyer b=buyer(f,1);String k=key("checkout");buyers.add(b);keys.add(k);
                calls.add(()->{try{return checkout(f,b,k).orderId();}
                    catch(BusinessException e){assertEquals("ORDER_STOCK_NOT_ENOUGH",e.getCode());return -1L;}});
            }
            Buyer isolated=buyer(other,1);String otherKey=key("isolated");
            calls.add(()->checkout(other,isolated,otherKey).orderId());
            List<Long> ids=run(calls);
            assertEquals(workers-1,ids.subList(0,workers).stream().filter(x->x>0).count());
            assertEquals(1,id("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",other.m));
            assertEquals(workers-1,id("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",f.m));
            assertEquals(workers-1,reserved(f));assertEquals(workers-1,onHand(f));assertEquals(1,reserved(other));
            int winner=0;while(ids.get(winner)<0)winner++;
            Buyer replayBuyer=buyers.get(winner);String replayKey=keys.get(winner);long expected=ids.get(winner);
            List<Callable<Long>> replays=new ArrayList<>();
            for(int i=0;i<workers;i++)replays.add(()->checkout(f,replayBuyer,replayKey).orderId());
            for(long result:run(replays))assertEquals(expected,result);
            assertEquals(workers-1,id("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",f.m));
            integrity(f);integrity(other);
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void mixedPaymentReplayAndExpiryPreserveOrderAndInventory()throws Exception{
        for(int round=0;round<3;round++){
            Fixture f=fixture("payment-"+round,20,0);
            List<ConsumerOrderService.OrderView> paidOrders=new ArrayList<>(),expired=new ArrayList<>();
            List<Callable<Boolean>> calls=new ArrayList<>();
            for(int i=0;i<2;i++){
                Buyer b=buyer(f,2);var o=checkout(f,b,key("pay"));var t=payment(f,b,o);expire(o);
                // Delivery is late, but the provider's successful payment occurred before the shortened deadline.
                t.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).minusMinutes(1).toString());paidOrders.add(o);
                calls.add(()->{f.payments.handleVerifiedNotification(t);return true;});
                calls.add(()->{f.payments.handleVerifiedNotification(t);return true;});
                calls.add(()->{assertTrue(Boolean.FALSE.equals(tx.execute(s->f.orders.closeExpiredOrder(o.orderId()))));return true;});
                Buyer unpaid=buyer(f,1);var u=checkout(f,unpaid,key("expiry"));expire(u);expired.add(u);
                calls.add(()->tx.execute(s->f.orders.closeExpiredOrder(u.orderId())));
                calls.add(()->tx.execute(s->f.orders.closeExpiredOrder(u.orderId())));
            }
            assertEquals(8,run(calls).stream().filter(Boolean::booleanValue).count());
            for(var o:paidOrders){
                assertEquals("PAID",state("SELECT order_status FROM sales_order WHERE id=?",o.orderId()));
                assertEquals(0,o.payableAmount().compareTo(money("SELECT paid_amount FROM sales_order WHERE id=?",o.orderId())));
                txnCount(f,o.orderId(),"DEDUCT",1);txnCount(f,o.orderId(),"RELEASE",0);
            }
            for(var o:expired){
                assertEquals("CLOSED",state("SELECT order_status FROM sales_order WHERE id=?",o.orderId()));
                txnCount(f,o.orderId(),"RELEASE",1);txnCount(f,o.orderId(),"DEDUCT",0);
            }
            assertEquals(16,onHand(f));assertEquals(0,reserved(f));integrity(f);
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void multiWarehousePackagesCompeteWithoutOverAllocation()throws Exception{
        for(int round=0;round<3;round++){
            Fixture f=fixture("packages-"+round,4,4);
            ReflectionTestUtils.setField(f.orders,"multiWarehouseCheckoutEnabled",true);
            Buyer b=buyer(f,8);var o=checkout(f,b,key("split"));f.payments.handleVerifiedNotification(payment(f,b,o));
            assertEquals("MULTI",state("SELECT fulfillment_mode FROM sales_order WHERE id=?",o.orderId()));
            long a=id("SELECT id FROM order_fulfillment WHERE order_id=? AND warehouse_id=?",o.orderId(),f.a);
            long z=id("SELECT id FROM order_fulfillment WHERE order_id=? AND warehouse_id=?",o.orderId(),f.b);
            List<Callable<Boolean>> calls=new ArrayList<>();
            for(long task:List.of(a,z)){
                f.fulfillment.startPicking(f.m,task,f.actor);
                long item=f.fulfillment.detail(f.m,task).items().get(0).orderItemId();
                for(int j=0;j<5;j++){
                    String k=key("parcel");
                    calls.add(()->{try{
                        f.fulfillment.createPackage(f.m,task,f.actor,new AdminFulfillmentService.CreatePackageCommand(k,List.of(new AdminFulfillmentService.PackageItemCommand(item,2L)),null));
                        return true;
                    }catch(BusinessException e){assertEquals("FULFILLMENT_PACKAGE_OVER_ALLOCATED",e.getCode());return false;}});
                }
            }
            assertEquals(4,run(calls).stream().filter(Boolean::booleanValue).count());
            for(long task:List.of(a,z)){
                var parcels=f.fulfillment.packageWorkspace(f.m,task).packages();
                assertEquals(2,parcels.size());
                long parcel=parcels.get(0).packageId();
                List<Callable<String>> transitions=List.of(
                    ()->{try{f.fulfillment.packPackage(f.m,task,parcel,f.actor);return "PACKED";}catch(BusinessException e){assertEquals("FULFILLMENT_PACKAGE_STATE",e.getCode());return "CONFLICT";}},
                    ()->{try{f.fulfillment.cancelPackage(f.m,task,parcel,f.actor);return "CANCELLED";}catch(BusinessException e){assertEquals("FULFILLMENT_PACKAGE_STATE",e.getCode());return "CONFLICT";}});
                var results=run(transitions);assertEquals(1,results.stream().filter("CONFLICT"::equals).count());
                String actual=state("SELECT status FROM logistics_package WHERE id=?",parcel);
                assertTrue(results.contains(actual));assertTrue(List.of("PACKED","CANCELLED").contains(actual));
            }
            assertEquals(0,onHand(f));assertEquals(0,reserved(f));txnCount(f,o.orderId(),"DEDUCT",2);integrity(f);
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void approvedRefundCallbacksRestockAndPackageBlockRemainIdempotent()throws Exception{
        for(int round=0;round<3;round++){
            Fixture f=fixture("refund-"+round,1,1);
            ReflectionTestUtils.setField(f.orders,"multiWarehouseCheckoutEnabled",true);
            Buyer b=buyer(f,2);var o=checkout(f,b,key("refund-order"));var paid=payment(f,b,o);
            f.payments.handleVerifiedNotification(paid);
            long task=id("SELECT id FROM order_fulfillment WHERE order_id=? AND warehouse_id=?",o.orderId(),f.a);
            f.fulfillment.startPicking(f.m,task,f.actor);
            long item=f.fulfillment.detail(f.m,task).items().get(0).orderItemId();
            long parcel=f.fulfillment.createPackage(f.m,task,f.actor,new AdminFulfillmentService.CreatePackageCommand(key("draft"),List.of(new AdminFulfillmentService.PackageItemCommand(item,1L)),null)).packages().get(0).packageId();
            var remote=new java.util.concurrent.atomic.AtomicReference<WechatRefundGateway.RefundResult>();
            var gateway=new WechatRefundGateway(){
                public boolean isEnabled(){return true;}
                public boolean refundCreationEnabled(){return true;}
                public RefundResult createRefund(String txn,String no,long fen,long total,String reason){
                    var r=new RefundResult(no,paid.getOutTradeNo(),txn,"refund-"+no,"SUCCESS",fen,total,"CNY");remote.set(r);return r;
                }
                public RefundResult queryRefund(String no){return remote.get();}
                public String parseRefundNotification(String s,String n,String sig,String t,String typ,String body){throw new UnsupportedOperationException();}
            };
            var refunds=new AdminRefundService(jdbc,gateway,tm);
            var aftersale=new AdminAftersaleService(jdbc,tm);
            var requested=aftersale.submit(b.principal,o.orderNo(),"R4 refund");
            aftersale.review(f.m,requested.id(),f.actor,true,"未发货",null);
            aftersale.approve(f.m,requested.id(),f.reviewer,"核实");
            var refund=refunds.executeApproved(f.m,requested.id());assertEquals("SUCCESS",refund.status());
            var restockService=new AdminRefundRestockService(jdbc,tm,f.warehouses,new OperationLogService(jdbc));
            var restock=restockService.submit(f.m,f.actor,new AdminRefundRestockService.Command(o.orderNo(),key("restore"),"实物核实",true));
            List<Callable<String>> calls=new ArrayList<>();
            for(int i=0;i<4;i++)calls.add(()->{refunds.verifiedNotification(refund.outRefundNo());return "SUCCESS";});
            for(int i=0;i<4;i++)calls.add(()->restockService.review(f.m,restock.id(),f.reviewer,true,true,"复核").status());
            calls.add(()->{assertEquals("ORDER_FULFILLMENT_BLOCKED",assertThrows(BusinessException.class,()->f.fulfillment.packPackage(f.m,task,parcel,f.actor)).getCode());return "BLOCKED";});
            var results=run(calls);assertEquals(4,results.stream().filter("SUCCESS"::equals).count());
            assertEquals(4,results.stream().filter("APPROVED"::equals).count());
            assertEquals(1,id("SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND status='SUCCESS'",f.m));
            assertEquals(0,o.payableAmount().compareTo(money("SELECT SUM(amount) FROM payment_refund WHERE merchant_id=? AND status='SUCCESS'",f.m)));
            assertEquals("REFUNDED",state("SELECT order_status FROM sales_order WHERE id=?",o.orderId()));
            assertEquals("CANCELLED",state("SELECT status FROM logistics_package WHERE id=?",parcel));
            assertEquals(2,onHand(f));assertEquals(0,reserved(f));integrity(f);
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void concurrentFirstInboundCreatesOneInventoryRowAndConservesStock()throws Exception{
        Fixture f=fixture("first-inbound",0,0);
        jdbc.update("DELETE FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",f.m,f.a,f.sku);
        var first=f.warehouses.submit(f.m,f.actor,new AdminWarehouseService.OperationCommand(
                key("first-inbound-a"),"INBOUND",f.a,null,f.sku,3L,"first inbound A"));
        var second=f.warehouses.submit(f.m,f.actor,new AdminWarehouseService.OperationCommand(
                key("first-inbound-b"),"INBOUND",f.a,null,f.sku,4L,"first inbound B"));
        List<Callable<String>> approvals=List.of(
                ()->f.warehouses.review(f.m,first.id(),f.reviewer,true,"approve first inbound").status(),
                ()->f.warehouses.review(f.m,second.id(),f.reviewer,true,"approve second inbound").status());
        assertEquals(List.of("APPROVED","APPROVED"),run(approvals));
        assertEquals(7,onHand(f));
        assertEquals(0,reserved(f));
        assertEquals(1,id("SELECT COUNT(*) FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",f.m,f.a,f.sku));
        assertEquals(2,id("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                  AND reference_type='INVENTORY_OPERATION' AND txn_type='INBOUND'
                """,f.m,f.a,f.sku));
        integrity(f);
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void oppositeTransfersAndPurchaseReceiptsConserveStockAndCost()throws Exception{
        Fixture f=fixture("transfer",20,20);
        var purchase=new AdminPurchaseService(jdbc,tm,f.warehouses,new OperationLogService(jdbc));
        var supplier=purchase.saveSupplier(f.m,null,f.actor,new AdminPurchaseService.SupplierCommand("SUP","supplier","test","13800138000",null,null,1));
        var po=purchase.create(f.m,f.actor,new AdminPurchaseService.Create(key("purchase"),supplier.id(),f.a,null,List.of(new AdminPurchaseService.Line(f.sku,6L,new BigDecimal("20.00")))));
        purchase.reviewOrder(f.m,po.id(),f.reviewer,true,"采购");
        long item=purchase.detail(f.m,po.id()).items().get(0).id();
        for(int round=0;round<3;round++){
            var receive=purchase.submitMove(f.m,po.id(),f.actor,new AdminPurchaseService.MoveCommand(key("receive"),item,"RECEIVE",2L,"入库"));
            List<Callable<String>> calls=new ArrayList<>();
            for(int j=0;j<4;j++){
                long from=j%2==0?f.a:f.b,to=j%2==0?f.b:f.a;
                var op=f.warehouses.submit(f.m,f.actor,new AdminWarehouseService.OperationCommand(key("transfer"),"TRANSFER",from,to,f.sku,1L,"调拨"));
                calls.add(()->f.warehouses.review(f.m,op.id(),f.reviewer,true,"复核").status());
                calls.add(()->f.warehouses.review(f.m,op.id(),f.reviewer,true,"复核").status());
            }
            for(int j=0;j<2;j++)calls.add(()->{purchase.reviewMove(f.m,po.id(),receive.id(),f.reviewer,true,"采购复核");return "APPROVED";});
            for(String s:run(calls))assertEquals("APPROVED",s);
            assertEquals(40+2L*(round+1),onHand(f));assertEquals(0,reserved(f));
            assertEquals(0,BigDecimal.valueOf(800+40L*(round+1)).compareTo(money("SELECT SUM(cost_value) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,f.sku)));
            integrity(f);
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void rollbackAfterRealCheckoutLeavesNoReservationOrOrder()throws Exception{
        Fixture f=fixture("rollback",10,0);
        List<Callable<Boolean>> calls=new ArrayList<>();
        for(int i=0;i<10;i++){
            Buyer b=buyer(f,1);String k=key("rollback");boolean rollback=i%2==0;
            calls.add(()->{
                if(rollback){
                    tx.executeWithoutResult(s->{f.orders.createOrder(b.principal,b.address,k,"");s.setRollbackOnly();});
                    return false;
                }
                checkout(f,b,k);return true;
            });
        }
        assertEquals(5,run(calls).stream().filter(Boolean::booleanValue).count());
        assertEquals(5,id("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",f.m));
        assertEquals(5,id("SELECT COUNT(*) FROM sales_order_item_reservation WHERE merchant_id=? AND status='RESERVED'",f.m));
        assertEquals(5,id("SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER' AND txn_type='RESERVE'",f.m));
        assertEquals(5,reserved(f));assertEquals(10,onHand(f));integrity(f);
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    private long addSku(Fixture f,String skuCode) {
        long product=id("SELECT id FROM product WHERE merchant_id=? AND style_code='R4-STYLE'",f.m);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,?,'blue','L',1)
                """,f.m,product,skuCode);
        return id("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",f.m,skuCode);
    }

    private void addInventory(Fixture f,long warehouse,long sku,long quantity) {
        jdbc.update("""
                INSERT INTO inventory
                    (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                VALUES(?,?,?,?,0,?,?)
                """,f.m,warehouse,sku,quantity,quantity,BigDecimal.valueOf(quantity*20L));
    }

    private Buyer buyerForSku(Fixture f,long skuId,int quantity) {
        String n=key("buyer");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?, ?,1)",f.m,n,n,n);
        long c=id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",f.m,n);
        var principal=new ConsumerPrincipal(c,f.m,n);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",f.m,c);
        long cart=id("SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",f.m,c);
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                f.m,cart,skuId,quantity);
        var address=tx.execute(s->f.addresses.create(principal,new ConsumerAddressService.AddressCommand(
                "测试","13800138000","浙江省","杭州市","西湖区","测试地址",null,true)));
        return new Buyer(principal,address.id(),n);
    }

    private Buyer buyerForSkus(Fixture f,List<Long> skuIds) {
        String n="b"+UUID.randomUUID().toString().replace("-","").substring(0,12);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?, ?,1)",f.m,n,n,n);
        long c=id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",f.m,n);
        var principal=new ConsumerPrincipal(c,f.m,n);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",f.m,c);
        long cart=id("SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",f.m,c);
        for(long skuId:skuIds) {
            jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                    f.m,cart,skuId,1);
        }
        var address=tx.execute(s->f.addresses.create(principal,new ConsumerAddressService.AddressCommand(
                "测试","13800138000","浙江省","杭州市","西湖区","测试地址",null,true)));
        return new Buyer(principal,address.id(),n);
    }

    @Test void differentSkuDifferentWarehouseCheckoutDoesNotWaitOnUnrelatedWarehouseLocks() throws Exception {
        Fixture f=fixture("sku-warehouse-isolation",1,0);
        long skuB=addSku(f,"R4-SKU-ISOLATED-B");
        addInventory(f,f.a,skuB,0);
        addInventory(f,f.b,skuB,1);
        Buyer buyerA=buyerForSku(f,f.sku,1);
        Buyer buyerB=buyerForSku(f,skuB,1);
        String keyA=key("checkout-warehouse-a");
        String keyB=key("checkout-warehouse-b");

        CountDownLatch lockHeld=new CountDownLatch(1);
        CountDownLatch releaseLock=new CountDownLatch(1);
        ExecutorService pool=Executors.newFixedThreadPool(3);
        Future<?> blocker=pool.submit(()->{
            tx.execute(status->{
                jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND id=? FOR SHARE",
                        Long.class,f.m,f.a);
                jdbc.queryForObject("SELECT id FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=? FOR UPDATE",
                        Long.class,f.m,f.a,f.sku);
                lockHeld.countDown();
                try {
                    if(!releaseLock.await(20,TimeUnit.SECONDS))
                        throw new IllegalStateException("test warehouse/SKU lock was not released");
                } catch(InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("test lock holder interrupted",ex);
                }
                return null;
            });
            return null;
        });

        Future<ConsumerOrderService.OrderView> orderA=null;
        Future<ConsumerOrderService.OrderView> orderB=null;
        try {
            assertTrue(lockHeld.await(10,TimeUnit.SECONDS),"warehouse A and SKU A locks should be held");
            CountDownLatch ready=new CountDownLatch(2);
            CountDownLatch start=new CountDownLatch(1);
            orderA=pool.submit(()->{
                ready.countDown();
                if(!start.await(15,TimeUnit.SECONDS))throw new IllegalStateException("checkout start barrier timeout");
                return checkout(f,buyerA,keyA);
            });
            orderB=pool.submit(()->{
                ready.countDown();
                if(!start.await(15,TimeUnit.SECONDS))throw new IllegalStateException("checkout start barrier timeout");
                return checkout(f,buyerB,keyB);
            });
            assertTrue(ready.await(10,TimeUnit.SECONDS),"both checkout workers should be ready");
            start.countDown();

            ConsumerOrderService.OrderView resultB=orderB.get(10,TimeUnit.SECONDS);
            assertEquals(f.b,id("SELECT warehouse_id FROM sales_order WHERE merchant_id=? AND id=?",
                    f.m,resultB.orderId()),"SKU B must allocate to its own warehouse while warehouse A is locked");
            assertFalse(blocker.isDone(),"warehouse A lock must remain held while independent checkout finishes");

            long waitDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            boolean waitingOnSkuA=false;
            while(System.nanoTime()<waitDeadline&&!waitingOnSkuA) {
                waitingOnSkuA=id("""
                        SELECT COUNT(*)
                        FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.data_locks requested
                          ON requested.ENGINE=w.ENGINE
                         AND requested.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
                        WHERE requested.OBJECT_SCHEMA=DATABASE()
                          AND requested.OBJECT_NAME='inventory'
                          AND requested.LOCK_STATUS='WAITING'
                        """)>0;
                if(!waitingOnSkuA)Thread.sleep(50);
            }
            assertTrue(waitingOnSkuA,"SKU A checkout should wait on its own inventory row, not finish against a locked row");

            releaseLock.countDown();
            blocker.get(15,TimeUnit.SECONDS);
            ConsumerOrderService.OrderView resultA=orderA.get(15,TimeUnit.SECONDS);
            assertEquals(f.a,id("SELECT warehouse_id FROM sales_order WHERE merchant_id=? AND id=?",
                    f.m,resultA.orderId()));
            assertEquals(1,id("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                    f.m,f.a,f.sku));
            assertEquals(1,id("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                    f.m,f.b,skuB));
            assertEquals(2,id("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",f.m));
            integrity(f);
        } finally {
            releaseLock.countDown();
            try { blocker.get(15,TimeUnit.SECONDS); } catch(Exception ignored) {}
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS),"warehouse/SKU checkout workers should stop");
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test void oneOrderWithDifferentSkusSplitsAcrossWarehousesAndPacksConcurrently() throws Exception {
        Fixture f=fixture("multi-sku-multi-warehouse",1,0);
        long skuB=addSku(f,"R4-SKU-MULTI-B");
        addInventory(f,f.a,skuB,0);
        addInventory(f,f.b,skuB,1);
        ReflectionTestUtils.setField(f.orders,"multiWarehouseCheckoutEnabled",true);

        Buyer buyer=buyerForSkus(f,List.of(f.sku,skuB));
        ConsumerOrderService.OrderView order=checkout(f,buyer,key("multi-sku-order"));
        f.payments.handleVerifiedNotification(payment(f,buyer,order));
        assertEquals("MULTI",state("SELECT fulfillment_mode FROM sales_order WHERE merchant_id=? AND id=?",
                f.m,order.orderId()));

        List<Long> tasks=jdbc.queryForList("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id,id
                """,Long.class,f.m,order.orderId());
        assertEquals(2,tasks.size(),"two different SKUs with disjoint stock must create two warehouse tasks");

        Map<Long,Long> expectedSkuByWarehouse=Map.of(f.a,f.sku,f.b,skuB);
        List<Long> itemIds=new ArrayList<>();
        for(long task:tasks) {
            long warehouse=id("SELECT warehouse_id FROM order_fulfillment WHERE merchant_id=? AND id=?",f.m,task);
            long sku=id("""
                    SELECT oi.sku_id
                    FROM order_fulfillment_item fi
                    JOIN sales_order_item oi
                      ON oi.merchant_id=fi.merchant_id AND oi.order_id=fi.order_id AND oi.id=fi.order_item_id
                    WHERE fi.merchant_id=? AND fi.fulfillment_id=?
                    """,f.m,task);
            assertEquals(expectedSkuByWarehouse.get(warehouse),sku,
                    "each fulfillment task must contain the SKU reserved from that warehouse");
            f.fulfillment.startPicking(f.m,task,f.actor);
            itemIds.add(id("SELECT order_item_id FROM order_fulfillment_item WHERE merchant_id=? AND fulfillment_id=?",
                    f.m,task));
        }

        List<Callable<Long>> createPackages=new ArrayList<>();
        for(int i=0;i<tasks.size();i++) {
            long task=tasks.get(i);
            long item=itemIds.get(i);
            String requestKey=key("multi-sku-package");
            createPackages.add(()->{
                f.fulfillment.createPackage(f.m,task,f.actor,
                        new AdminFulfillmentService.CreatePackageCommand(requestKey,
                                List.of(new AdminFulfillmentService.PackageItemCommand(item,1L)),null));
                return id("SELECT id FROM logistics_package WHERE merchant_id=? AND fulfillment_id=? AND request_key=?",
                        f.m,task,requestKey);
            });
        }
        List<Long> packageIds=run(createPackages);
        List<Callable<String>> packPackages=new ArrayList<>();
        for(int i=0;i<tasks.size();i++) {
            long task=tasks.get(i);
            long packageId=packageIds.get(i);
            packPackages.add(()->{
                f.fulfillment.packPackage(f.m,task,packageId,f.actor);
                return state("SELECT status FROM logistics_package WHERE merchant_id=? AND id=?",f.m,packageId);
            });
        }
        for(String status:run(packPackages))assertEquals("PACKED",status);
        for(int i=0;i<tasks.size();i++) {
            assertEquals("PACKED",state("SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                    f.m,tasks.get(i)));
        }

        assertEquals(0,id("SELECT SUM(on_hand_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,f.sku));
        assertEquals(0,id("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,f.sku));
        assertEquals(0,id("SELECT SUM(on_hand_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,skuB));
        assertEquals(0,id("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",f.m,skuB));
        txnCount(f,order.orderId(),"DEDUCT",2);
        integrity(f);
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

}

package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class AdminPurchaseService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate requestTx;
    private final AdminWarehouseService warehouse;
    private final OperationLogService logs;
    public AdminPurchaseService(JdbcTemplate jdbc,PlatformTransactionManager manager,AdminWarehouseService warehouse,OperationLogService logs){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.requestTx=new TransactionTemplate(manager);
        this.requestTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.warehouse=warehouse;this.logs=logs;
    }
    private static final String SUP="SELECT id,supplier_code,supplier_name,status,created_at,CASE WHEN contact_phone IS NULL OR contact_phone='' THEN NULL WHEN CHAR_LENGTH(contact_phone)<=4 THEN '****' ELSE CONCAT('****',RIGHT(contact_phone,4)) END AS masked_phone FROM supplier";
    private static final String ORD="""
        SELECT o.id,o.purchase_no,o.supplier_id,o.supplier_name_snapshot,o.warehouse_id,o.status,o.ordered_amount,o.remark,o.created_by,o.reviewed_by,o.review_note,o.close_note,o.created_at,
          COALESCE((SELECT SUM(i.received_qty*i.unit_cost) FROM purchase_item i WHERE i.merchant_id=o.merchant_id AND i.order_id=o.id),0) AS received_amount,
          COALESCE((SELECT SUM(i.returned_qty*i.unit_cost) FROM purchase_item i WHERE i.merchant_id=o.merchant_id AND i.order_id=o.id),0) AS returned_amount
        FROM purchase_order o
        """;
    private static final String MOV="SELECT id,order_id,item_id,movement_type,quantity,reason,status,created_by,reviewed_by,review_note,created_at FROM purchase_movement";
    public Page<Supplier> suppliers(long m,String keyword,Integer status,int page,int size){
        paging(page,size);if(length(keyword)>128||status!=null&&status!=0&&status!=1)bad("SUPPLIER_QUERY","筛选参数无效");
        List<Object>a=new ArrayList<>();a.add(m);String q=" WHERE merchant_id=?";
        if(keyword!=null&&!keyword.isBlank()){q+=" AND (LOCATE(?,supplier_name)>0 OR LOCATE(?,supplier_code)>0)";a.add(keyword.trim());a.add(keyword.trim());}
        if(status!=null){q+=" AND status=?";a.add(status);}
        long total=count("SELECT COUNT(*) FROM supplier"+q,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(SUP+q+" ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->supplier(r),a.toArray()),total);
    }
    public Supplier saveSupplier(long m,Long id,long actor,SupplierCommand c){
        if(c==null||c.code()==null||!c.code().matches("[A-Za-z0-9_-]{1,48}")||c.name()==null||c.name().isBlank()||length(c.name())>128
            ||length(c.contactName())>64||length(c.phone())>32||length(c.address())>255||length(c.remark())>500
            ||c.status()==null||c.status()!=0&&c.status()!=1)bad("SUPPLIER_INVALID","供应商参数无效");
        return tx.execute(s->{
            merchant(m);
            if(id!=null)requireSupplier(m,id);
            if(count("SELECT COUNT(*) FROM supplier WHERE merchant_id=? AND supplier_code=? AND (? IS NULL OR id<>?)",Arrays.asList(m,c.code(),id,id))>0)bad("SUPPLIER_CODE_EXISTS","供应商编码已存在");
            long key;
            try{
                if(id==null){
                    jdbc.update("INSERT INTO supplier(merchant_id,supplier_code,supplier_name,contact_name,contact_phone,address,remark,status) VALUES(?,?,?,?,?,?,?,?)",m,c.code(),c.name().trim(),clean(c.contactName()),clean(c.phone()),clean(c.address()),clean(c.remark()),c.status());key=lastId();
                }else{
                    jdbc.update("UPDATE supplier SET supplier_code=?,supplier_name=?,contact_name=?,contact_phone=?,address=?,remark=?,status=? WHERE merchant_id=? AND id=?",c.code(),c.name().trim(),clean(c.contactName()),clean(c.phone()),clean(c.address()),clean(c.remark()),c.status(),m,id);key=id;
                }
            }catch(DuplicateKeyException duplicateKey){
                throw BusinessException.conflict("SUPPLIER_CODE_EXISTS","供应商编码已存在");
            }
            log(m,actor,"SUPPLIER_SAVE","SUPPLIER",key);
            return requireSupplier(m,key);
        });
    }
    public Contact contact(long m,long id,long actor){
        return tx.execute(s->{
            Contact c=jdbc.query("SELECT contact_name,contact_phone,address,remark FROM supplier WHERE merchant_id=? AND id=?",r->r.next()?new Contact(r.getString(1),r.getString(2),r.getString(3),r.getString(4)):null,m,id);
            if(c==null)missing();log(m,actor,"SUPPLIER_CONTACT","SUPPLIER",id);return c;
        });
    }
    public Page<Order> list(long m,String status,Long supplier,Long wh,String no,int page,int size){
        paging(page,size);List<Object>a=new ArrayList<>();a.add(m);String q=" WHERE o.merchant_id=?";
        if(no!=null&&!no.isBlank()){if(!no.trim().matches("[A-Za-z0-9]{1,32}"))bad("PURCHASE_QUERY","采购单号无效");q+=" AND o.purchase_no=?";a.add(no.trim());}
        if(status!=null&&!status.isBlank()){if(!Set.of("PENDING","APPROVED","REJECTED","CLOSED").contains(status))bad("PURCHASE_QUERY","采购状态无效");q+=" AND o.status=?";a.add(status);}
        if(supplier!=null){q+=" AND o.supplier_id=?";a.add(supplier);}
        if(wh!=null){q+=" AND o.warehouse_id=?";a.add(wh);}
        long total=count("SELECT COUNT(*) FROM purchase_order o"+q,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query(ORD+q+" ORDER BY o.id DESC LIMIT ? OFFSET ?",(r,n)->order(r),a.toArray()),total);
    }
    public Detail detail(long m,long id){return tx.execute(s->new Detail(requireOrder(m,id),items(m,id),movements(m,id,1,20).items()));}
    public Page<Movement> movements(long m,long id,int page,int size){
        paging(page,size);requireOrder(m,id);
        long total=count("SELECT COUNT(*) FROM purchase_movement WHERE merchant_id=? AND order_id=?",List.of(m,id));
        return new Page<>(jdbc.query(MOV+" WHERE merchant_id=? AND order_id=? ORDER BY CASE WHEN status='PENDING' THEN 0 ELSE 1 END,id DESC LIMIT ? OFFSET ?",(r,n)->movement(r),m,id,size,(long)(page-1)*size),total);
    }
    public Order create(long m,long actor,Create c){
        if(c==null||c.supplierId()==null||c.warehouseId()==null||!validKey(c.requestKey())||length(c.remark())>500||c.items()==null||c.items().isEmpty()||c.items().size()>100)bad("PURCHASE_INVALID","采购单参数无效");
        TreeMap<Long,Line> lines=new TreeMap<>();BigDecimal total=BigDecimal.ZERO;
        for(Line l:c.items()){
            if(l==null||l.skuId()==null||l.skuId()<=0||l.quantity()==null||l.quantity()<1||l.quantity()>1000000||l.unitCost()==null||l.unitCost().scale()>2||l.unitCost().signum()<=0||l.unitCost().compareTo(new BigDecimal("9999999999.99"))>0||lines.putIfAbsent(l.skuId(),l)!=null)bad("PURCHASE_LINE_INVALID","采购明细或价格无效，SKU不可重复");
            total=total.add(l.unitCost().multiply(BigDecimal.valueOf(l.quantity())));
        }
        if(total.compareTo(new BigDecimal("99999999999999.99"))>0)bad("PURCHASE_AMOUNT","采购金额超过上限");
        BigDecimal amount=total;
        return requestTx.execute(s->{
            merchant(m);
            Long existing=jdbc.query("SELECT id FROM purchase_order WHERE merchant_id=? AND request_key=?",r->r.next()?r.getLong(1):null,m,c.requestKey());
            if(existing!=null)return existingPurchaseRequest(m,actor,c,lines,existing);
            Supplier supplier=lockSupplier(m,c.supplierId());if(supplier.status()!=1)bad("SUPPLIER_DISABLED","供应商已停用");
            activeWarehouse(m,c.warehouseId());
            Map<Long,Sku> skus=new HashMap<>();
            for(Long sku:lines.keySet()){
                Sku v=jdbc.query("""
                    SELECT s.sku_code,p.product_name FROM product_sku s JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                    WHERE s.merchant_id=? AND s.id=? AND s.deleted=0 AND p.deleted=0
                    """,r->r.next()?new Sku(r.getString(1),r.getString(2)):null,m,sku);
                if(v==null)bad("PURCHASE_SKU","SKU不存在或商品已删除");skus.put(sku,v);
            }
            String no="PO"+UUID.randomUUID().toString().replace("-","").substring(0,30);
            try{
                jdbc.update("INSERT INTO purchase_order(merchant_id,request_key,purchase_no,supplier_id,supplier_name_snapshot,warehouse_id,ordered_amount,remark,created_by) VALUES(?,?,?,?,?,?,?,?,?)",m,c.requestKey(),no,c.supplierId(),supplier.name(),c.warehouseId(),amount,clean(c.remark()),actor);
            }catch(DuplicateKeyException duplicateKey){
                Long raced=jdbc.query("SELECT id FROM purchase_order WHERE merchant_id=? AND request_key=? FOR UPDATE",
                        r->r.next()?r.getLong(1):null,m,c.requestKey());
                if(raced==null)throw duplicateKey;
                return existingPurchaseRequest(m,actor,c,lines,raced);
            }
            long id=lastId();
            for(Line l:lines.values()){
                Sku v=skus.get(l.skuId());
                jdbc.update("INSERT INTO purchase_item(merchant_id,order_id,sku_id,sku_code_snapshot,product_name_snapshot,quantity,unit_cost) VALUES(?,?,?,?,?,?,?)",m,id,l.skuId(),v.code(),v.name(),l.quantity(),l.unitCost());
            }
            log(m,actor,"ORDER_SUBMIT","PURCHASE_ORDER",id);return requireOrder(m,id);
        });
    }
    private Order existingPurchaseRequest(long m,long actor,Create c,TreeMap<Long,Line> lines,long existingId){
        // The initial request-key lookup is deliberately non-locking to avoid gap locks.
        // Once a row exists, lock that exact order before reading its current state and items.
        lockOrder(m,existingId);
        Order o=requireOrder(m,existingId);List<Item> previous=items(m,existingId);
        if(o.createdBy()!=actor||o.supplierId()!=c.supplierId()||o.warehouseId()!=c.warehouseId()
                ||!Objects.equals(o.remark(),clean(c.remark()))||previous.size()!=lines.size())
            bad("PURCHASE_REQUEST_CONFLICT","请求编号已使用");
        for(Item i:previous){
            Line line=lines.get(i.skuId());
            if(line==null||i.quantity()!=line.quantity()||i.unitCost().compareTo(line.unitCost())!=0)
                bad("PURCHASE_REQUEST_CONFLICT","请求编号已使用");
        }
        return o;
    }
    public Order reviewOrder(long m,long id,long actor,boolean approve,String note){
        String n=note(note);
        return tx.execute(s->{
            merchant(m);lockOrder(m,id);Order o=requireOrder(m,id);
            if(o.createdBy()==actor)bad("PURCHASE_SELF_REVIEW","提交人与复核人不能相同");
            String result=approve?"APPROVED":"REJECTED";
            if(!"PENDING".equals(o.status())){
                if(result.equals(o.status())&&Objects.equals(o.reviewedBy(),actor)&&n.equals(o.reviewNote()))return o;
                bad("PURCHASE_STATE","采购单已处理");
            }
            if(approve){activeWarehouse(m,o.warehouseId());if(lockSupplier(m,o.supplierId()).status()!=1)bad("SUPPLIER_DISABLED","供应商已停用");}
            jdbc.update("UPDATE purchase_order SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND id=?",result,actor,n,m,id);
            log(m,actor,approve?"ORDER_APPROVE":"ORDER_REJECT","PURCHASE_ORDER",id);return requireOrder(m,id);
        });
    }
    public Order close(long m,long id,long actor,String note){
        String n=note(note);
        return tx.execute(s->{
            merchant(m);lockOrder(m,id);Order o=requireOrder(m,id);
            if("CLOSED".equals(o.status()))return o;
            if(!"APPROVED".equals(o.status()))bad("PURCHASE_STATE","仅已审批采购单允许关闭");
            if(count("SELECT COUNT(*) FROM purchase_movement WHERE merchant_id=? AND order_id=? AND status='PENDING'",List.of(m,id))>0)bad("PURCHASE_PENDING","存在待复核收退货单");
            jdbc.update("UPDATE purchase_order SET status='CLOSED',closed_by=?,close_note=?,closed_at=NOW(3) WHERE merchant_id=? AND id=?",actor,n,m,id);
            log(m,actor,"ORDER_CLOSE","PURCHASE_ORDER",id);return requireOrder(m,id);
        });
    }
    public Movement submitMove(long m,long id,long actor,MoveCommand c){
        if(c==null||!validKey(c.requestKey())||c.itemId()==null||c.quantity()==null||c.quantity()<=0||c.quantity()>1000000||c.type()==null||!Set.of("RECEIVE","RETURN").contains(c.type()))bad("PURCHASE_MOVE_INVALID","收退货参数无效");
        String reason=note(c.reason());
        return tx.execute(s->{
            merchant(m);lockOrder(m,id);Order o=requireOrder(m,id);
            Movement existing=jdbc.query(MOV+" WHERE merchant_id=? AND request_key=?",r->r.next()?movement(r):null,m,c.requestKey());
            if(existing!=null){if(existing.orderId()==id&&existing.itemId()==c.itemId()&&existing.createdBy()==actor&&existing.type().equals(c.type())&&existing.quantity()==c.quantity()&&existing.reason().equals(reason))return existing;bad("PURCHASE_REQUEST_CONFLICT","请求编号已使用");}
            allowed(o,c.type());activeWarehouse(m,o.warehouseId());Item i=lockItem(m,id,c.itemId());capacity(i,c.type(),c.quantity());
            try{
                jdbc.update("INSERT INTO purchase_movement(merchant_id,order_id,item_id,request_key,movement_type,quantity,reason,created_by) VALUES(?,?,?,?,?,?,?,?)",m,id,c.itemId(),c.requestKey(),c.type(),c.quantity(),reason,actor);
            }catch(DuplicateKeyException duplicateKey){
                Movement raced=jdbc.query(MOV+" WHERE merchant_id=? AND request_key=? FOR SHARE",
                        r->r.next()?movement(r):null,m,c.requestKey());
                if(raced==null)throw duplicateKey;
                if(raced.orderId()==id&&raced.itemId()==c.itemId()&&raced.createdBy()==actor
                        &&raced.type().equals(c.type())&&raced.quantity()==c.quantity()&&raced.reason().equals(reason))
                    return raced;
                bad("PURCHASE_REQUEST_CONFLICT","请求编号已使用");
            }
            long key=lastId();log(m,actor,"MOVE_SUBMIT","PURCHASE_MOVEMENT",key);return requireMove(m,id,key,false);
        });
    }
    public Movement reviewMove(long m,long id,long key,long actor,boolean approve,String note){
        String n=note(note);
        return tx.execute(s->{
            merchant(m);lockOrder(m,id);Order o=requireOrder(m,id);Movement move=requireMove(m,id,key,true);
            if(move.createdBy()==actor)bad("PURCHASE_SELF_REVIEW","提交人与复核人不能相同");
            String result=approve?"APPROVED":"REJECTED";
            if(!"PENDING".equals(move.status())){if(result.equals(move.status())&&Objects.equals(move.reviewedBy(),actor)&&n.equals(move.reviewNote()))return move;bad("PURCHASE_STATE","收退货单已处理");}
            if(approve){
                allowed(o,move.type());activeWarehouse(m,o.warehouseId());Item i=lockItem(m,id,move.itemId());capacity(i,move.type(),move.quantity());
                boolean receiving="RECEIVE".equals(move.type());
                warehouse.applyPurchaseMovement(m,o.warehouseId(),i.skuId(),receiving?move.quantity():-move.quantity(),move.id(),actor);
                jdbc.update(receiving?"UPDATE purchase_item SET received_qty=received_qty+? WHERE merchant_id=? AND order_id=? AND id=?":"UPDATE purchase_item SET returned_qty=returned_qty+? WHERE merchant_id=? AND order_id=? AND id=?",move.quantity(),m,id,i.id());
            }
            jdbc.update("UPDATE purchase_movement SET status=?,reviewed_by=?,review_note=?,reviewed_at=NOW(3) WHERE merchant_id=? AND order_id=? AND id=?",result,actor,n,m,id,key);
            log(m,actor,approve?"MOVE_APPROVE":"MOVE_REJECT","PURCHASE_MOVEMENT",key);return requireMove(m,id,key,false);
        });
    }
    // History is derived from immutable approved purchase lines, not the current selling price.
    public Page<History> history(long m,long supplier,Long sku,int page,int size){
        paging(page,size);requireSupplier(m,supplier);List<Object>a=new ArrayList<>(List.of(m,supplier));
        String q=" FROM purchase_item i JOIN purchase_order o ON o.merchant_id=i.merchant_id AND o.id=i.order_id WHERE i.merchant_id=? AND o.supplier_id=? AND o.status IN ('APPROVED','CLOSED')";
        if(sku!=null){q+=" AND i.sku_id=?";a.add(sku);}
        long total=count("SELECT COUNT(*)"+q,a);a.add(size);a.add((long)(page-1)*size);
        return new Page<>(jdbc.query("SELECT o.purchase_no,i.sku_id,i.sku_code_snapshot,i.product_name_snapshot,i.unit_cost,i.quantity,i.received_qty,i.returned_qty,o.created_at"+q+" ORDER BY o.id DESC,i.id DESC LIMIT ? OFFSET ?",(r,n)->new History(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getBigDecimal(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getObject(9,LocalDateTime.class)),a.toArray()),total);
    }
    private void allowed(Order o,String type){if(!"APPROVED".equals(o.status())&&!("CLOSED".equals(o.status())&&"RETURN".equals(type)))bad("PURCHASE_STATE","采购单状态不允许收退货");}
    private void capacity(Item i,String type,long qty){long max="RECEIVE".equals(type)?i.quantity()-i.receivedQty():i.receivedQty()-i.returnedQty();if(qty>max)bad("PURCHASE_CAPACITY","超过未到货或可退数量");}
    private void merchant(long m){if(jdbc.query("SELECT id FROM sys_merchant WHERE id=? AND status=1 FOR SHARE",r->r.next()?r.getLong(1):null,m)==null)missing();}
    private void activeWarehouse(long m,long wh){if(!Objects.equals(warehouseStatus(m,wh),1))bad("PURCHASE_WAREHOUSE","仓库不存在或已停用");}
    private Integer warehouseStatus(long m,long wh){var row=WarehouseStockLocks.warehouseShared(jdbc,m,wh);return row==null?null:row.status();}
    private void lockOrder(long m,long id){if(jdbc.query("SELECT id FROM purchase_order WHERE merchant_id=? AND id=? FOR UPDATE",r->r.next()?r.getLong(1):null,m,id)==null)missing();}
    private Supplier lockSupplier(long m,long id){
        Supplier v=jdbc.query(SUP+" WHERE merchant_id=? AND id=? FOR SHARE",r->r.next()?supplier(r):null,m,id);
        if(v==null)missing();return v;
    }
    private Supplier requireSupplier(long m,long id){Supplier v=jdbc.query(SUP+" WHERE merchant_id=? AND id=?",r->r.next()?supplier(r):null,m,id);if(v==null)missing();return v;}
    private Order requireOrder(long m,long id){Order v=jdbc.query(ORD+" WHERE o.merchant_id=? AND o.id=?",r->r.next()?order(r):null,m,id);if(v==null)missing();return v;}
    private List<Item> items(long m,long id){return jdbc.query("SELECT id,sku_id,sku_code_snapshot,product_name_snapshot,quantity,unit_cost,received_qty,returned_qty FROM purchase_item WHERE merchant_id=? AND order_id=? ORDER BY id",(r,n)->item(r),m,id);}
    private Item lockItem(long m,long id,long item){Item i=jdbc.query("SELECT id,sku_id,sku_code_snapshot,product_name_snapshot,quantity,unit_cost,received_qty,returned_qty FROM purchase_item WHERE merchant_id=? AND order_id=? AND id=? FOR UPDATE",r->r.next()?item(r):null,m,id,item);if(i==null)missing();return i;}
    private Movement requireMove(long m,long id,long key,boolean lock){Movement v=jdbc.query(MOV+" WHERE merchant_id=? AND order_id=? AND id=?"+(lock?" FOR UPDATE":""),r->r.next()?movement(r):null,m,id,key);if(v==null)missing();return v;}
    private long lastId(){return Objects.requireNonNull(jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class));}
    private long count(String sql,List<?> a){return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,a.toArray()));}
    private void log(long m,long actor,String action,String entity,long id){logs.record(m,actor,"PURCHASE",action,entity,id,"采购管理操作",null,null);}
    private int length(String s){return s==null?0:s.length();}
    private String clean(String s){return s==null||s.isBlank()?null:s.trim();}
    private boolean validKey(String s){return s!=null&&s.matches("[A-Za-z0-9_-]{16,64}");}
    private String note(String s){if(s==null||s.isBlank()||s.length()>255)bad("PURCHASE_NOTE","请输入1至255字说明");return s.trim();}
    private void paging(int p,int s){if(p<1||p>100000||s<1||s>100)bad("PURCHASE_PAGE","分页无效");}
    private void bad(String code,String message){throw BusinessException.conflict(code,message);}
    private void missing(){throw BusinessException.notFound("PURCHASE_NOT_FOUND","采购记录不存在");}
    private Supplier supplier(java.sql.ResultSet r)throws java.sql.SQLException{return new Supplier(r.getLong(1),r.getString(2),r.getString(3),r.getInt(4),r.getObject(5,LocalDateTime.class),r.getString(6));}
    private Order order(java.sql.ResultSet r)throws java.sql.SQLException{
        BigDecimal received=r.getBigDecimal("received_amount"),returned=r.getBigDecimal("returned_amount");
        return new Order(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5),r.getString(6),r.getBigDecimal(7),r.getString(8),r.getLong(9),r.getObject(10,Long.class),r.getString(11),r.getString(12),r.getObject(13,LocalDateTime.class),received,returned,received.subtract(returned));
    }
    private Item item(java.sql.ResultSet r)throws java.sql.SQLException{return new Item(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getLong(5),r.getBigDecimal(6),r.getLong(7),r.getLong(8));}
    private Movement movement(java.sql.ResultSet r)throws java.sql.SQLException{return new Movement(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getLong(5),r.getString(6),r.getString(7),r.getLong(8),r.getObject(9,Long.class),r.getString(10),r.getObject(11,LocalDateTime.class));}
    private record Sku(String code,String name){}
    public record Supplier(long id,String code,String name,int status,LocalDateTime createdAt,String maskedPhone){}
    public record SupplierCommand(String code,String name,String contactName,String phone,String address,String remark,Integer status){}
    public record Contact(String contactName,String phone,String address,String remark){}
    public record Line(Long skuId,Long quantity,BigDecimal unitCost){}
    public record Create(String requestKey,Long supplierId,Long warehouseId,String remark,List<Line> items){}
    public record Order(long id,String purchaseNo,long supplierId,String supplierName,long warehouseId,String status,BigDecimal orderedAmount,String remark,long createdBy,Long reviewedBy,String reviewNote,String closeNote,LocalDateTime createdAt,BigDecimal receivedAmount,BigDecimal returnedAmount,BigDecimal netReceivedAmount){}
    public record Item(long id,long skuId,String skuCode,String productName,long quantity,BigDecimal unitCost,long receivedQty,long returnedQty){}
    public record MoveCommand(String requestKey,Long itemId,String type,Long quantity,String reason){}
    public record Movement(long id,long orderId,long itemId,String type,long quantity,String reason,String status,long createdBy,Long reviewedBy,String reviewNote,LocalDateTime createdAt){}
    public record Detail(Order order,List<Item> items,List<Movement> movements){}
    public record History(String purchaseNo,long skuId,String skuCode,String productName,BigDecimal unitCost,long quantity,long receivedQty,long returnedQty,LocalDateTime createdAt){}
    public record Page<T>(List<T> items,long total){}
}

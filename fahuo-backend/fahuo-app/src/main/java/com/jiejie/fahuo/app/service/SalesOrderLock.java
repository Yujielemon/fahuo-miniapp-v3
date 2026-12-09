package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Canonical first business write lock for an existing sales order.
 * A shared merchant parent fence precedes it to avoid FK/configuration lock inversion.
 * The merchant/order-number unique index must be acquired before fulfillment,
 * payment, refund, or inventory locks. Order number and ID are immutable.
 * Projections are internal SQL constants, never request parameters.
 */
final class SalesOrderLock {
    private SalesOrderLock() {}

    private static final String FROM = " FROM sales_order FORCE INDEX (uk_sales_order_merchant_no)"
            + " WHERE merchant_id=? AND order_no=?";

    static Long idByNumber(JdbcTemplate jdbc,long merchantId,String orderNo) {
        return byNumber(jdbc,merchantId,orderNo,"id",r->r.next()?r.getLong(1):null);
    }

    static <T> T byNumber(JdbcTemplate jdbc,long merchantId,String orderNo,String columns,
                          ResultSetExtractor<T> reader) {
        requireTransaction();
        WarehouseStockLocks.merchantShared(jdbc,merchantId);
        return jdbc.query("SELECT "+columns+FROM+" FOR UPDATE",reader,merchantId,orderNo);
    }

    static <T> T byCustomerNumber(JdbcTemplate jdbc,long merchantId,long customerId,String orderNo,
                                  String columns,ResultSetExtractor<T> reader) {
        requireTransaction();
        WarehouseStockLocks.merchantShared(jdbc,merchantId);
        return jdbc.query("SELECT "+columns+FROM+" AND customer_id=? FOR UPDATE",
                reader,merchantId,orderNo,customerId);
    }

    static <T> T byId(JdbcTemplate jdbc,long merchantId,long orderId,String columns,
                      ResultSetExtractor<T> reader) {
        requireTransaction();
        WarehouseStockLocks.merchantShared(jdbc,merchantId);
        // Only resolve immutable identity without locking an alternate index.
        String orderNo=jdbc.query("SELECT order_no FROM sales_order WHERE merchant_id=? AND id=?",
                r->r.next()?r.getString(1):null,merchantId,orderId);
        if(orderNo==null)return null;
        return jdbc.query("SELECT "+columns+FROM+" AND id=? FOR UPDATE",
                reader,merchantId,orderNo,orderId);
    }

    static <T> T byNumberSkipLocked(JdbcTemplate jdbc,long merchantId,String orderNo,String columns,
                                    ResultSetExtractor<T> reader) {
        requireTransaction();
        WarehouseStockLocks.merchantShared(jdbc,merchantId);
        return jdbc.query("SELECT "+columns+FROM+" FOR UPDATE SKIP LOCKED",reader,merchantId,orderNo);
    }

    private static void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("订单行锁必须在业务事务内获取");
    }
}

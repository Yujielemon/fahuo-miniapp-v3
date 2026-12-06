package com.jiejie.fahuo.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ConsumerOrderExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(ConsumerOrderExpiryJob.class);

    private final ConsumerPaymentService payments;

    public ConsumerOrderExpiryJob(ConsumerPaymentService payments) {
        this.payments = payments;
    }

    @Scheduled(fixedDelayString = "${fahuo.order.expiry-scan-ms:30000}")
    public void reconcileAndCloseOrders() {
        int paid = payments.reconcilePendingPayments();
        int closed = payments.closeExpiredOrders();
        if (paid > 0 || closed > 0) {
            log.info("Payment reconciliation completed: {} orders marked paid, {} expired orders closed",
                    paid, closed);
        }
    }
}

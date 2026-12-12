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
        // V46: re-verify PAYMENT_REVIEW orders whose payment is already
        // recorded as SUCCESS, repairing their reservations where possible.
        // This does not change the pending-payment reconciliation, the
        // 15-minute expiry rule, or the CLOSED-is-terminal rule.
        int reviewed = payments.resolvePaymentReviews();
        // P0-3: compensate paid MULTI orders whose warehouse fulfillment
        // tasks are missing or inconsistent; every candidate, success, skip
        // and failure is logged with the order number inside the sweep.
        int tasksRepaired = payments.repairMissingFulfillmentTasks();
        if (paid > 0 || closed > 0 || reviewed > 0 || tasksRepaired > 0) {
            log.info("Payment reconciliation completed: {} orders marked paid, {} expired orders closed, {} payment-review orders resolved, {} fulfillment-task orders repaired",
                    paid, closed, reviewed, tasksRepaired);
        }
    }
}

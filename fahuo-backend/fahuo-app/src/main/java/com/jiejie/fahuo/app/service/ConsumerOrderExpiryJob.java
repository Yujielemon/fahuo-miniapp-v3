package com.jiejie.fahuo.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ConsumerOrderExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(ConsumerOrderExpiryJob.class);

    private final ConsumerOrderService orders;

    public ConsumerOrderExpiryJob(ConsumerOrderService orders) {
        this.orders = orders;
    }

    @Scheduled(fixedDelayString = "${fahuo.order.expiry-scan-ms:30000}")
    public void closeExpiredOrders() {
        int closed = orders.closeExpiredOrders();
        if (closed > 0) {
            log.info("Closed {} expired unpaid consumer orders and released their stock reservations", closed);
        }
    }
}

package com.acme.billing;

public class BillingClient {
    private final BillingGateway gateway;

    public BillingClient(BillingGateway gateway) {
        this.gateway = gateway;
    }

    public Receipt charge(String customerId, Money amount, String idempotencyKey) {
        if (amount.cents() <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        return gateway.send(new ChargeRequest(customerId, amount, idempotencyKey));
    }

    public Receipt refund(String receiptId) {
        return gateway.refund(receiptId);
    }
}

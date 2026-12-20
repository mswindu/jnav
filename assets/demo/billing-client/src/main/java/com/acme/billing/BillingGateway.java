package com.acme.billing;

public interface BillingGateway {
    Receipt send(ChargeRequest request);

    Receipt refund(String receiptId);
}

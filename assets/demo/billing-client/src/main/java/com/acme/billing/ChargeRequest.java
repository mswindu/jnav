package com.acme.billing;

public record ChargeRequest(String customerId, Money amount, String idempotencyKey) {}

package com.acme.billing;

public record Money(long cents, String currency) {
    public static Money euros(long euros) {
        return new Money(euros * 100, "EUR");
    }
}

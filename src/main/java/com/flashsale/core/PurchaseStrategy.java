package com.flashsale.core;


public interface PurchaseStrategy {
    PurchaseResult purchase(String requestId);
    String name();
}

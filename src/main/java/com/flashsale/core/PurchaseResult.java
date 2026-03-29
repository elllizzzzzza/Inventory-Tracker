package com.flashsale.core;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;


@Getter
@Builder
@ToString
public class PurchaseResult {

    public enum Status {
        SUCCESS,
        OUT_OF_STOCK,
        DUPLICATE,
        LOCK_TIMEOUT,
        INTERNAL_ERROR
    }

    private final Status  status;
    private final Long    remainingStock;
    private final String  orderId;
    private final String  strategyUsed;
    private final double  latencyMs;
    private final String  message;

    public boolean isSuccess() {
        return status == Status.SUCCESS;
    }
}

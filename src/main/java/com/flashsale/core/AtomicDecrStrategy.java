package com.flashsale.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

// Strategy 1 - Atomic DECR via Lua Script

@Slf4j
@Component("atomicDecrStrategy")
public class AtomicDecrStrategy implements PurchaseStrategy {

    private static final String STRATEGY_NAME = "atomic_decr";

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> decrScript;

    public AtomicDecrStrategy(StringRedisTemplate redis) {
        this.redis = redis;
        this.decrScript = new DefaultRedisScript<>();
        this.decrScript.setScriptText(RedisKeys.LUA_ATOMIC_DECR);
        this.decrScript.setResultType(Long.class);
    }

    @Override
    public PurchaseResult purchase(String requestId) {
        long startNs = System.nanoTime();
        Long newStock;
        try {
            newStock = redis.execute(
                    decrScript,
                    List.of(RedisKeys.INVENTORY, RedisKeys.SOLD_ORDERS),  // KEYS[1], KEYS[2]
                    requestId                                               // ARGV[1]
            );
        } catch (Exception e) {
            log.error("[atomic_decr] Redis error for request {}: {}", requestId, e.getMessage());
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.INTERNAL_ERROR)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Redis error: " + e.getMessage())
                    .build();
        }

        if (newStock == null || newStock == -2L) {
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.INTERNAL_ERROR)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Inventory key not initialised — call /admin/initialise first")
                    .build();
        }

        if (newStock == -3L) {
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.DUPLICATE)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Request " + requestId + " already fulfilled")
                    .build();
        }

        if (newStock == -1L) {
            redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_OOS, 1);
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.OUT_OF_STOCK)
                    .remainingStock(0L)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Flash sale sold out")
                    .build();
        }

        String orderId = UUID.randomUUID().toString();
        redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_SOLD, 1);

        log.info("[atomic_decr] SOLD order={} remaining={}", orderId, newStock);

        return PurchaseResult.builder()
                .status(PurchaseResult.Status.SUCCESS)
                .remainingStock(newStock)
                .orderId(orderId)
                .strategyUsed(STRATEGY_NAME)
                .latencyMs(elapsedMs(startNs))
                .message("Purchase successful")
                .build();
    }

    @Override
    public String name() { return STRATEGY_NAME; }

    private double elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000.0;
    }
}

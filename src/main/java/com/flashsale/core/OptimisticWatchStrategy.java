package com.flashsale.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

// Strategy 3 - Optimistic Locking with Redis WATCH / MULTI / EXEC

@Slf4j
@Component("optimisticWatchStrategy")
public class OptimisticWatchStrategy implements PurchaseStrategy {

    private static final String STRATEGY_NAME = "optimistic_watch";
    private static final int MAX_RETRIES = 500;
    private static final long BASE_BACKOFF_MS = 1;

    private final StringRedisTemplate redis;

    public OptimisticWatchStrategy(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    @SuppressWarnings("unchecked")
    public PurchaseResult purchase(String requestId) {
        long startNs = System.nanoTime();
        Boolean alreadyProcessed = redis.opsForSet()
                .isMember(RedisKeys.SOLD_ORDERS, requestId);
        if (Boolean.TRUE.equals(alreadyProcessed)) {
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.DUPLICATE)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Request " + requestId + " already fulfilled")
                    .build();
        }

        final boolean[] outOfStockSignal = {false};

        for (int attempt = 0; attempt < MAX_RETRIES; attempt++) {

            final int currentAttempt = attempt;
            outOfStockSignal[0] = false;

            List<Object> txResult = redis.execute(new SessionCallback<>() {
                @Override
                public List<Object> execute(RedisOperations ops) throws DataAccessException {
                    ops.watch(RedisKeys.INVENTORY);

                    String raw = (String) ops.opsForValue().get(RedisKeys.INVENTORY);
                    long stock = (raw == null) ? 0L : Long.parseLong(raw);

                    if (stock <= 0) {
                        outOfStockSignal[0] = true;
                        ops.unwatch();
                        return null;
                    }

                    ops.multi();
                    ops.opsForValue().decrement(RedisKeys.INVENTORY);
                    ops.opsForSet().add(RedisKeys.SOLD_ORDERS, requestId);
                    ops.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_SOLD, 1);
                    return ops.exec();
                }
            });

            if (outOfStockSignal[0]) {
                redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_OOS, 1);
                return PurchaseResult.builder()
                        .status(PurchaseResult.Status.OUT_OF_STOCK)
                        .remainingStock(0L)
                        .strategyUsed(STRATEGY_NAME)
                        .latencyMs(elapsedMs(startNs))
                        .message("Flash sale sold out")
                        .build();
            }

            if (txResult != null && !txResult.isEmpty()) {
                String orderId = UUID.randomUUID().toString();
                log.info("[optimistic] SOLD order={} attempt={}", orderId, currentAttempt + 1);

                return PurchaseResult.builder()
                        .status(PurchaseResult.Status.SUCCESS)
                        .remainingStock(extractNewStock(txResult))
                        .orderId(orderId)
                        .strategyUsed(STRATEGY_NAME)
                        .latencyMs(elapsedMs(startNs))
                        .message("Purchase successful")
                        .build();
            }

            log.debug("[optimistic] WATCH conflict on attempt {} for request {}", attempt + 1, requestId);
            if (attempt < MAX_RETRIES - 1) {
                try {
                    Thread.sleep(Math.min(BASE_BACKOFF_MS * (1L << Math.min(attempt, 4)), 5));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_TIMEOUT, 1);
        return PurchaseResult.builder()
                .status(PurchaseResult.Status.LOCK_TIMEOUT)
                .strategyUsed(STRATEGY_NAME)
                .latencyMs(elapsedMs(startNs))
                .message("Optimistic retry limit (" + MAX_RETRIES + ") exceeded")
                .build();
    }

    private long extractNewStock(List<Object> txResult) {
        if (txResult.isEmpty()) return 0L;
        Object first = txResult.get(0);
        return (first instanceof Long l) ? l : 0L;
    }

    @Override
    public String name() { return STRATEGY_NAME; }

    private double elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000.0;
    }
}

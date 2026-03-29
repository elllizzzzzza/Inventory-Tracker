package com.flashsale.core;

import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

// Strategy 2 - Distributed Lock using Redisson's RLock

@Slf4j
@Component("distributedLockStrategy")
public class DistributedLockStrategy implements PurchaseStrategy {

    private static final String STRATEGY_NAME = "distributed_lock";

    private final StringRedisTemplate redis;
    private final RedissonClient       redisson;
    private static final long WAIT_MS  = 30_000;
    private static final long LEASE_MS = 10_000;

    public DistributedLockStrategy(StringRedisTemplate redis, RedissonClient redisson) {
        this.redis     = redis;
        this.redisson  = redisson;
    }

    @Override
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

        RLock lock = redisson.getLock(RedisKeys.LOCK);
        boolean lockAcquired;
        try {
            lockAcquired = lock.tryLock(WAIT_MS, LEASE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.INTERNAL_ERROR)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Interrupted while waiting for lock")
                    .build();
        }

        if (!lockAcquired) {
            redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_TIMEOUT, 1);
            log.warn("[dist_lock] Lock timeout for request {}", requestId);
            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.LOCK_TIMEOUT)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Could not acquire distributed lock within " + WAIT_MS + " ms")
                    .build();
        }

        try {
            String rawStock = redis.opsForValue().get(RedisKeys.INVENTORY);
            if (rawStock == null) {
                return PurchaseResult.builder()
                        .status(PurchaseResult.Status.INTERNAL_ERROR)
                        .strategyUsed(STRATEGY_NAME)
                        .latencyMs(elapsedMs(startNs))
                        .message("Inventory key not initialised")
                        .build();
            }

            long stock = Long.parseLong(rawStock);

            if (stock <= 0) {
                redis.opsForHash().increment(RedisKeys.STATS, RedisKeys.STAT_OOS, 1);
                return PurchaseResult.builder()
                        .status(PurchaseResult.Status.OUT_OF_STOCK)
                        .remainingStock(0L)
                        .strategyUsed(STRATEGY_NAME)
                        .latencyMs(elapsedMs(startNs))
                        .message("Flash sale sold out")
                        .build();
            }

            long newStock = stock - 1;
            String orderId = UUID.randomUUID().toString();

            redis.executePipelined((RedisCallback<?>) connection -> {
                connection.stringCommands().set(
                        RedisKeys.INVENTORY.getBytes(),
                        String.valueOf(newStock).getBytes());
                connection.setCommands().sAdd(
                        RedisKeys.SOLD_ORDERS.getBytes(), requestId.getBytes());
                connection.hashCommands().hIncrBy(
                        RedisKeys.STATS.getBytes(), RedisKeys.STAT_SOLD.getBytes(), 1);
                return null;
            });

            log.info("[dist_lock] SOLD order={} remaining={}", orderId, newStock);

            return PurchaseResult.builder()
                    .status(PurchaseResult.Status.SUCCESS)
                    .remainingStock(newStock)
                    .orderId(orderId)
                    .strategyUsed(STRATEGY_NAME)
                    .latencyMs(elapsedMs(startNs))
                    .message("Purchase successful")
                    .build();

        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    @Override
    public String name() { return STRATEGY_NAME; }

    private double elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000.0;
    }
}

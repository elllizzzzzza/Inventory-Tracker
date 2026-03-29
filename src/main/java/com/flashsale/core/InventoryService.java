package com.flashsale.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;


@Slf4j
@Service
public class InventoryService {

    private final StringRedisTemplate redis;
    private final Map<String, PurchaseStrategy> strategies;

    public InventoryService(
            StringRedisTemplate redis,
            AtomicDecrStrategy atomicDecr,
            DistributedLockStrategy distributedLock,
            OptimisticWatchStrategy optimisticWatch) {

        this.redis = redis;
        this.strategies = Map.of(
                atomicDecr.name(), atomicDecr,
                distributedLock.name(), distributedLock,
                optimisticWatch.name(), optimisticWatch
        );
    }


    public void initialise(long stock) {
        redis.executePipelined((RedisCallback<?>) connection -> {
            byte[] inv = RedisKeys.INVENTORY.getBytes();
            byte[] stats = RedisKeys.STATS.getBytes();

            connection.stringCommands().set(inv, String.valueOf(stock).getBytes());
            connection.keyCommands().del(
                    RedisKeys.SOLD_ORDERS.getBytes(),
                    stats,
                    RedisKeys.LOCK.getBytes());

            Map<byte[], byte[]> statsMap = new HashMap<>();
            statsMap.put(RedisKeys.STAT_INITIAL.getBytes(), String.valueOf(stock).getBytes());
            statsMap.put(RedisKeys.STAT_SOLD.getBytes(), "0".getBytes());
            statsMap.put(RedisKeys.STAT_OOS.getBytes(), "0".getBytes());
            statsMap.put(RedisKeys.STAT_TIMEOUT.getBytes(), "0".getBytes());
            connection.hashCommands().hMSet(stats, statsMap);
            return null;
        });
        log.info("Inventory initialised with {} units", stock);
    }

    public void reset() {
        redis.delete(List.of(
                RedisKeys.INVENTORY,
                RedisKeys.SOLD_ORDERS,
                RedisKeys.STATS,
                RedisKeys.LOCK));
        log.info("Inventory reset");
    }


    public PurchaseResult purchase(String requestId, String strategyName) {
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        }
        PurchaseStrategy strategy = strategies.get(strategyName);
        if (strategy == null) {
            throw new IllegalArgumentException(
                    "Unknown strategy '" + strategyName + "'. Valid: " +
                    strategies.keySet().stream().sorted().collect(Collectors.joining(", ")));
        }
        return strategy.purchase(requestId);
    }

    public long currentStock() {
        String val = redis.opsForValue().get(RedisKeys.INVENTORY);
        return val == null ? 0L : Long.parseLong(val);
    }

    public Map<String, Long> stats() {
        Map<Object, Object> raw = redis.opsForHash().entries(RedisKeys.STATS);
        Map<String, Long> result = new HashMap<>();
        raw.forEach((k, v) -> result.put(k.toString(), Long.parseLong(v.toString())));
        return result;
    }
}

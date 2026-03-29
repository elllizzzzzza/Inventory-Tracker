package com.flashsale.core;


public final class RedisKeys {

    private RedisKeys() {}

    public static final String INVENTORY = "flash_sale:inventory";

    public static final String SOLD_ORDERS = "flash_sale:sold_orders";

    public static final String STATS = "flash_sale:stats";

    public static final String LOCK = "flash_sale:inventory_lock";

    public static final String STAT_INITIAL = "initial_stock";
    public static final String STAT_SOLD = "sold";
    public static final String STAT_OOS = "rejected_out_of_stock";
    public static final String STAT_TIMEOUT = "rejected_lock_timeout";


    public static final String LUA_ATOMIC_DECR = """
            local stock = tonumber(redis.call('GET', KEYS[1]))
            if stock == nil  then return -2 end
            if stock <= 0    then return -1 end

            if redis.call('SADD', KEYS[2], ARGV[1]) == 0 then
                return -3
            end

            return redis.call('DECR', KEYS[1])
            """;

    public static final String LUA_RELEASE_LOCK = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            else
                return 0
            end
            """;
}

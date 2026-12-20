package com.example.bms.services;

import java.util.concurrent.TimeUnit;

public interface CacheService {

    void set(String key, Object value);

    void set(String key, Object value, long ttl, TimeUnit unit);

    /**
     * Atomically stores value with TTL only if the key is absent or expired.
     *
     * @return true if the key was acquired, false if an active entry already exists
     */
    boolean setIfAbsent(String key, Object value, long ttl, TimeUnit unit);

    Object get(String key);

    void delete(String key);

    void getAllKeysAndValues();

    void deleteAll();

    long size();
}

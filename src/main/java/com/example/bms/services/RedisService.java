package com.example.bms.services;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.TimeUnit;

@Service
public class RedisService implements CacheService {

    private static final long DEFAULT_TTL_MINUTES = 2;

    private final StringRedisTemplate stringRedisTemplate;

    public RedisService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public void set(String key, Object value) {
        set(key, value, DEFAULT_TTL_MINUTES, TimeUnit.MINUTES);
    }

    @Override
    public void set(String key, Object value, long ttl, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, value.toString(), ttl, unit);
    }

    @Override
    public boolean setIfAbsent(String key, Object value, long ttl, TimeUnit unit) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(key, value.toString(), ttl, unit)
        );
    }

    @Override
    public Object get(String key) {
        return stringRedisTemplate.opsForValue().get(key);
    }

    @Override
    public void delete(String key) {
        stringRedisTemplate.delete(key);
    }

    @Override
    public void getAllKeysAndValues() {
        Set<String> keys = stringRedisTemplate.keys("*");
        if (keys == null) {
            return;
        }
        keys.forEach(key ->
                System.out.println("Key: " + key + " Value: " + stringRedisTemplate.opsForValue().get(key))
        );
    }

    @Override
    public void deleteAll() {
        Set<String> keys = stringRedisTemplate.keys("*");
        if (keys != null && !keys.isEmpty()) {
            stringRedisTemplate.delete(keys);
        }
    }

    @Override
    public long size() {
        Set<String> keys = stringRedisTemplate.keys("*");
        return keys == null ? 0L : keys.size();
    }
}

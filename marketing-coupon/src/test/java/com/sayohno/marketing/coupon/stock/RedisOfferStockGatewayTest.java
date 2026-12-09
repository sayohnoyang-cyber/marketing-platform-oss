package com.sayohno.marketing.coupon.stock;

import com.sayohno.marketing.coupon.redis.OfferInventoryKeys;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisOfferStockGatewayTest {

    @Test
    @SuppressWarnings("unchecked")
    void increaseIfPresentAndIncreaseAllocationIfPresentUseAtomicLuaInsteadOfHasKey() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);
        RedisOfferStockGateway gateway = new RedisOfferStockGateway(redis);

        gateway.increaseIfPresent(10L, 5);
        gateway.increaseAllocationIfPresent(10L, 200L, 3);
        gateway.decreaseIfPresent(10L, 4);

        // 严禁再走非原子的 hasKey + opsForValue().increment
        verify(redis, never()).hasKey(any());
        verify(redis, never()).opsForValue();

        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(), eq("5"));
        assertEquals(List.of(OfferInventoryKeys.planInventory(10L)), keysCaptor.getValue());

        ArgumentCaptor<List<String>> allocKeysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), allocKeysCaptor.capture(), eq("3"));
        assertEquals(List.of(OfferInventoryKeys.inventory(10L, 200L)), allocKeysCaptor.getValue());

        ArgumentCaptor<List<String>> decrKeysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), decrKeysCaptor.capture(), eq("4"));
        assertEquals(List.of(OfferInventoryKeys.planInventory(10L)), decrKeysCaptor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void luaScriptsPassCoLocatedClusterHashTagKeys() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenReturn(List.of("reserved", 1L));
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of("reserved", 1L, 1L));
        RedisOfferStockGateway gateway = new RedisOfferStockGateway(redis);

        gateway.tryAcquire(88L, 7L, 2, 10, 60L, 501L);
        ArgumentCaptor<List<String>> planKeys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), planKeys.capture(), eq("2"), eq("60"), eq("10"));
        assertEquals(List.of(
                "offer:plan:{88}:inventory",
                "offer:plan:{88}:quota:7",
                "offer:plan:{88}:ticket:501"
        ), planKeys.getValue());

        gateway.tryAcquireAllocationByKey(900L, 88L, 7L, 1, 2, 5, 60L, "req-1");
        ArgumentCaptor<List<String>> allocKeys = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), allocKeys.capture(), eq("1"), eq("2"), eq("60"), eq("5"));
        assertEquals(List.of(
                "offer:plan:{88}:inventory:900",
                "offer:plan:{88}:inventory:900:quota:7",
                "offer:plan:{88}:quota:7",
                "offer:plan:{88}:ticket:inv:900:req-1"
        ), allocKeys.getValue());
    }
}

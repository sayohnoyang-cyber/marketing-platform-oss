package com.sayohno.marketing.coupon.redis;

import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.coupon.stock.PendingHoldMember;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验优惠券与投放库存 Redis 键名、Hash Tag 一致性及 Lua 脚本契约。
 */
class OfferInventoryKeysTest {

    @Test
    void javaKeysMatchLuaContractAndSharePlanHashTag() throws Exception {
        String planInv = OfferInventoryKeys.planInventory(18);
        String planQuota = OfferInventoryKeys.planQuota(7, 18);
        String planTicket = OfferInventoryKeys.ticket(18, 99);
        assertEquals("offer:plan:{18}:inventory", planInv);
        assertEquals("offer:plan:{18}:quota:7", planQuota);
        assertEquals("offer:plan:{18}:ticket:99", planTicket);

        String inv = OfferInventoryKeys.inventory(18, 301);
        String invQuota = OfferInventoryKeys.inventoryQuota(18, 7, 301);
        String invTicket = OfferInventoryKeys.inventoryTicket(18, 301, 1001L);
        String invIdem = OfferInventoryKeys.inventoryIdem(18, 301, 7, "req:with:colon|and{brace}");
        String invPending = OfferInventoryKeys.inventoryPending(18, 301);
        String invEpoch = OfferInventoryKeys.inventoryEpoch(18, 301);
        String invMiss = OfferInventoryKeys.inventoryMiss(18, 301, 7, "req:with:colon|and{brace}");
        String invRebuildLock = OfferInventoryKeys.inventoryRebuildLock(18, 301);

        String expectedHash = RequestHashes.sha256("req:with:colon|and{brace}");
        assertEquals("offer:plan:{18}:inventory:301", inv);
        assertEquals("offer:plan:{18}:inventory:301:quota:7", invQuota);
        assertEquals("offer:plan:{18}:inventory:301:ticket:1001", invTicket);
        assertEquals("offer:plan:{18}:inventory:301:idem:7:" + expectedHash, invIdem);
        assertEquals("offer:plan:{18}:inventory:301:pending", invPending);
        assertEquals("offer:plan:{18}:inventory:301:epoch", invEpoch);
        assertEquals("offer:plan:{18}:inventory:301:miss:7:" + expectedHash, invMiss);
        assertEquals("offer:plan:{18}:inventory:301:rebuild-lock", invRebuildLock);

        // 同一方案的多键 Lua 脚本（直领 3 键 / 投放 7 键+辅助键）必须共享完全一致的 Redis Cluster Hash Tag {18}，避免 CROSSSLOT
        Set<String> directTags = List.of(planInv, planQuota, planTicket).stream()
                .map(OfferInventoryKeysTest::extractHashTag)
                .collect(Collectors.toSet());
        assertEquals(Set.of("18"), directTags);

        Set<String> allocationTags = List.of(inv, invQuota, planQuota, invTicket, invIdem, invPending, invEpoch, invMiss, invRebuildLock).stream()
                .map(OfferInventoryKeysTest::extractHashTag)
                .collect(Collectors.toSet());
        assertEquals(Set.of("18"), allocationTags);

        // 校验 pending ZSet 成员编解码对特殊字符（含竖线与冒号）无损还原
        PendingHoldMember decoded = PendingHoldMember.parse(PendingHoldMember.encode(7L, 1001L, "b:12:34|extra"));
        assertEquals(7L, decoded.userId());
        assertEquals(1001L, decoded.ticketId());
        assertEquals("b:12:34|extra", decoded.requestId());

        String lua = readLua("/lua/reserve_offer_inventory.lua");
        assertTrue(lua.contains("KEYS[1]"));
        assertTrue(lua.contains("KEYS[2]"));
        assertTrue(lua.contains("EXPIRE"));
        assertTrue(lua.contains("reserved"));
        assertTrue(lua.contains("sold_out"));
        assertTrue(lua.contains("quota_exceeded"));
        assertFalse(lua.contains("coupon:"));

        String increaseLua = readLua("/lua/increase_offer_stock.lua");
        assertTrue(increaseLua.contains("EXISTS"));
        assertTrue(increaseLua.contains("INCRBY"));

        String reserveHoldLua = readLua("/lua/reserve_offer_hold.lua");
        assertTrue(reserveHoldLua.contains("KEYS[5]"));
        assertTrue(reserveHoldLua.contains("KEYS[6]"));
        assertTrue(reserveHoldLua.contains("KEYS[7]"));
        assertTrue(reserveHoldLua.contains("conflict"));
        assertTrue(reserveHoldLua.contains("replay"));
        assertTrue(reserveHoldLua.contains("ZADD"));
        assertFalse(reserveHoldLua.contains("coupon:"));

        String commitHoldLua = readLua("/lua/commit_offer_hold.lua");
        assertTrue(commitHoldLua.contains("ZREM"));
        assertTrue(commitHoldLua.contains("'R'"));

        String releaseHoldLua = readLua("/lua/release_offer_hold.lua");
        assertTrue(releaseHoldLua.contains("ZREM"));
        assertTrue(releaseHoldLua.contains("'F'"));

        String finishHoldLua = readLua("/lua/finish_offer_hold.lua");
        assertTrue(finishHoldLua.contains("'S'"));
        assertTrue(finishHoldLua.contains("ZREM"));

        String backfillLua = readLua("/lua/backfill_claim_status.lua");
        assertTrue(backfillLua.contains("targetRank"));

        String trimLua = readLua("/lua/trim_offer_quota.lua");
        assertTrue(trimLua.contains("ZCARD"));
    }

    private static String readLua(String resource) throws Exception {
        return new String(OfferInventoryKeysTest.class.getResourceAsStream(resource).readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String extractHashTag(String key) {
        int start = key.indexOf('{');
        int end = key.indexOf('}', start + 1);
        assertTrue(start >= 0 && end > start + 1, "Redis key 缺少合法 Hash Tag: " + key);
        return key.substring(start + 1, end);
    }
}

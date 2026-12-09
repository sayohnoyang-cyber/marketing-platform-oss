package com.sayohno.marketing.coupon.redis;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfferInventoryKeysTest {

    @Test
    void javaKeysMatchLuaContractWithoutExtraPrefix() throws Exception {
        assertEquals("offer:plan:{18}:inventory", OfferInventoryKeys.planInventory(18));
        assertEquals("offer:plan:{18}:public", OfferInventoryKeys.publicOffer(18));
        assertEquals("offer:plan:{18}:quota:7", OfferInventoryKeys.planQuota(7, 18));
        assertEquals("offer:plan:{18}:ticket:99", OfferInventoryKeys.ticket(18, 99));
        assertEquals("offer:plan:{18}:inventory:301", OfferInventoryKeys.inventory(18, 301));
        assertEquals("offer:plan:{18}:inventory:301:quota:7", OfferInventoryKeys.inventoryQuota(18, 7, 301));
        assertEquals("offer:plan:{18}:ticket:inv:301:req-1", OfferInventoryKeys.inventoryTicketByKey(18, 301, "req-1"));

        String reservePlanLua = readLua("/lua/reserve_offer_inventory.lua");
        assertTrue(reservePlanLua.contains("KEYS[1]"));
        assertTrue(reservePlanLua.contains("KEYS[2]"));
        assertTrue(reservePlanLua.contains("EXPIRE"));
        assertTrue(reservePlanLua.contains("reserved"));
        assertTrue(reservePlanLua.contains("sold_out"));
        assertTrue(reservePlanLua.contains("quota_exceeded"));
        assertFalse(reservePlanLua.contains("coupon:"));

        // 验证限领回补 Lua 已从严格相等改为 claimed > 0 即 DECR，避免并发限领额度永久泄漏
        String releasePlanLua = readLua("/lua/release_offer_inventory.lua");
        assertTrue(releasePlanLua.contains("claimed > 0"));
        assertFalse(releasePlanLua.contains("claimed == tonumber"));

        String releaseQuotaLua = readLua("/lua/release_offer_quota.lua");
        assertTrue(releaseQuotaLua.contains("planClaimed > 0"));
        assertTrue(releaseQuotaLua.contains("invClaimed > 0"));
        assertFalse(releaseQuotaLua.contains("planClaimed == tonumber"));
        assertFalse(releaseQuotaLua.contains("invClaimed == tonumber"));
    }

    @Test
    void keysInSameLuaScriptShareIdenticalClusterHashTag() {
        long planId = 42L;
        long inventoryId = 1008L;
        long userId = 7L;
        long ticketId = 9001L;

        List<String> planScriptKeys = List.of(
                OfferInventoryKeys.planInventory(planId),
                OfferInventoryKeys.planQuota(userId, planId),
                OfferInventoryKeys.ticket(planId, ticketId)
        );
        for (String key : planScriptKeys) {
            assertEquals("42", extractHashTag(key), "模板直领脚本 Key 必须共享同一 {planId} HashTag: " + key);
        }

        List<String> allocationScriptKeys = List.of(
                OfferInventoryKeys.inventory(planId, inventoryId),
                OfferInventoryKeys.inventoryQuota(planId, userId, inventoryId),
                OfferInventoryKeys.planQuota(userId, planId),
                OfferInventoryKeys.inventoryTicketByKey(planId, inventoryId, "claim-key-1")
        );
        for (String key : allocationScriptKeys) {
            assertEquals("42", extractHashTag(key), "投放领券脚本 Key 必须共享同一 {planId} HashTag: " + key);
        }
    }

    private static String extractHashTag(String key) {
        int start = key.indexOf('{');
        int end = key.indexOf('}', start + 1);
        assertTrue(start >= 0 && end > start + 1, "Redis Key 缺少有效 Cluster HashTag: " + key);
        return key.substring(start + 1, end);
    }

    private static String readLua(String path) throws Exception {
        try (var stream = OfferInventoryKeysTest.class.getResourceAsStream(path)) {
            assertTrue(stream != null, "Lua 脚本不存在: " + path);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

package com.sayohno.marketing.coupon.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanAuditMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.ApplyScope;
import com.sayohno.marketing.coupon.enums.BenefitKind;
import com.sayohno.marketing.coupon.enums.IssuerScope;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.coupon.redis.OfferInventoryKeys;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import com.sayohno.marketing.identity.service.MerchantAccessService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OfferPlanServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void publicOfferUsesStandardCacheAsideAndCanonicalKeyPrefix() throws Exception {
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        OfferPlanAuditMapper auditMapper = mock(OfferPlanAuditMapper.class);
        MerchantAccessService merchantAccess = mock(MerchantAccessService.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(redis);
        when(redis.opsForValue()).thenReturn(valueOps);

        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        OfferPlanService service = new OfferPlanService(
                templateMapper, auditMapper, merchantAccess, stockGateway, redisProvider, objectMapper);

        LocalDateTime until = LocalDateTime.of(2026, 12, 31, 23, 59, 0);
        String key = OfferInventoryKeys.publicOffer(18L);
        String cachedJson = objectMapper.writeValueAsString(
                new OfferPlanService.PublicOfferSnapshot(100L, "新春折扣券", "{\"capAmount\":\"10.00\"}", until, OfferPlanStatus.OPEN));
        when(valueOps.get(key)).thenReturn(cachedJson);

        // 1) 缓存命中时直接返回，不触发任何数据库查询
        Map<String, Object> hit = service.publicOffer(18L, 100L);
        assertEquals("新春折扣券", hit.get("couponName"));
        assertEquals(until, hit.get("couponValidEndTime"));
        assertEquals(OfferPlanStatus.OPEN, hit.get("couponStatus"));
        verify(templateMapper, never()).selectById(anyLong());

        // 2) 缓存命中但商家归属不匹配时拒绝越权访问
        BizException denied = assertThrows(BizException.class, () -> service.publicOffer(18L, 999L));
        assertEquals(ErrorCode.NOT_FOUND, denied.getErrorCode());

        // 3) 缓存未命中时查库并回填规范键（非 coupon:offer:）
        String missKey = OfferInventoryKeys.publicOffer(19L);
        when(valueOps.get(missKey)).thenReturn(null);
        OfferPlan dbPlan = new OfferPlan();
        dbPlan.setId(19L);
        dbPlan.setMerchantId(100L);
        dbPlan.setTitle("满减券");
        dbPlan.setBenefitPolicy("{\"minSpend\":\"50.00\",\"capAmount\":\"10.00\"}");
        dbPlan.setUsableUntil(until);
        dbPlan.setStatus(OfferPlanStatus.OPEN);
        when(templateMapper.selectById(19L)).thenReturn(dbPlan);

        Map<String, Object> miss = service.publicOffer(19L, 100L);
        assertEquals("满减券", miss.get("couponName"));
        verify(valueOps).set(eq(missKey), any(), eq(Duration.ofMinutes(5)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void increaseStockRejectsClosedTemplate() {
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        OfferPlanAuditMapper auditMapper = mock(OfferPlanAuditMapper.class);
        MerchantAccessService merchantAccess = mock(MerchantAccessService.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);

        OfferPlanService service = new OfferPlanService(
                templateMapper, auditMapper, merchantAccess, stockGateway, redisProvider, new ObjectMapper());

        when(merchantAccess.requireMerchant()).thenReturn(CurrentUser.builder().userId(1L).merchantId(100L).build());
        OfferPlan closed = new OfferPlan();
        closed.setId(20L);
        closed.setMerchantId(100L);
        closed.setStatus(OfferPlanStatus.CLOSED);
        when(templateMapper.selectById(20L)).thenReturn(closed);

        BizException ex = assertThrows(BizException.class, () -> service.increaseStock(20L, 10));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        verify(templateMapper, never()).increaseStock(anyLong(), anyLong(), eq(10), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createAndReviseValidateBenefitPolicyBoundaries() {
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);
        OfferPlanAuditMapper auditMapper = mock(OfferPlanAuditMapper.class);
        MerchantAccessService merchantAccess = mock(MerchantAccessService.class);
        OfferStockGateway stockGateway = mock(OfferStockGateway.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);

        OfferPlanService service = new OfferPlanService(
                templateMapper, auditMapper, merchantAccess, stockGateway, redisProvider, new ObjectMapper());
        when(merchantAccess.requireMerchant()).thenReturn(CurrentUser.builder().userId(1L).merchantId(100L).build());

        LocalDateTime start = LocalDateTime.now();
        LocalDateTime end = start.plusDays(1);

        // 折扣率不在 (0, 1) 区间（0、1、负数、大于 1）必须拦截
        assertThrows(BizException.class, () -> service.create(null, "折扣券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.PERCENT_OFF, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"capAmount\":\"20.00\",\"percentOff\":\"1.0\"}"));
        assertThrows(BizException.class, () -> service.create(null, "折扣券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.PERCENT_OFF, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"capAmount\":\"20.00\",\"percentOff\":\"0\"}"));
        assertThrows(BizException.class, () -> service.create(null, "折扣券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.PERCENT_OFF, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"capAmount\":\"20.00\",\"percentOff\":\"-0.2\"}"));

        // 门槛为负或满减面额大于门槛必须拦截
        assertThrows(BizException.class, () -> service.create(null, "满减券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.AMOUNT_OFF_OVER, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"minSpend\":\"-10.00\",\"capAmount\":\"5.00\"}"));
        assertThrows(BizException.class, () -> service.create(null, "满减券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.AMOUNT_OFF_OVER, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"minSpend\":\"10.00\",\"capAmount\":\"15.00\"}"));
        // 面额为 0 或负数必须拦截
        assertThrows(BizException.class, () -> service.create(null, "立减券", IssuerScope.MERCHANT, ApplyScope.STOREWIDE,
                null, BenefitKind.AMOUNT_OFF, 10, start, end, "{\"maxClaimsPerUser\":1}",
                "{\"capAmount\":\"0.00\"}"));

        // revise 修改折扣率为非法值同样必须拦截
        OfferPlan existing = new OfferPlan();
        existing.setId(30L);
        existing.setMerchantId(100L);
        existing.setBenefitKind(BenefitKind.PERCENT_OFF);
        existing.setUsableFrom(start);
        existing.setUsableUntil(end);
        existing.setClaimPolicy("{\"maxClaimsPerUser\":1}");
        existing.setBenefitPolicy("{\"capAmount\":\"20.00\",\"percentOff\":\"0.2\"}");
        when(templateMapper.selectById(30L)).thenReturn(existing);

        assertThrows(BizException.class, () -> service.revise(30L, null, null, null, null,
                "{\"capAmount\":\"20.00\",\"percentOff\":\"1.5\"}"));
    }
}

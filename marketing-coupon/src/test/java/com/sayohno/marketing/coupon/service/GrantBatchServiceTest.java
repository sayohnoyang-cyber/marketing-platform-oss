package com.sayohno.marketing.coupon.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.context.CurrentUser;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.coupon.dao.entity.GrantBatch;
import com.sayohno.marketing.coupon.dao.entity.GrantBatchError;
import com.sayohno.marketing.coupon.dao.entity.OfferPlan;
import com.sayohno.marketing.coupon.dao.mapper.ClaimTicketMapper;
import com.sayohno.marketing.coupon.dao.mapper.GrantBatchErrorMapper;
import com.sayohno.marketing.coupon.dao.mapper.GrantBatchMapper;
import com.sayohno.marketing.coupon.dao.mapper.OfferPlanMapper;
import com.sayohno.marketing.coupon.enums.OfferPlanStatus;
import com.sayohno.marketing.identity.dao.mapper.IamUserMapper;
import com.sayohno.marketing.identity.service.MerchantAccessService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GrantBatchServiceTest {

    @Test
    void failureFileEscapesCsvFormulaInjectionAndQuotesFields() {
        GrantBatchMapper taskMapper = mock(GrantBatchMapper.class);
        GrantBatchErrorMapper failMapper = mock(GrantBatchErrorMapper.class);
        ClaimTicketMapper claimRequestMapper = mock(ClaimTicketMapper.class);
        OfferPlanService templateService = mock(OfferPlanService.class);
        VoucherClaimService claimService = mock(VoucherClaimService.class);
        MerchantAccessService merchantAccess = mock(MerchantAccessService.class);
        IamUserMapper iamUserMapper = mock(IamUserMapper.class);
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);

        GrantBatchService service = new GrantBatchService(
                taskMapper, failMapper, claimRequestMapper, templateService,
                claimService, merchantAccess, iamUserMapper, new MarketingProperties(), templateMapper);

        when(merchantAccess.requireMerchant()).thenReturn(CurrentUser.builder().userId(1L).merchantId(10L).build());
        GrantBatch batch = new GrantBatch();
        batch.setId(55L);
        batch.setMerchantId(10L);
        when(taskMapper.selectById(55L)).thenReturn(batch);

        GrantBatchError e1 = error(2, 1001L, "=CMD|' /C calc'!A0");
        GrantBatchError e2 = error(3, 1002L, "+SUM(1,2)");
        GrantBatchError e3 = error(4, 1003L, "-2+3");
        GrantBatchError e4 = error(5, 1004L, "@HYPERLINK(\"http://evil\")");
        GrantBatchError e5 = error(6, null, "正常失败,含逗号与\"引号\"");
        when(failMapper.selectList(any())).thenReturn(List.of(e1, e2, e3, e4, e5));

        String csv = new String(service.failureFile(55L), StandardCharsets.UTF_8);
        String expected = String.join("\n",
                "行号,用户ID,原因",
                "2,1001,\"'=CMD|' /C calc'!A0\"",
                "3,1002,\"'+SUM(1,2)\"",
                "4,1003,\"'-2+3\"",
                "5,1004,\"'@HYPERLINK(\"\"http://evil\"\")\"",
                "6,,\"正常失败,含逗号与\"\"引号\"\"\""
        ) + "\n";
        assertEquals(expected, csv);
    }

    @Test
    void createValidatesTemplateStatusAndValidityWindow() {
        GrantBatchMapper taskMapper = mock(GrantBatchMapper.class);
        GrantBatchErrorMapper failMapper = mock(GrantBatchErrorMapper.class);
        ClaimTicketMapper claimRequestMapper = mock(ClaimTicketMapper.class);
        OfferPlanService templateService = mock(OfferPlanService.class);
        VoucherClaimService claimService = mock(VoucherClaimService.class);
        MerchantAccessService merchantAccess = mock(MerchantAccessService.class);
        IamUserMapper iamUserMapper = mock(IamUserMapper.class);
        OfferPlanMapper templateMapper = mock(OfferPlanMapper.class);

        GrantBatchService service = new GrantBatchService(
                taskMapper, failMapper, claimRequestMapper, templateService,
                claimService, merchantAccess, iamUserMapper, new MarketingProperties(), templateMapper);
        when(merchantAccess.requireMerchant()).thenReturn(CurrentUser.builder().userId(1L).merchantId(10L).build());

        LocalDateTime now = LocalDateTime.now();

        // 已关闭模板不可创建批量发券
        OfferPlan closed = new OfferPlan();
        closed.setId(1L);
        closed.setStatus(OfferPlanStatus.CLOSED);
        closed.setUsableFrom(now.minusDays(1));
        closed.setUsableUntil(now.plusDays(1));
        when(templateService.requireOwned(1L)).thenReturn(closed);
        assertThrows(BizException.class, () -> service.create(1L, new byte[]{1}, "u.xlsx"));

        // 已过期模板不可创建批量发券
        OfferPlan expired = new OfferPlan();
        expired.setId(2L);
        expired.setStatus(OfferPlanStatus.OPEN);
        expired.setUsableFrom(now.minusDays(2));
        expired.setUsableUntil(now.minusMinutes(1));
        when(templateService.requireOwned(2L)).thenReturn(expired);
        assertThrows(BizException.class, () -> service.create(2L, new byte[]{1}, "u.xlsx"));

        // 计划执行时间早于生效时间不可创建批量发券
        OfferPlan future = new OfferPlan();
        future.setId(3L);
        future.setStatus(OfferPlanStatus.OPEN);
        future.setUsableFrom(now.plusHours(2));
        future.setUsableUntil(now.plusDays(1));
        when(templateService.requireOwned(3L)).thenReturn(future);
        assertThrows(BizException.class, () -> service.create(3L, new byte[]{1}, "u.xlsx", now.plusMinutes(30)));
    }

    private static GrantBatchError error(int rowNo, Long userId, String reason) {
        GrantBatchError row = new GrantBatchError();
        row.setRowNo(rowNo);
        row.setUserId(userId);
        row.setReason(reason);
        return row;
    }
}

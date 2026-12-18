package com.sayohno.marketing.coupon.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.enums.BenefitKind;

import java.math.BigDecimal;
import java.math.RoundingMode;

public final class OfferPolicyRules {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OfferPolicyRules() {
    }

    public static JsonNode parse(String json, String name) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node == null || !node.isObject()) {
                throw new BizException(ErrorCode.VALIDATION, name + " 必须是 JSON 对象");
            }
            return node;
        } catch (BizException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new BizException(ErrorCode.VALIDATION, name + " 不是合法 JSON");
        }
    }

    public static int maxClaimsPerUser(String claimPolicy) {
        JsonNode node = parse(claimPolicy, "领取规则");
        int limit = node.path("maxClaimsPerUser").asInt(0);
        if (limit < 1) {
            throw new BizException(ErrorCode.VALIDATION, "maxClaimsPerUser 必须大于 0");
        }
        return limit;
    }

    public static BigDecimal maximumDiscount(String benefitPolicy) {
        JsonNode node = parse(benefitPolicy, "核销规则");
        if (!node.hasNonNull("capAmount")) {
            throw new BizException(ErrorCode.VALIDATION, "必须写明 capAmount，不能使用估算优惠");
        }
        BigDecimal amount = money(node, "capAmount");
        if (amount.signum() <= 0) {
            throw new BizException(ErrorCode.VALIDATION, "单张最高优惠必须大于 0");
        }
        return amount;
    }

    public static BigDecimal money(JsonNode node, String field) {
        if (!node.hasNonNull(field)) {
            throw new BizException(ErrorCode.VALIDATION, field + " 不能为空");
        }
        try {
            return new BigDecimal(node.get(field).asText()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException | ArithmeticException exception) {
            throw new BizException(ErrorCode.VALIDATION, field + " 金额不合法");
        }
    }

    /**
     * 严格校验优惠券核销规则关键字段：
     * 1. capAmount 必填且大于 0；
     * 2. minSpend 若填写必须为非负合法金额；
     * 3. 折扣券必须填写 percentOff 且处于 (0, 1] 区间；
     * 4. validityPeriodHours 若填写必须为正整数。
     */
    public static void validateBenefitPolicy(BenefitKind kind, String benefitPolicy) {
        JsonNode node = parse(benefitPolicy, "核销规则");
        BigDecimal capAmount = maximumDiscount(benefitPolicy);
        if (node.has("minSpend") && !node.get("minSpend").isNull()) {
            String rawMin = node.get("minSpend").asText("").trim();
            if (!rawMin.isEmpty()) {
                BigDecimal minSpend = money(node, "minSpend");
                if (minSpend.signum() < 0) {
                    throw new BizException(ErrorCode.VALIDATION, "使用门槛 minSpend 不能为负数");
                }
            }
        }
        if (kind == BenefitKind.PERCENT_OFF) {
            if (!node.hasNonNull("percentOff")) {
                throw new BizException(ErrorCode.VALIDATION, "折扣券必须填写 percentOff");
            }
            BigDecimal rate;
            try {
                rate = new BigDecimal(node.get("percentOff").asText().trim());
            } catch (NumberFormatException exception) {
                throw new BizException(ErrorCode.VALIDATION, "折扣比例 percentOff 不合法");
            }
            if (rate.compareTo(BigDecimal.ZERO) <= 0 || rate.compareTo(BigDecimal.ONE) > 0) {
                throw new BizException(ErrorCode.VALIDATION, "折扣比例 percentOff 必须在 (0, 1] 之间");
            }
        }
        if (node.has("validityPeriodHours") && !node.get("validityPeriodHours").isNull()) {
            JsonNode hoursNode = node.get("validityPeriodHours");
            String rawHours = hoursNode.asText("").trim();
            if (!rawHours.isEmpty()) {
                int hours;
                try {
                    hours = Integer.parseInt(rawHours);
                } catch (NumberFormatException exception) {
                    throw new BizException(ErrorCode.VALIDATION, "领后有效小时数 validityPeriodHours 必须为正整数");
                }
                if (hours <= 0) {
                    throw new BizException(ErrorCode.VALIDATION, "领后有效小时数 validityPeriodHours 必须大于 0");
                }
            }
        }
        if (capAmount.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw new BizException(ErrorCode.VALIDATION, "单张最高优惠金额超出允许上限");
        }
    }
}

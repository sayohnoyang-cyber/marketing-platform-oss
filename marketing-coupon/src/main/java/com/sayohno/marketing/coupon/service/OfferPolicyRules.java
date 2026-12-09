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

    /**
     * 在创建或修改优惠券模板时校验核销规则各字段边界，阻断非法折扣率、负门槛或面额超门槛等配置。
     */
    public static void validateBenefitPolicy(BenefitKind benefitKind, String benefitPolicy) {
        if (benefitKind == null) {
            throw new BizException(ErrorCode.VALIDATION, "无效的优惠券类型");
        }
        JsonNode node = parse(benefitPolicy, "核销规则");
        BigDecimal capAmount = maximumDiscount(benefitPolicy);
        BigDecimal minSpend = BigDecimal.ZERO;
        if (node.hasNonNull("minSpend")) {
            minSpend = money(node, "minSpend");
            if (minSpend.signum() < 0) {
                throw new BizException(ErrorCode.VALIDATION, "使用门槛 minSpend 不能为负数");
            }
        }
        if (benefitKind == BenefitKind.AMOUNT_OFF_OVER
                && minSpend.signum() > 0
                && capAmount.compareTo(minSpend) > 0) {
            throw new BizException(ErrorCode.VALIDATION, "满减面额 capAmount 不能大于使用门槛 minSpend");
        }
        if (benefitKind == BenefitKind.PERCENT_OFF) {
            percentOff(node);
        } else if (node.hasNonNull("percentOff")) {
            percentOff(node);
        }
        if (node.hasNonNull("validityPeriodHours")) {
            JsonNode hoursNode = node.get("validityPeriodHours");
            if (!hoursNode.isIntegralNumber() && !hoursNode.asText().matches("^-?\\d+$")) {
                throw new BizException(ErrorCode.VALIDATION, "validityPeriodHours 必须是整数");
            }
            int hours = hoursNode.asInt(-1);
            if (hours < 0) {
                throw new BizException(ErrorCode.VALIDATION, "validityPeriodHours 不能为负数");
            }
        }
    }

    /**
     * 解析并校验折扣率，必须在开区间 (0, 1) 内（如 0.15 表示减免 15%）。
     */
    public static BigDecimal percentOff(JsonNode node) {
        if (!node.hasNonNull("percentOff")) {
            throw new BizException(ErrorCode.VALIDATION, "percentOff 不能为空");
        }
        BigDecimal rate;
        try {
            rate = new BigDecimal(node.get("percentOff").asText().trim());
        } catch (NumberFormatException exception) {
            throw new BizException(ErrorCode.VALIDATION, "percentOff 折扣率不合法");
        }
        if (rate.compareTo(BigDecimal.ZERO) <= 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
            throw new BizException(ErrorCode.VALIDATION, "percentOff 必须在 (0, 1) 区间内");
        }
        return rate;
    }

    public static BigDecimal money(JsonNode node, String field) {
        if (!node.hasNonNull(field)) {
            throw new BizException(ErrorCode.VALIDATION, field + " 不能为空");
        }
        try {
            return new BigDecimal(node.get(field).asText().trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException | ArithmeticException exception) {
            throw new BizException(ErrorCode.VALIDATION, field + " 金额不合法");
        }
    }
}

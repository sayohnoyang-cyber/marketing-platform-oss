package com.sayohno.marketing.campaign.service;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;

/**
 * 活动访问凭证 HMAC-SHA256 无状态编解码器：
 * 载荷格式（Base64URL）：v1|{visitId}|{activityId}|{channelId或0}|{userId或0}|{visitorId}|{visitedAtEpochSec}|{expireAtEpochSec}
 * 完整凭证：{payloadB64}.{hmacSha256B64}
 * 热路径领券仅需纯 CPU 恒定时间验签即可取得 visitId、channelId、userId 与有效期，彻底解除对 campaign_visit 表的同步查询依赖。
 */
@Component
public class CampaignVisitCredential {
    private static final String VERSION = "v1";
    private static final String HMAC_ALG = "HmacSHA256";
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private final MarketingProperties properties;
    private final Clock clock;

    public CampaignVisitCredential(MarketingProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 签发带预生成雪花 visitId 的自包含 HMAC-SHA256 访问凭证。
     */
    public String sign(long visitId,
                       long activityId,
                       Long channelId,
                       Long userId,
                       String visitorId,
                       LocalDateTime visitedAt,
                       LocalDateTime expireAt) {
        ZoneId zone = clock.getZone();
        long visitedEpoch = visitedAt.atZone(zone).toEpochSecond();
        long expireEpoch = expireAt.atZone(zone).toEpochSecond();
        String safeVisitor = sanitizeVisitorId(visitorId);
        String payload = VERSION + "|"
                + visitId + "|"
                + activityId + "|"
                + (channelId == null ? 0L : channelId) + "|"
                + (userId == null ? 0L : userId) + "|"
                + safeVisitor + "|"
                + visitedEpoch + "|"
                + expireEpoch;
        String payloadB64 = URL_ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        String signatureB64 = URL_ENCODER.encodeToString(hmac(payloadB64));
        return payloadB64 + "." + signatureB64;
    }

    /**
     * 判断是否为新版 HMAC 签名凭证格式（含点号分隔的两段），用于兼容滚动升级期间遗留的随机 hex 凭证。
     */
    public boolean isSignedFormat(String credential) {
        if (credential == null || credential.isBlank()) {
            return false;
        }
        int dot = credential.indexOf('.');
        return dot > 0 && dot == credential.lastIndexOf('.') && dot < credential.length() - 1;
    }

    /**
     * 纯 CPU 验签并解析凭证载荷，验签失败或结构损坏统一抛出 CONFLICT("访问凭证无效")。
     */
    public ParsedCredential verify(String credential) {
        if (!isSignedFormat(credential)) {
            throw invalidCredential();
        }
        int dot = credential.indexOf('.');
        String payloadB64 = credential.substring(0, dot);
        String sigB64 = credential.substring(dot + 1);
        byte[] actualSig;
        byte[] payloadBytes;
        try {
            actualSig = URL_DECODER.decode(sigB64);
            payloadBytes = URL_DECODER.decode(payloadB64);
        } catch (IllegalArgumentException exception) {
            throw invalidCredential();
        }
        byte[] expectedSig = hmac(payloadB64);
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            throw invalidCredential();
        }
        String payload = new String(payloadBytes, StandardCharsets.UTF_8);
        String[] parts = payload.split("\\|", -1);
        if (parts.length != 8 || !VERSION.equals(parts[0])) {
            throw invalidCredential();
        }
        try {
            long visitId = Long.parseLong(parts[1]);
            long activityId = Long.parseLong(parts[2]);
            long rawChannelId = Long.parseLong(parts[3]);
            long rawUserId = Long.parseLong(parts[4]);
            String visitorId = parts[5].isEmpty() ? null : parts[5];
            long visitedEpoch = Long.parseLong(parts[6]);
            long expireEpoch = Long.parseLong(parts[7]);
            ZoneId zone = clock.getZone();
            LocalDateTime visitedAt = LocalDateTime.ofInstant(Instant.ofEpochSecond(visitedEpoch), zone);
            LocalDateTime expireAt = LocalDateTime.ofInstant(Instant.ofEpochSecond(expireEpoch), zone);
            return new ParsedCredential(
                    visitId,
                    activityId,
                    rawChannelId > 0 ? rawChannelId : null,
                    rawUserId > 0 ? rawUserId : null,
                    visitorId,
                    visitedAt,
                    expireAt
            );
        } catch (RuntimeException exception) {
            throw invalidCredential();
        }
    }

    private byte[] hmac(String data) {
        String secret = properties.getCampaign().getCredentialSecret();
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("marketing.campaign.credential-secret 不能为空");
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算访问凭证 HMAC 签名", exception);
        }
    }

    private static String sanitizeVisitorId(String visitorId) {
        if (visitorId == null || visitorId.isBlank()) {
            return "";
        }
        String cleaned = visitorId.replace("|", "").replace("\r", "").replace("\n", "").trim();
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static BizException invalidCredential() {
        return new BizException(ErrorCode.CONFLICT, "访问凭证无效");
    }

    public record ParsedCredential(
            long visitId,
            long activityId,
            Long channelId,
            Long userId,
            String visitorId,
            LocalDateTime visitedAt,
            LocalDateTime expireAt
    ) {
    }
}

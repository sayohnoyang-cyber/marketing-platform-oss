package com.sayohno.marketing.shortlink.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.identity.service.MerchantAccessService;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.dao.entity.LinkCreateRequest;
import com.sayohno.marketing.shortlink.dao.entity.LinkGoto;
import com.sayohno.marketing.shortlink.dao.entity.LinkGroup;
import com.sayohno.marketing.shortlink.dao.mapper.LinkCreateRequestMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkGotoMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkGroupMapper;
import com.sayohno.marketing.shortlink.dao.mapper.LinkMapper;
import com.sayohno.marketing.shortlink.redis.ShortLinkRedisKeys;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

@Service
public class LinkDirectoryService {
    private static final char[] ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();
    private static final Pattern IPV4_DOTTED = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern PURE_INTEGER_HOST = Pattern.compile("^(?:\\d+|0[xX][0-9a-fA-F]+)$");
    private static final Pattern LOCAL_ACTIVITY_PATH = Pattern.compile("^/a/\\d+$");
    private final LinkGroupMapper groupMapper;
    private final LinkMapper linkMapper;
    private final LinkGotoMapper gotoMapper;
    private final LinkCreateRequestMapper createRequestMapper;
    private final MerchantAccessService merchantAccessService;
    private final MarketingProperties properties;
    private final ObjectProvider<StringRedisTemplate> redis;
    private final ObjectProvider<RedissonClient> redisson;
    private final ObjectProvider<com.sayohno.marketing.common.campaign.ActivityLinkGuard> activityGuards;

    public LinkDirectoryService(LinkGroupMapper groupMapper,
                                LinkMapper linkMapper,
                                LinkGotoMapper gotoMapper,
                                LinkCreateRequestMapper createRequestMapper,
                                MerchantAccessService merchantAccessService,
                                MarketingProperties properties,
                                ObjectProvider<StringRedisTemplate> redis,
                                ObjectProvider<RedissonClient> redisson,
                                ObjectProvider<com.sayohno.marketing.common.campaign.ActivityLinkGuard> activityGuards) {
        this.groupMapper = groupMapper;
        this.linkMapper = linkMapper;
        this.gotoMapper = gotoMapper;
        this.createRequestMapper = createRequestMapper;
        this.merchantAccessService = merchantAccessService;
        this.properties = properties;
        this.redis = redis;
        this.redisson = redisson;
        this.activityGuards = activityGuards;
    }

    @Transactional
    public LinkGroup createGroup(String name) {
        var merchant = merchantAccessService.requireMerchant();
        if (name == null || name.isBlank() || name.length() > 64) {
            throw new BizException(ErrorCode.VALIDATION, "分组名称不合法");
        }
        LinkGroup group = new LinkGroup();
        group.setGid(newCode("G", 8));
        group.setMerchantId(merchant.getMerchantId());
        group.setName(name.trim());
        group.setSortOrder(0);
        group.setStatus(1);
        groupMapper.insert(group);
        return group;
    }

    public List<LinkGroup> listGroups() {
        var merchant = merchantAccessService.requireMerchant();
        return groupMapper.selectList(Wrappers.<LinkGroup>lambdaQuery()
                .eq(LinkGroup::getMerchantId, merchant.getMerchantId())
                .orderByAsc(LinkGroup::getSortOrder)
                .orderByDesc(LinkGroup::getId));
    }

    @Transactional
    public Link createLink(String gid, String originUrl, LocalDateTime validDate, String idempotencyKey,
                           String forwardedHost, String forwardedProto) {
        return createLink(gid, originUrl, validDate, idempotencyKey, forwardedHost, forwardedProto, null, null);
    }

    @Transactional
    public Link createLink(String gid, String originUrl, LocalDateTime validDate, String idempotencyKey,
                           String forwardedHost, String forwardedProto, String name, String customCode) {
        return createLink(gid, originUrl, validDate, idempotencyKey, forwardedHost, forwardedProto, name, customCode, null);
    }

    @Transactional
    public Link createLink(String gid, String originUrl, LocalDateTime validDate, String idempotencyKey,
                           String forwardedHost, String forwardedProto, String name, String customCode, Long activityId) {
        merchantAccessService.requireMerchant();
        if (activityId != null) {
            var guard = activityGuards.getIfAvailable();
            if (guard == null) throw new BizException(ErrorCode.VALIDATION, "活动模块不可用");
            guard.assertLinkable(activityId);
        }
        LinkGroup group = gid == null || gid.isBlank() ? defaultGroup() : requireGroup(gid);
        if (name != null && name.length() > 128) throw new BizException(ErrorCode.VALIDATION, "短链名称不能超过128字");
        if (customCode != null && !customCode.matches("[A-Za-z0-9]{2,12}")) throw new BizException(ErrorCode.VALIDATION, "自定义后缀须为2到12位字母或数字");
        validateOrigin(originUrl);
        String base = PublicLinkAddress.base(properties.getShortlink().getPublicBaseUrl(),
                properties.getShortlink().isTrustForwarded(), forwardedHost, forwardedProto);
        String extra = name == null && customCode == null ? "" : "|name:" + (name == null ? 0 : name.trim().length()) + ":" + (name == null ? "" : name.trim()) + "|suffix:" + customCode;
        String hash = RequestHashes.sha256(group.getMerchantId() + "|" + group.getGid() + "|" + originUrl.trim() + "|" + validDate + extra + (activityId == null ? "" : "|activity:" + activityId));
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return insertLink(group, originUrl.trim(), validDate, base, name, customCode, activityId);
        }
        return createIdempotent(group, originUrl.trim(), validDate, base, idempotencyKey.trim(), hash, name, customCode, activityId);
    }

    private Link createIdempotent(LinkGroup group, String originUrl, LocalDateTime validDate, String base, String key, String hash, String name, String customCode, Long activityId) {
        LinkCreateRequest created = new LinkCreateRequest();
        created.setMerchantId(group.getMerchantId());
        created.setIdempotencyKey(key);
        created.setRequestHash(hash);
        try {
            createRequestMapper.insert(created);
        } catch (DataIntegrityViolationException ignored) {
            // 另一事务已占住同一幂等键，下面的行锁会等到它提交。
        }
        LinkCreateRequest locked = createRequestMapper.lockByKey(group.getMerchantId(), key);
        if (locked == null) {
            throw new BizException(ErrorCode.CONFLICT, "短链创建请求冲突");
        }
        if (!hash.equals(locked.getRequestHash())) {
            throw new BizException(ErrorCode.CONFLICT, "同一幂等键的短链参数不一致");
        }
        if (locked.getLinkId() != null) {
            Link existing = linkMapper.selectById(locked.getLinkId());
            if (existing != null) {
                return existing;
            }
        }
        Link link = insertLink(group, originUrl, validDate, base, name, customCode, activityId);
        locked.setLinkId(link.getId());
        createRequestMapper.updateById(locked);
        return link;
    }

    public List<Link> listLinks(String gid, boolean recycle) {
        var merchant = merchantAccessService.requireMerchant();
        var query = Wrappers.<Link>lambdaQuery().eq(Link::getMerchantId, merchant.getMerchantId());
        if (gid != null && !gid.isBlank()) query.eq(Link::getGid, requireGroup(gid).getGid());
        if (recycle) {
            query.gt(Link::getDelTime, 0L);
        } else {
            query.eq(Link::getDelTime, 0L);
        }
        return linkMapper.selectList(query.orderByDesc(Link::getId));
    }

    @Transactional
    public Link updateLink(long linkId, String originUrl, LocalDateTime validDate, Integer enableStatus) {
        Link link = requireActiveLink(linkId);
        if (originUrl != null) {
            validateOrigin(originUrl);
            link.setOriginUrl(originUrl.trim());
        }
        link.setValidDate(validDate);
        if (enableStatus != null) {
            if (enableStatus != 0 && enableStatus != 1) {
                throw new BizException(ErrorCode.VALIDATION, "启用状态只能是 0 或 1");
            }
            link.setEnableStatus(enableStatus);
        }
        linkMapper.updateById(link);
        evict(link.getFullShortUrl());
        return link;
    }

    @Transactional
    public void recycle(long linkId) {
        Link link = requireActiveLink(linkId);
        link.setDelTime(System.currentTimeMillis());
        link.setDelFlag(1);
        linkMapper.updateById(link);
        gotoMapper.delete(Wrappers.<LinkGoto>lambdaQuery().eq(LinkGoto::getFullShortUrl, link.getFullShortUrl()));
        evict(link.getFullShortUrl());
    }

    @Transactional
    public Link restore(long linkId) {
        var merchant = merchantAccessService.requireMerchant();
        Link link = linkMapper.selectById(linkId);
        if (link == null || !merchant.getMerchantId().equals(link.getMerchantId()) || link.getDelTime() == null || link.getDelTime() == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "回收站中没有这条短链");
        }
        link.setDelTime(0L);
        link.setDelFlag(0);
        try {
            linkMapper.updateById(link);
        } catch (DataIntegrityViolationException exception) {
            throw new BizException(ErrorCode.CONFLICT, "该短链地址已被重新占用");
        }
        saveGoto(link);
        rememberBloom(link.getFullShortUrl());
        evict(link.getFullShortUrl());
        return link;
    }

    private LinkGroup defaultGroup() {
        long owner = merchantAccessService.requireMerchant().getMerchantId();
        String gid = "D" + owner;
        var query = Wrappers.<LinkGroup>lambdaQuery().eq(LinkGroup::getMerchantId, owner).eq(LinkGroup::getGid, gid);
        LinkGroup existing = groupMapper.selectOne(query);
        if (existing != null) return existing;
        LinkGroup group = new LinkGroup();
        group.setGid(gid); group.setMerchantId(owner); group.setName("默认分组"); group.setSortOrder(0); group.setStatus(1); group.setDelFlag(0);
        try { groupMapper.insert(group); return group; }
        catch (DataIntegrityViolationException exception) {
            existing = groupMapper.selectOne(query);
            if (existing != null) return existing;
            throw exception;
        }
    }

    private Link insertLink(LinkGroup group, String originUrl, LocalDateTime validDate, String base, String name, String customCode, Long activityId) {
        DataIntegrityViolationException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            String code = customCode == null ? newCode("", 6) : customCode;
            Link link = new Link();
            link.setMerchantId(group.getMerchantId());
            link.setActivityId(activityId);
            link.setGid(group.getGid());
            link.setName(name == null || name.isBlank() ? null : name.trim());
            link.setDomain(PublicLinkAddress.host(base));
            link.setShortUri(code);
            link.setFullShortUrl(PublicLinkAddress.full(base, code));
            link.setOriginUrl(originUrl);
            link.setValidDate(validDate);
            link.setEnableStatus(0);
            link.setDelTime(0L);
            link.setDelFlag(0);
            try {
                linkMapper.insert(link);
                saveGoto(link);
                rememberBloom(link.getFullShortUrl());
                evict(link.getFullShortUrl());
                return link;
            } catch (DataIntegrityViolationException exception) {
                if (customCode != null) throw new BizException(ErrorCode.CONFLICT, "这个短链后缀已被占用，请换一个");
                last = exception;
            }
        }
        throw new BizException(ErrorCode.CONFLICT, last == null ? "短链生成冲突" : "短链生成冲突");
    }

    private void saveGoto(Link link) {
        gotoMapper.delete(Wrappers.<LinkGoto>lambdaQuery().eq(LinkGoto::getFullShortUrl, link.getFullShortUrl()));
        LinkGoto row = new LinkGoto();
        row.setFullShortUrl(link.getFullShortUrl());
        row.setGid(link.getGid());
        gotoMapper.insert(row);
    }

    public Link findExisting(long linkId) {
        Link link = linkMapper.selectById(linkId);
        if (link == null || link.getDelTime() == null || link.getDelTime() != 0L) {
            return null;
        }
        return link;
    }

    public Link findOwned(long linkId) {
        return requireActiveLink(linkId);
    }

    public java.util.Map<Long, Link> findOwnedBatch(java.util.Collection<Long> linkIds) {
        if (linkIds == null || linkIds.isEmpty()) {
            return java.util.Map.of();
        }
        var merchant = merchantAccessService.requireMerchant();
        return linkMapper.selectBatchIds(linkIds).stream()
                .filter(link -> merchant.getMerchantId().equals(link.getMerchantId())
                        && link.getDelTime() != null && link.getDelTime() == 0L)
                .collect(java.util.stream.Collectors.toMap(Link::getId, link -> link, (a, b) -> a));
    }

    public Link findByShortUri(String shortUri) {
        if (shortUri == null || !shortUri.matches("[0-9A-Za-z]{2,12}")) {
            return null;
        }
        String domain = PublicLinkAddress.host(properties.getShortlink().getPublicBaseUrl());
        return linkMapper.selectOne(Wrappers.<Link>lambdaQuery()
                .eq(Link::getDomain, domain)
                .eq(Link::getShortUri, shortUri)
                .eq(Link::getDelTime, 0L));
    }

    public Link findActiveByShortUri(String shortUri) {
        if (shortUri == null || !shortUri.matches("[0-9A-Za-z]{2,12}")) {
            return null;
        }
        String domain = PublicLinkAddress.host(properties.getShortlink().getPublicBaseUrl());
        return linkMapper.selectOne(Wrappers.<Link>lambdaQuery()
                .eq(Link::getDomain, domain)
                .eq(Link::getShortUri, shortUri)
                .eq(Link::getDelTime, 0L)
                .eq(Link::getEnableStatus, 0));
    }

    public LinkGroup requireGroup(String gid) {
        var merchant = merchantAccessService.requireMerchant();
        LinkGroup group = groupMapper.selectOne(Wrappers.<LinkGroup>lambdaQuery().eq(LinkGroup::getGid, gid));
        if (group == null || !merchant.getMerchantId().equals(group.getMerchantId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "分组不存在");
        }
        return group;
    }

    public Link requireActiveLink(long linkId) {
        var merchant = merchantAccessService.requireMerchant();
        Link link = linkMapper.selectById(linkId);
        if (link == null || !merchant.getMerchantId().equals(link.getMerchantId()) || link.getDelTime() == null || link.getDelTime() != 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "短链不存在");
        }
        return link;
    }

    /**
     * 严格校验短链目标地址，防范开放重定向钓鱼与内网/云元数据地址探测（SSRF）：
     * 1. 使用 java.net.URI 严格解析，阻断控制字符、反斜杠、用户信息歧义（userInfo）与无 host 地址；
     * 2. 仅允许 http/https 协议，阻断回环地址（localhost/127.x/::1）、私网段（10.x/172.16-31.x/192.168.x）、
     *    云元数据/链路本地网段（169.254.x/fe80::/10）、IPv6 私网（fc00::/7）及纯数字/十六进制 IP 绕过写法；
     * 3. 仅当目标与已配置 publicBaseUrl 同源且路径严格为平台活动落地页（/a/{id}）时，放行本地调试回环地址。
     */
    void validateOrigin(String originUrl) {
        if (originUrl == null || originUrl.isBlank() || originUrl.length() > 2048) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接必须以 http 或 https 开头且长度不超过 2048");
        }
        String trimmed = originUrl.trim();
        if (containsIllegalUrlChars(trimmed)) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接包含非法字符");
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException exception) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接格式不合法");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接必须以 http 或 https 开头");
        }
        if (uri.getRawUserInfo() != null) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接不允许包含认证用户信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接缺少合法主机名");
        }
        if (isConfiguredLocalActivityPage(uri)) {
            return;
        }
        if (isBlockedHost(host)) {
            throw new BizException(ErrorCode.VALIDATION, "原始链接不允许指向本地、回环或内网地址");
        }
    }

    private boolean isConfiguredLocalActivityPage(URI target) {
        if (properties == null || properties.getShortlink() == null) {
            return false;
        }
        String publicBase = properties.getShortlink().getPublicBaseUrl();
        if (publicBase == null || publicBase.isBlank()) {
            return false;
        }
        try {
            URI configured = new URI(publicBase.trim());
            return target.getRawPath() != null
                    && LOCAL_ACTIVITY_PATH.matcher(target.getRawPath()).matches()
                    && configured.getScheme() != null
                    && configured.getScheme().equalsIgnoreCase(target.getScheme())
                    && configured.getAuthority() != null
                    && configured.getAuthority().equalsIgnoreCase(target.getAuthority());
        } catch (URISyntaxException exception) {
            return false;
        }
    }

    private static boolean containsIllegalUrlChars(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x1F || ch == 0x7F || ch == '\\' || Character.isWhitespace(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlockedHost(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        // 去掉末尾根域点，防止 localhost. 绕过
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isBlank()
                || "localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || "ip6-localhost".equals(host)
                || "ip6-loopback".equals(host)) {
            return true;
        }
        // 拦截十进制整数 IP、十六进制 IP、八进制 IPv4 等常见内网探测绕过写法
        if (PURE_INTEGER_HOST.matcher(host).matches() || hasOctalOrHexIpv4Label(host)) {
            return true;
        }
        // 对 IPv4 与 IPv6 字面量直接按字节段做精准判定（不触发外部 DNS 解析）
        if (IPV4_DOTTED.matcher(host).matches() || host.contains(":")) {
            return isBlockedIpLiteral(host);
        }
        return false;
    }

    private static boolean hasOctalOrHexIpv4Label(String host) {
        String[] parts = host.split("\\.");
        if (parts.length < 2 || parts.length > 4) {
            return false;
        }
        boolean allNumericLike = true;
        boolean suspiciousEncoding = false;
        for (String part : parts) {
            if (part.isEmpty()) {
                return false;
            }
            if (part.startsWith("0x") || part.startsWith("0X")) {
                if (!part.substring(2).matches("[0-9a-fA-F]+")) {
                    allNumericLike = false;
                    break;
                }
                suspiciousEncoding = true;
            } else if (part.matches("\\d+")) {
                if (part.length() > 1 && part.startsWith("0")) {
                    suspiciousEncoding = true;
                }
            } else {
                allNumericLike = false;
                break;
            }
        }
        return allNumericLike && (suspiciousEncoding || parts.length != 4);
    }

    private static boolean isBlockedIpLiteral(String ipLiteral) {
        try {
            InetAddress address = InetAddress.getByName(ipLiteral);
            if (address.isAnyLocalAddress()
                    || address.isLoopbackAddress()
                    || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress()
                    || address.isMulticastAddress()) {
                return true;
            }
            byte[] bytes = address.getAddress();
            if (bytes.length == 4) {
                return isBlockedIpv4Bytes(bytes);
            }
            if (bytes.length == 16) {
                // IPv6 ULA（fc00::/7）与链路本地（fe80::/10）
                int first = bytes[0] & 0xFF;
                int second = bytes[1] & 0xFF;
                if ((first & 0xFE) == 0xFC || (first == 0xFE && (second & 0xC0) == 0x80)) {
                    return true;
                }
                // IPv4-mapped IPv6（::ffff:a.b.c.d）
                boolean ipv4Mapped = true;
                for (int i = 0; i < 10; i++) {
                    if (bytes[i] != 0) {
                        ipv4Mapped = false;
                        break;
                    }
                }
                if (ipv4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                    return isBlockedIpv4Bytes(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
                }
            }
            return false;
        } catch (UnknownHostException exception) {
            return true;
        }
    }

    private static boolean isBlockedIpv4Bytes(byte[] bytes) {
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        // 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8
        if (b0 == 0 || b0 == 10 || b0 == 127) {
            return true;
        }
        // 100.64.0.0/10 (CGNAT 内网)
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return true;
        }
        // 169.254.0.0/16 (链路本地 / 云元数据 169.254.169.254)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        // 192.168.0.0/16
        return b0 == 192 && b1 == 168;
    }

    private void rememberBloom(String fullShortUrl) {
        RedissonClient client = redisson.getIfAvailable();
        if (client == null) {
            return;
        }
        RBloomFilter<String> bloom = client.getBloomFilter(ShortLinkRedisKeys.BLOOM_URI);
        if (bloom.isExists()) {
            bloom.add(fullShortUrl);
        }
    }

    private void evict(String fullShortUrl) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.delete(List.of(ShortLinkRedisKeys.gotoCache(fullShortUrl), ShortLinkRedisKeys.gotoMiss(fullShortUrl)));
    }

    private static String newCode(String prefix, int size) {
        StringBuilder builder = new StringBuilder(prefix);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < size; i++) {
            builder.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        }
        return builder.toString();
    }
}

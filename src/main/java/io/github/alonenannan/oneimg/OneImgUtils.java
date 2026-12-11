package io.github.alonenannan.oneimg;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

public final class OneImgUtils {
    private OneImgUtils() {
    }

    /**
     * 仅允许 HTTPS 公网地址，防 SSRF；入参非法抛 IllegalArgumentException，调用点必须转成 400
     * （Halo 对 ResponseStatusException 之外的异常一律回 500 通用文案）。
     * 已知限制：这里做一次阻塞 DNS 解析，与 WebClient 发送时的解析之间存在 rebinding 窗口。
     */
    public static String validateApiUrl(String rawUrl) {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("API 地址格式不合法: " + e.getMessage());
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("API 地址必须使用 HTTPS，当前为: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("API 地址缺少主机名");
        }
        // IPv6 字面量在 URI 里带方括号，不去掉会解析失败并被误判成「无法解析的主机名」
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        InetAddress addr;
        try {
            addr = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("无法解析 API 地址的主机名: " + host);
        }
        if (isInternalAddress(addr)) {
            throw new IllegalArgumentException("不允许使用内网地址作为 API 地址");
        }
        return rawUrl;
    }

    /**
     * InetAddress 自带的判断只覆盖 10/8、172.16/12、192.168/16、169.254/16 与 IPv6 已废弃的
     * fec0::/10，因此这里额外拦 IPv6 ULA（fc00::/7）、运营商级 NAT（100.64/10）与组播地址。
     */
    private static boolean isInternalAddress(InetAddress addr) {
        if (addr.isLoopbackAddress() || addr.isAnyLocalAddress() || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 16) {
            return (raw[0] & 0xFE) == 0xFC;
        }
        return raw.length == 4 && (raw[0] & 0xFF) == 100 && (raw[1] & 0xC0) == 0x40;
    }
}

package io.github.alonenannan.oneimg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * 只用 IP 字面量与非法 scheme 构造用例，避免测试依赖 DNS：
 * 一旦引入真实域名，离线或 CI 环境会随机失败。
 */
class OneImgUtilsTest {

    @Test
    void acceptsPublicHttpsAddress() {
        assertEquals("https://1.1.1.1", OneImgUtils.validateApiUrl("https://1.1.1.1"));
    }

    @Test
    void rejectsNonHttpsScheme() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("http://1.1.1.1"));
    }

    @Test
    void rejectsMalformedUrl() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("not a url"));
    }

    @Test
    void rejectsLoopback() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://127.0.0.1"));
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://[::1]"));
    }

    @Test
    void rejectsPrivateRanges() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://10.0.0.1"));
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://172.16.0.1"));
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://192.168.1.1"));
    }

    @Test
    void rejectsLinkLocalAndCgnat() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://169.254.169.254"));
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://100.64.0.1"));
    }

    @Test
    void rejectsIpv6UniqueLocal() {
        assertThrows(IllegalArgumentException.class,
            () -> OneImgUtils.validateApiUrl("https://[fc00::1]"));
    }
}

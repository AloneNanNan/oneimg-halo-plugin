package io.github.alonenannan.oneimg;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OneImgSyncEndpointTest {

    private static final String BASE = "https://img.example.com";

    @Test
    void completesRelativeUrl() {
        assertEquals(BASE + "/uploads/a.webp",
            OneImgSyncEndpoint.normalizeUrl(BASE, "/uploads/a.webp"));
        assertEquals(BASE + "/uploads/a.webp",
            OneImgSyncEndpoint.normalizeUrl(BASE, "uploads/a.webp"));
    }

    @Test
    void keepsAbsoluteUrl() {
        assertEquals("https://cdn.other.com/a.webp",
            OneImgSyncEndpoint.normalizeUrl(BASE, "https://cdn.other.com/a.webp"));
        assertEquals("HTTP://cdn.other.com/a.webp",
            OneImgSyncEndpoint.normalizeUrl(BASE, "HTTP://cdn.other.com/a.webp"));
    }

    @Test
    void returnsEmptyForBlankUrl() {
        // 图床缺 url 字段时必须是空串：否则会被拼成 base 本身混进图床 URL 集合，
        // 反向清理时这条空壳 URL 匹配不到任何附件，等于没收集到东西
        assertEquals("", OneImgSyncEndpoint.normalizeUrl(BASE, ""));
        assertEquals("", OneImgSyncEndpoint.normalizeUrl(BASE, null));
    }
}

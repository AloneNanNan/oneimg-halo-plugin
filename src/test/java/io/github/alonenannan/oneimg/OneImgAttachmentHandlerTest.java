package io.github.alonenannan.oneimg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

class OneImgAttachmentHandlerTest {

    private final OneImgAttachmentHandler handler = new OneImgAttachmentHandler();

    @Test
    void detectsFormatsByMagicBytes() {
        assertEquals(MediaType.IMAGE_PNG,
            OneImgAttachmentHandler.detectImageMediaType(bytes(0x89, 'P', 'N', 'G'), "x.bin"));
        assertEquals(MediaType.IMAGE_JPEG,
            OneImgAttachmentHandler.detectImageMediaType(bytes(0xFF, 0xD8, 0xFF, 0xE0), "x.bin"));
        assertEquals(MediaType.IMAGE_GIF,
            OneImgAttachmentHandler.detectImageMediaType(bytes('G', 'I', 'F', '8'), "x.bin"));
        assertEquals(MediaType.parseMediaType("image/webp"),
            OneImgAttachmentHandler.detectImageMediaType(
                bytes('R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'), "x.bin"));
    }

    @Test
    void fallsBackToExtensionThenOctetStream() {
        byte[] unknown = bytes(1, 2, 3, 4);
        assertEquals(MediaType.IMAGE_JPEG,
            OneImgAttachmentHandler.detectImageMediaType(unknown, "photo.JPEG"));
        assertEquals(MediaType.IMAGE_PNG,
            OneImgAttachmentHandler.detectImageMediaType(unknown, "a.png"));
        // 魔数与扩展名都认不出时必须落到 octet-stream：图床视其为「未声明」而跳过 MIME 校验
        assertEquals(MediaType.APPLICATION_OCTET_STREAM,
            OneImgAttachmentHandler.detectImageMediaType(unknown, "a.zip"));
        assertEquals(MediaType.APPLICATION_OCTET_STREAM,
            OneImgAttachmentHandler.detectImageMediaType(unknown, null));
    }

    @Test
    void parsesUploadConfigWithLimits() {
        String body = """
            {"code":200,"data":{"allowed_types":["image/jpeg","image/webp"],
            "max_file_size":10485760,"max_image_pixels":16000000,"max_image_dimension":8192}}
            """;
        OneImgAttachmentHandler.UploadLimits limits = handler.parseLimits(body);
        assertNotNull(limits);
        assertEquals(10485760L, limits.maxFileSize());
        assertEquals(16000000, limits.maxPixels());
        assertEquals(8192, limits.maxDimension());
        assertTrue(limits.allowedTypes().contains("image/webp"));
    }

    @Test
    void returnsNullWhenLimitsAreAbsent() {
        // 旧版服务端只回桶与标签，此时必须返回 null 而不是「全 0 的限制」，
        // 否则 preCheck 会把 0 当成「无限制」，预检静默失效
        assertNull(handler.parseLimits("""
            {"code":200,"data":{"default_bucket":1,"buckets":[],"tags":[]}}
            """));
        assertNull(handler.parseLimits(""));
        assertNull(handler.parseLimits("null"));
        assertNull(handler.parseLimits("not json"));
    }

    private static byte[] bytes(int... values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }
}

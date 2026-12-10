package io.github.alonenannan.oneimg;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import static io.github.alonenannan.oneimg.OneImgUtils.validateApiUrl;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.pf4j.Extension;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.attachment.ThumbnailSize;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.attachment.endpoint.AttachmentHandler;
import run.halo.app.extension.ConfigMap;

@Slf4j
@Extension
@Component
public class OneImgAttachmentHandler implements AttachmentHandler {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final WebClient webClient = WebClient.builder().build();

    static {
        MAPPER.getFactory().setStreamReadConstraints(
            StreamReadConstraints.builder()
                .maxStringLength(5_000_000)
                .maxNestingDepth(1000)
                .maxNumberLength(2000)
                .build());
    }

    /** 图床上传限制缓存：key = apiUrl + token */
    private static final Map<String, CachedLimits> LIMITS_CACHE = new ConcurrentHashMap<>();
    private static final long LIMITS_TTL_MS = TimeUnit.MINUTES.toMillis(5);

    public boolean shouldHandle(Policy policy) {
        if (policy == null || policy.getSpec() == null) {
            return false;
        }
        return "oneimg".equals(policy.getSpec().getTemplateName());
    }

    @Override
    public Mono<Attachment> upload(UploadContext context) {
        if (!shouldHandle(context.policy())) {
            return Mono.empty();
        }
        String filename = context.file().filename();
        log.info("[oneimg] uploading: {}", filename);

        ConfigMap configMap = context.configMap();

        return DataBufferUtils.join(context.file().content())
            .flatMap(dataBuffer -> {
                byte[] bytes = new byte[dataBuffer.readableByteCount()];
                dataBuffer.read(bytes);
                DataBufferUtils.release(dataBuffer);
                var cfg = readConfig(configMap);
                // 图床对单文件体积、单边像素、总像素有上限，超限必失败：
                // 上传前先按服务端下发的限制本地预检，避免白传一轮大文件再报错。
                return loadUploadLimits(cfg)
                    .doOnNext(limits -> preCheck(bytes, filename, limits))
                    .then(doUpload(bytes, filename, cfg))
                    .map(result -> {
                        var attachment = toAttachment(result, filename, (long) bytes.length);
                        log.info("[oneimg] uploaded: {} → {}", filename, result.getUrl());
                        return attachment;
                    });
            })
            .doOnError(e -> log.error("[oneimg] upload failed: {}", e.getMessage(), e));
    }

    @Override
    public Mono<Attachment> delete(DeleteContext context) {
        if (!shouldHandle(context.policy())) {
            return Mono.empty();
        }
        var permalink = context.attachment().getStatus() != null
            ? context.attachment().getStatus().getPermalink()
            : null;
        log.info("[oneimg] delete called: permalink={}", permalink);
        // 不同步删除图床图片，仅返回 Halo 侧记录让它自行删除
        return Mono.just(context.attachment());
    }

    /**
     * 重写 getPermalink 以返回外部图床的完整 URL。
     * Halo 处理用户头像时会调用此方法获取附件访问链接，
     * 如果不重写，Halo 的默认逻辑无法解析外部 URL，导致头像无法显示。
     */
    @Override
    public Mono<URI> getPermalink(Attachment attachment, Policy policy, ConfigMap configMap) {
        if (!shouldHandle(policy)) {
            return Mono.empty();
        }
        var permalink = attachment.getStatus() != null
            ? attachment.getStatus().getPermalink() : null;
        if (permalink != null && !permalink.isEmpty()) {
            return Mono.just(URI.create(permalink));
        }
        var annotations = attachment.getMetadata() != null
            ? attachment.getMetadata().getAnnotations() : null;
        if (annotations != null) {
            var externalLink = annotations.get(Constant.EXTERNAL_LINK_ANNO_KEY);
            if (externalLink != null && !externalLink.isEmpty()) {
                return Mono.just(URI.create(externalLink));
            }
        }
        log.warn("[oneimg] getPermalink failed for attachment {}",
            attachment.getMetadata() != null ? attachment.getMetadata().getName() : "unknown");
        return Mono.empty();
    }

    /**
     * 明确返回空缩略图 map，告诉 Halo 本插件不生成缩略图。
     * 不覆盖此方法的默认行为是返回 Mono.empty()，
     * 可能导致 Halo 在获取头像等场景下走错误的降级分支。
     */
    @Override
    public Mono<Map<ThumbnailSize, URI>> getThumbnailLinks(Attachment attachment,
                                                           Policy policy,
                                                           ConfigMap configMap) {
        if (!shouldHandle(policy)) {
            return Mono.empty();
        }
        return Mono.just(Map.of());
    }

    @Override
    public Mono<URI> getSharedURL(Attachment attachment, Policy policy,
                                  ConfigMap configMap, Duration ttl) {
        return getPermalink(attachment, policy, configMap);
    }

    // ─── upload logic ────────────────────────────────────────────────

    private Mono<UploadResult> doUpload(byte[] fileBytes, String filename, OneImgCfg cfg) {
        String uploadUrl = cfg.apiUrl + "/api/upload/images";

        // 初春图床 v4 起会比对「声明的 Content-Type」与「文件实际格式」，
        // 不一致直接返回 ErrUnsupportedFormat，因此必须传真实 MIME，不能写死 image/png。
        MediaType mediaType = detectImageMediaType(fileBytes, filename);

        MultipartBodyBuilder bodyBuilder = new MultipartBodyBuilder();
        bodyBuilder.part("images[]", new ByteArrayResource(fileBytes) {
            @Override public String getFilename() { return filename; }
        }).contentType(mediaType);
        bodyBuilder.part("bucket_id", cfg.bucketId);

        return webClient.post()
            .uri(uploadUrl)
            .header("Authorization", "oneimg_token=" + cfg.token)
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(BodyInserters.fromMultipartData(bodyBuilder.build()))
            // 用 exchangeToMono 而非 retrieve，避免 4xx/5xx 时丢掉服务端返回的原因
            .exchangeToMono(resp -> resp.bodyToMono(String.class)
                .defaultIfEmpty("")
                .flatMap(body -> resp.statusCode().isError()
                    ? Mono.error(new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "初春图床返回 HTTP " + resp.statusCode().value()
                            + ": " + describeErrorBody(body)))
                    : Mono.just(body)))
            .map(responseBody -> {
                if (responseBody == null || responseBody.isBlank()) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "初春图床返回空响应");
                }
                return parseResponse(responseBody, cfg.apiUrl, mediaType);
            });
    }

    private UploadResult parseResponse(String json, String apiBaseUrl, MediaType detected) {
        try {
            JsonNode root = MAPPER.readTree(json);
            int code = root.get("code").asInt();
            if (code != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "初春图床错误 code=" + code + ": " + describeErrorBody(json));
            }

            JsonNode data = root.get("data");
            if (data == null || !data.has("files")) {
                log.error("初春图床响应缺少 data.files, 响应前500字符: {}", abbreviate(json));
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "初春图床响应缺少 data.files 字段");
            }

            JsonNode file = data.get("files").get(0);
            // 单文件上传时服务端即使失败也会返回 HTTP 200（部分成功），需自行判定 success
            if (file.has("success") && !file.get("success").asBoolean(true)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "初春图床上传失败: " + describeErrorBody(json));
            }
            if (!file.has("url") || file.get("url").asText().isBlank()) {
                log.error("初春图床响应缺少 files[0].url, 响应前500字符: {}", abbreviate(json));
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "初春图床响应缺少 files[0].url 字段");
            }

            String url = file.get("url").asText();
            // 相对路径 → 拼接完整 URL
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = apiBaseUrl + (url.startsWith("/") ? url : "/" + url);
            }

            var r = new UploadResult();
            r.setUrl(url);
            r.setName(file.has("filename") ? file.get("filename").asText() : null);
            // 服务端未返回 mime_type 时用本地嗅探结果，避免 Halo 侧媒体类型被误标为 image/png
            r.setMimeType(file.hasNonNull("mime_type")
                ? file.get("mime_type").asText() : detected.toString());
            r.setSize(file.has("file_size") ? file.get("file_size").asLong() : null);
            return r;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "解析初春图床响应失败: " + e.getMessage(), e);
        }
    }

    // ─── MIME 识别 ───────────────────────────────────────────────────

    /**
     * 按文件头魔数识别真实图片类型；无法识别时按扩展名兜底，
     * 仍无法确定则返回 application/octet-stream（初春图床会视为「未声明」而跳过一致性校验）。
     */
    private static MediaType detectImageMediaType(byte[] bytes, String filename) {
        if (bytes != null) {
            int len = bytes.length;
            if (len >= 4 && (bytes[0] & 0xFF) == 0x89
                && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
                return MediaType.IMAGE_PNG;
            }
            if (len >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
                return MediaType.IMAGE_JPEG;
            }
            if (len >= 4 && bytes[0] == 'G' && bytes[1] == 'I'
                && bytes[2] == 'F' && bytes[3] == '8') {
                return MediaType.IMAGE_GIF;
            }
            if (len >= 12 && bytes[0] == 'R' && bytes[1] == 'I'
                && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                return MediaType.parseMediaType("image/webp");
            }
        }
        String ext = "";
        if (filename != null) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot < filename.length() - 1) {
                ext = filename.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
            }
        }
        return switch (ext) {
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "png" -> MediaType.IMAGE_PNG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    // ─── 上传前预检 ──────────────────────────────────────────────────

    /**
     * 拉取图床的实际上传限制（GET /api/uploadConfig），缓存 5 分钟。
     * 拉取失败时返回空（跳过预检，交由服务端报错），不阻塞上传。
     */
    private Mono<UploadLimits> loadUploadLimits(OneImgCfg cfg) {
        String key = cfg.apiUrl + "|" + cfg.token;
        CachedLimits cached = LIMITS_CACHE.get(key);
        if (cached != null && System.currentTimeMillis() - cached.fetchedAt() < LIMITS_TTL_MS) {
            return Mono.just(cached.limits());
        }
        return webClient.get()
            .uri(cfg.apiUrl + "/api/uploadConfig")
            .header("Authorization", "oneimg_token=" + cfg.token)
            .exchangeToMono(resp -> resp.bodyToMono(String.class).defaultIfEmpty(""))
            .flatMap(body -> {
                UploadLimits limits = parseLimits(body);
                if (limits == null) {
                    return Mono.<UploadLimits>empty();
                }
                LIMITS_CACHE.put(key, new CachedLimits(limits, System.currentTimeMillis()));
                return Mono.just(limits);
            })
            .onErrorResume(e -> {
                log.warn("[oneimg] 获取图床上传限制失败，跳过本地预检: {}", e.getMessage());
                return Mono.<UploadLimits>empty();
            });
    }

    private UploadLimits parseLimits(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode data = MAPPER.readTree(body).path("data");
            if (!data.isObject()) {
                return null;
            }
            Set<String> allowed = new LinkedHashSet<>();
            JsonNode types = data.path("allowed_types");
            if (types.isArray()) {
                for (JsonNode t : types) {
                    String v = t.asText();
                    if (!v.isBlank()) {
                        allowed.add(v.trim());
                    }
                }
            }
            return new UploadLimits(
                data.path("max_file_size").asLong(0),
                data.path("max_image_pixels").asInt(0),
                data.path("max_image_dimension").asInt(0),
                allowed);
        } catch (Exception e) {
            log.warn("[oneimg] 解析 uploadConfig 失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 本地预检：体积 / 格式 / 单边像素 / 总像素，超限直接快速失败并给出可读原因。
     * 只在能确定的情况下拦截（读不到宽高、格式未知时放行，交给服务端判定）。
     */
    private void preCheck(byte[] bytes, String filename, UploadLimits limits) {
        if (limits == null) {
            return;
        }
        if (limits.maxFileSize() > 0 && bytes.length > limits.maxFileSize()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "图片「" + filename + "」大小 " + humanSize(bytes.length)
                    + "，超出图床单文件上限 " + humanSize(limits.maxFileSize()) + "，请压缩后再上传");
        }
        MediaType detected = detectImageMediaType(bytes, filename);
        if (!limits.allowedTypes().isEmpty()
            && !MediaType.APPLICATION_OCTET_STREAM.equals(detected)
            && !limits.allowedTypes().contains(detected.toString())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "图片「" + filename + "」格式 " + detected
                    + " 不在图床允许的类型内（" + String.join("、", limits.allowedTypes()) + "）");
        }
        int[] size = readImageDimensions(bytes);
        if (size == null) {
            return;
        }
        int width = size[0];
        int height = size[1];
        if (limits.maxDimension() > 0
            && (width > limits.maxDimension() || height > limits.maxDimension())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "图片「" + filename + "」尺寸 " + width + "×" + height
                    + "，单边超出图床上限 " + limits.maxDimension() + " px，请缩小后再上传");
        }
        long pixels = (long) width * height;
        if (limits.maxPixels() > 0 && pixels > limits.maxPixels()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "图片「" + filename + "」尺寸 " + width + "×" + height
                    + "（" + String.format(Locale.ROOT, "%,d", pixels) + " 像素），超出图床总像素上限 "
                    + String.format(Locale.ROOT, "%,d", limits.maxPixels()) + " 像素，请缩小后再上传");
        }
    }

    /** 只读图片头获取宽高（不解码整图）；无可用 reader（如 WebP）时返回 null */
    private static int[] readImageDimensions(byte[] bytes) {
        try (var iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (iis == null) {
                return null;
            }
            var readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                return null;
            }
            var reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                return width > 0 && height > 0 ? new int[] {width, height} : null;
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            log.warn("[oneimg] 读取图片尺寸失败: {}", e.getMessage());
            return null;
        }
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        }
        if (bytes >= 1024L) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    // ─── 错误信息提取 ────────────────────────────────────────────────

    /**
     * 从服务端响应体提取可读原因：优先 data.files[].message（含 error_code），
     * 其次顶层 message；无法解析时截断原始响应。
     */
    private static String describeErrorBody(String body) {
        if (body == null || body.isBlank()) {
            return "无响应内容";
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            StringBuilder sb = new StringBuilder();
            if (root.hasNonNull("message")) {
                sb.append(root.get("message").asText());
            }
            JsonNode files = root.at("/data/files");
            if (files.isArray()) {
                for (JsonNode f : files) {
                    if (f.has("success") && f.get("success").asBoolean(true)) {
                        continue;
                    }
                    String msg = f.hasNonNull("message") ? f.get("message").asText() : null;
                    String code = f.hasNonNull("error_code") ? f.get("error_code").asText() : null;
                    if (msg == null && code == null) {
                        continue;
                    }
                    if (!sb.isEmpty()) {
                        sb.append("; ");
                    }
                    if (f.hasNonNull("filename")) {
                        sb.append(f.get("filename").asText()).append(": ");
                    }
                    sb.append(msg != null ? msg : "上传失败");
                    if (code != null) {
                        sb.append(" (").append(code).append(")");
                    }
                }
            }
            return sb.isEmpty() ? abbreviate(body) : sb.toString();
        } catch (Exception e) {
            return abbreviate(body);
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "无响应内容";
        }
        return text.length() > 500 ? text.substring(0, 500) + "..." : text;
    }

    // ─── helpers ─────────────────────────────────────────────────────

    private Attachment toAttachment(UploadResult r, String filename, Long size) {
        var a = new Attachment();
        var metadata = new run.halo.app.extension.Metadata();
        // 使用明确的 UUID name 而非 generateName，与 S3/AliOSS 官方插件对齐
        metadata.setName(UUID.randomUUID().toString());

        // 设置外部链接注解，让 Halo 知道这是一个外部 URL（头像/主题等需要）
        var annotations = new HashMap<String, String>();
        annotations.put(Constant.EXTERNAL_LINK_ANNO_KEY, r.getUrl());
        metadata.setAnnotations(annotations);

        a.setMetadata(metadata);
        var spec = new Attachment.AttachmentSpec();
        spec.setDisplayName(r.getName() != null ? r.getName() : filename);
        spec.setMediaType(r.getMimeType() != null ? r.getMimeType() : "image/png");
        spec.setSize(r.getSize() != null ? r.getSize() : size);
        a.setSpec(spec);

        var st = new Attachment.AttachmentStatus();
        st.setPermalink(r.getUrl());
        a.setStatus(st);
        return a;
    }

    private OneImgCfg readConfig(ConfigMap cm) {
        var data = cm.getData();
        // Halo 将表单数据按 form group 分组，group="default" → key="default" → JSON 字符串
        String raw = data.get("default");
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "存储策略配置为空，请检查是否填写了 API 地址和 Token");
        }
        try {
            JsonNode root = MAPPER.readTree(raw);
            String apiUrl = nodeText(root, "apiUrl");
            String token = nodeText(root, "token");
            String bucketId = nodeText(root, "bucketId", "1");
            if (apiUrl == null || apiUrl.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未配置 API 地址");
            }
            if (token == null || token.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未配置 API Token");
            }
            apiUrl = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
            try {
                apiUrl = validateApiUrl(apiUrl);
            } catch (RuntimeException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            return new OneImgCfg(apiUrl, token, bucketId);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "解析存储策略配置失败: " + e.getMessage());
        }
    }

    private static String nodeText(JsonNode node, String key, String defaultVal) {
        return node.has(key) && !node.get(key).isNull() ? node.get(key).asText() : defaultVal;
    }

    private static String nodeText(JsonNode node, String key) {
        return nodeText(node, key, null);
    }

    // ─── inner types ─────────────────────────────────────────────────

    @Data
    private static class UploadResult {
        private String url, name, mimeType;
        private Long size;
    }

    private record OneImgCfg(String apiUrl, String token, String bucketId) {}

    /** 图床下发的上传限制（GET /api/uploadConfig） */
    private record UploadLimits(long maxFileSize, int maxPixels, int maxDimension,
                                Set<String> allowedTypes) {}

    private record CachedLimits(UploadLimits limits, long fetchedAt) {}
}

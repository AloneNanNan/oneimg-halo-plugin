package io.github.alonenannan.oneimg;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import static io.github.alonenannan.oneimg.OneImgUtils.validateApiUrl;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.pf4j.Extension;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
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
                return doUpload(bytes, filename, configMap)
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

    private Mono<UploadResult> doUpload(byte[] fileBytes, String filename, ConfigMap cm) {
        var cfg = readConfig(cm);
        String uploadUrl = cfg.apiUrl + "/api/upload/images";

        MultipartBodyBuilder bodyBuilder = new MultipartBodyBuilder();
        bodyBuilder.part("images[]", new ByteArrayResource(fileBytes) {
            @Override public String getFilename() { return filename; }
        }).contentType(MediaType.IMAGE_PNG);
        bodyBuilder.part("bucket_id", cfg.bucketId);

        return webClient.post()
            .uri(uploadUrl)
            .header("Authorization", "oneimg_token=" + cfg.token)
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(BodyInserters.fromMultipartData(bodyBuilder.build()))
            .retrieve()
            .bodyToMono(String.class)
            .map(responseBody -> {
                if (responseBody == null) {
                    throw new RuntimeException("初春图床返回空响应");
                }
                return parseResponse(responseBody, cfg.apiUrl);
            });
    }

    private UploadResult parseResponse(String json, String apiBaseUrl) {
        try {
            JsonNode root = MAPPER.readTree(json);
            int code = root.get("code").asInt();
            if (code != 200) {
                String msg = root.has("message") ? root.get("message").asText() : "无消息";
                throw new RuntimeException("初春图床错误 code=" + code + ": " + msg);
            }

            JsonNode data = root.get("data");
            if (data == null || !data.has("files")) {
                log.error("初春图床响应缺少 data.files, 响应前500字符: {}",
                    json.length() > 500 ? json.substring(0, 500) + "..." : json);
                throw new RuntimeException("初春图床响应缺少 data.files 字段");
            }

            JsonNode file = data.get("files").get(0);
            if (!file.has("url")) {
                log.error("初春图床响应缺少 files[0].url, 响应前500字符: {}",
                    json.length() > 500 ? json.substring(0, 500) + "..." : json);
                throw new RuntimeException("初春图床响应缺少 files[0].url 字段");
            }

            String url = file.get("url").asText();
            // 相对路径 → 拼接完整 URL
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = apiBaseUrl + (url.startsWith("/") ? url : "/" + url);
            }

            var r = new UploadResult();
            r.setUrl(url);
            r.setName(file.has("filename") ? file.get("filename").asText() : null);
            r.setMimeType(file.has("mime_type") ? file.get("mime_type").asText() : null);
            r.setSize(file.has("file_size") ? file.get("file_size").asLong() : null);
            return r;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("解析响应失败: " + e.getMessage(), e);
        }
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
            throw new RuntimeException("存储策略配置为空，请检查是否填写了 API 地址和 Token");
        }
        try {
            JsonNode root = MAPPER.readTree(raw);
            String apiUrl = nodeText(root, "apiUrl");
            String token = nodeText(root, "token");
            String bucketId = nodeText(root, "bucketId", "1");
            if (apiUrl == null || apiUrl.isBlank()) throw new RuntimeException("未配置 API 地址");
            if (token == null || token.isBlank()) throw new RuntimeException("未配置 API Token");
            apiUrl = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
            apiUrl = validateApiUrl(apiUrl);
            return new OneImgCfg(apiUrl, token, bucketId);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("解析存储策略配置失败: " + e.getMessage(), e);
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
}

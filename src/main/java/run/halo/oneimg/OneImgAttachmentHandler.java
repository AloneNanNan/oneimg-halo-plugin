package run.halo.oneimg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.pf4j.Extension;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.core.extension.attachment.endpoint.AttachmentHandler;
import run.halo.app.extension.ConfigMap;

@Slf4j
@Extension
@Component
public class OneImgAttachmentHandler implements AttachmentHandler {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final RestTemplate TRUST_ALL_RT = createTrustAllRestTemplate();

    public boolean shouldHandle(Policy policy) {
        if (policy == null || policy.getSpec() == null) {
            log.warn("shouldHandle: policy or spec is null");
            return false;
        }
        String templateName = policy.getSpec().getTemplateName();
        log.info("shouldHandle: templateName={}, match={}", templateName, "oneimg".equals(templateName));
        return "oneimg".equals(templateName);
    }

    @Override
    public Mono<Attachment> upload(UploadContext context) {
        if (!shouldHandle(context.policy())) {
            return Mono.empty();
        }
        String filename = context.file().filename();
        log.info("[oneimg] upload called: file={}, policyName={}", filename,
            context.policy() != null && context.policy().getMetadata() != null
                ? context.policy().getMetadata().getName() : "unknown");

        ConfigMap configMap = context.configMap();

        return DataBufferUtils.join(context.file().content())
            .flatMap(dataBuffer -> {
                byte[] bytes = new byte[dataBuffer.readableByteCount()];
                dataBuffer.read(bytes);
                DataBufferUtils.release(dataBuffer);

                log.info("[oneimg] fileBytes length: {}", bytes.length);

                try {
                    var result = doUpload(bytes, filename, configMap);
                    var attachment = toAttachment(result, filename, (long) bytes.length);
                    log.info("[oneimg] upload SUCCESS: permalink={}", result.getUrl());
                    return Mono.just(attachment);
                } catch (Exception e) {
                    log.error("[oneimg] upload FAILED", e);
                    return Mono.error(e);
                }
            })
            .doOnError(e -> log.error("[oneimg] upload pipeline error", e));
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

        String id = extractId(permalink);
        if (id != null) {
            try {
                doDelete(id, context.configMap());
            } catch (Exception e) {
                log.warn("[oneimg] delete failed: {}", e.getMessage());
            }
        }
        return Mono.just(context.attachment());
    }

    // ─── upload logic ────────────────────────────────────────────────

    private UploadResult doUpload(byte[] fileBytes, String filename, ConfigMap cm) {
        var cfg = readConfig(cm);
        log.info("[oneimg] config: apiUrl={}, bucketId={}, hasToken={}",
            cfg.apiUrl, cfg.bucketId, cfg.token != null && !cfg.token.isEmpty());

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.set("Authorization", "oneimg_token=" + cfg.token);

        MultipartBodyBuilder bodyBuilder = new MultipartBodyBuilder();
        bodyBuilder.part("images[]", new ByteArrayResource(fileBytes) {
            @Override public String getFilename() { return filename; }
        }).contentType(MediaType.IMAGE_PNG);
        bodyBuilder.part("bucket_id", cfg.bucketId);

        String uploadUrl = cfg.apiUrl + "/api/upload/images";
        log.info("[oneimg] POST {}", uploadUrl);

        ResponseEntity<String> resp = TRUST_ALL_RT.postForEntity(uploadUrl, new HttpEntity<>(bodyBuilder.build(), headers), String.class);
        String responseBody = resp.getBody();
        log.info("[oneimg] response status={}, bodyLength={}", resp.getStatusCode(),
            responseBody != null ? responseBody.length() : 0);

        if (responseBody == null) {
            throw new RuntimeException("初春图床返回空响应，HTTP " + resp.getStatusCode());
        }

        return parseResponse(responseBody, cfg.apiUrl);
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
                throw new RuntimeException("初春图床响应缺少 data.files: " + json);
            }

            JsonNode file = data.get("files").get(0);
            if (!file.has("url")) {
                throw new RuntimeException("初春图床响应缺少 files[0].url: " + json);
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

    // ─── delete ──────────────────────────────────────────────────────

    private void doDelete(String imageId, ConfigMap cm) {
        var cfg = readConfig(cm);
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "oneimg_token=" + cfg.token);
        TRUST_ALL_RT.exchange(cfg.apiUrl + "/api/images/" + imageId,
            HttpMethod.DELETE,
            new HttpEntity<>(headers), String.class);
    }

    /**
     * 创建信任所有证书的 RestTemplate —— 仅本实例，不影响全局 JVM SSL 配置。
     * 用于自部署初春图床使用自签名证书的场景。
     */
    private static RestTemplate createTrustAllRestTemplate() {
        try {
            TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, trustAll, new SecureRandom());

            var factory = new SimpleClientHttpRequestFactory() {
                @Override
                protected void prepareConnection(HttpURLConnection conn, String httpMethod) throws IOException {
                    if (conn instanceof HttpsURLConnection httpsConn) {
                        httpsConn.setSSLSocketFactory(ctx.getSocketFactory());
                        httpsConn.setHostnameVerifier((h, s) -> true);
                    }
                    super.prepareConnection(conn, httpMethod);
                }
            };
            factory.setConnectTimeout(30_000);
            factory.setReadTimeout(60_000);
            return new RestTemplate(factory);
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new RuntimeException("Failed to create trust-all RestTemplate", e);
        }
    }

    // ─── helpers ─────────────────────────────────────────────────────

    private Attachment toAttachment(UploadResult r, String filename, Long size) {
        var a = new Attachment();
        var metadata = new run.halo.app.extension.Metadata();
        metadata.setGenerateName("attachment-");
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

    private String extractId(String permalink) {
        if (permalink == null) return null;
        try {
            String[] parts = permalink.split("/");
            String last = parts[parts.length - 1];
            int dot = last.lastIndexOf('.');
            return dot > 0 ? last.substring(0, dot) : last;
        } catch (Exception e) {
            return null;
        }
    }

    // ─── inner types ─────────────────────────────────────────────────

    @Data
    private static class UploadResult {
        private String url, name, mimeType;
        private Long size;
    }

    private record OneImgCfg(String apiUrl, String token, String bucketId) {}
}

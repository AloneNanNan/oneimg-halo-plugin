package run.halo.oneimg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Policy;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Slf4j
@Component
@RequiredArgsConstructor
public class OneImgSyncEndpoint {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long SESSION_TTL_MINUTES = 30;
    private static final HttpClient TRUST_ALL_HTTP = createTrustAllHttpClient();
    private final ReactiveExtensionClient client;

    /** 内存中的同步会话，sessionId -> SyncStatus */
    private final ConcurrentHashMap<String, SyncStatus> syncSessions = new ConcurrentHashMap<>();

    /**
     * 同步状态 holder，线程安全。
     */
    static class SyncStatus {
        volatile String log = "";
        volatile boolean done = false;
        volatile long lastAccess = System.currentTimeMillis();
    }

    /**
     * 创建信任所有证书的 HttpClient —— 仅限本实例，不影响全局 JVM SSL 配置。
     * 用于自部署初春图床使用自签名证书的场景。
     */
    private static HttpClient createTrustAllHttpClient() {
        try {
            var tm = new TrustManager[]{new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }};
            var sslCtx = SSLContext.getInstance("TLS");
            sslCtx.init(null, tm, new SecureRandom());
            return HttpClient.newBuilder()
                .sslContext(sslCtx)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new RuntimeException("Failed to create trust-all HttpClient", e);
        }
    }

    // ─── 路由注册 ────────────────────────────────────────────────────

    @Bean
    RouterFunction<ServerResponse> syncRouter() {
        return RouterFunctions.route()
            // 启动同步 → 返回 sessionId
            .POST("/apis/oneimg.halo.run/v1alpha1/sync/start",
                request -> startSync()
                    .flatMap(result -> ServerResponse.ok().bodyValue(result)))
            // 轮询日志 → sessionId 作为 query 参数
            .GET("/apis/oneimg.halo.run/v1alpha1/sync/logs",
                request -> {
                    String sid = request.queryParam("sessionId").orElse("");
                    return ServerResponse.ok().bodyValue(getLogs(sid));
                })
            .build();
    }

    // ─── 启动同步 ────────────────────────────────────────────────────

    private Mono<Map<String, Object>> startSync() {
        return client.listAll(Policy.class, new ListOptions(), Sort.unsorted())
            .filter(p -> p.getSpec() != null && "oneimg".equals(p.getSpec().getTemplateName()))
            .next()
            .flatMap(p -> client.fetch(ConfigMap.class, p.getSpec().getConfigMapName())
                .flatMap(cm -> {
                    String raw = cm.getData().get("default");
                    if (raw == null || raw.isEmpty()) {
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", "存储策略配置为空"));
                    }
                    JsonNode cfg;
                    try {
                        cfg = MAPPER.readTree(raw);
                    } catch (Exception ex) {
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", "配置解析失败: " + ex.getMessage()));
                    }
                    String apiUrl = cfg.has("apiUrl") ? cfg.get("apiUrl").asText() : "";
                    String token = cfg.has("token") ? cfg.get("token").asText() : "";
                    if (apiUrl.isEmpty() || token.isEmpty()) {
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", "API 地址或 Token 为空"));
                    }

                    String sessionId = UUID.randomUUID().toString().replace("-", "");
                    SyncStatus status = new SyncStatus();
                    syncSessions.put(sessionId, status);

                    // 清理过期会话（惰性清理）
                    evictStaleSessions();

                    // 异步执行同步
                    doSyncAsync(apiUrl, token, p.getMetadata().getName(), sessionId, status);

                    return Mono.just(Map.<String, Object>of("sessionId", sessionId));
                }))
            .defaultIfEmpty(Map.of("sessionId", "", "error", "未找到初春图床存储策略"));
    }

    // ─── 异步同步逻辑 ────────────────────────────────────────────────

    private void doSyncAsync(String apiUrl, String token, String policyName,
                              String sessionId, SyncStatus status) {
        Mono.fromCallable(() -> {
            final String base = apiUrl.endsWith("/")
                ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
            var dtf = DateTimeFormatter.ofPattern("HH:mm:ss");
            var logBuf = new StringBuilder();

            append(status, logBuf, dtf, "开始同步");

            // 收集现有附件 permalink 用于跳过
            Set<String> existing;
            try {
                existing = client.listAll(Attachment.class, new ListOptions(), Sort.unsorted())
                    .map(a -> a.getStatus() != null ? a.getStatus().getPermalink() : null)
                    .filter(u -> u != null && !u.isEmpty())
                    .collectList()
                    .map(HashSet::new)
                    .block();
            } catch (Exception e) {
                append(status, logBuf, dtf, "获取现有附件失败: " + e.getMessage());
                append(status, logBuf, dtf, "同步终止");
                status.done = true;
                return null;
            }
            if (existing == null) existing = new HashSet<>();

            int synced = 0, skipped = 0, failed = 0;

            var http = TRUST_ALL_HTTP;
            try {

                for (int page = 1; ; page++) {
                    // 检查是否已被标记为完成（异常情况）
                    if (status.done) break;

                    HttpRequest req;
                    HttpResponse<String> resp;
                    try {
                        req = HttpRequest.newBuilder()
                            .uri(URI.create(base + "/api/images?page=" + page
                                + "&limit=50&sort_order=desc&order_by=created_at&role=admin"))
                            .header("Authorization", "oneimg_token=" + token)
                            .timeout(Duration.ofSeconds(30))
                            .GET()
                            .build();
                        resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                    } catch (Exception e) {
                        append(status, logBuf, dtf, "第" + page + "页请求失败: " + e.getMessage());
                        break;
                    }

                    if (resp.statusCode() != 200) {
                        append(status, logBuf, dtf, "第" + page + "页 HTTP " + resp.statusCode());
                        break;
                    }

                    JsonNode root;
                    try {
                        root = MAPPER.readTree(resp.body());
                    } catch (Exception e) {
                        append(status, logBuf, dtf, "第" + page + "页 JSON 解析失败: " + e.getMessage());
                        break;
                    }

                    if (root.get("code").asInt() != 200) {
                        String msg = root.has("message") ? root.get("message").asText() : "未知错误";
                        append(status, logBuf, dtf, "第" + page + "页 业务错误: " + msg);
                        break;
                    }

                    var imgs = root.at("/data/images");
                    if (!imgs.isArray() || imgs.size() == 0) break;

                    for (JsonNode img : imgs) {
                        if (status.done) break;

                        String url = img.get("url").asText();
                        if (!url.startsWith("http")) {
                            url = base + (url.startsWith("/") ? url : "/" + url);
                        }
                        String name = img.has("filename")
                            ? img.get("filename").asText() : url;

                        if (existing.contains(url)) {
                            skipped++;
                            continue;
                        }

                        try {
                            var att = new Attachment();
                            var m = new run.halo.app.extension.Metadata();
                            m.setGenerateName("attachment-");
                            att.setMetadata(m);
                            var sp = new Attachment.AttachmentSpec();
                            sp.setDisplayName(name);
                            sp.setMediaType(img.has("mime_type")
                                ? img.get("mime_type").asText() : "image/png");
                            sp.setSize(img.has("file_size")
                                ? img.get("file_size").asLong() : 0L);
                            sp.setPolicyName(policyName);
                            att.setSpec(sp);
                            var st = new Attachment.AttachmentStatus();
                            st.setPermalink(url);
                            att.setStatus(st);

                            client.create(att).block();
                            existing.add(url);
                            synced++;
                            append(status, logBuf, dtf, "成功: " + name);
                        } catch (Exception e) {
                            failed++;
                            append(status, logBuf, dtf, "失败: " + name + " — " + e.getMessage());
                        }
                    }

                    if (imgs.size() < 50) break;
                }
            } catch (Exception e) {
                append(status, logBuf, dtf, "同步异常: " + e.getMessage());
            }

            String summary = "成功 " + synced + " 张，跳过 " + skipped + " 张，失败 " + failed + " 张";
            append(status, logBuf, dtf, "完成 — " + summary);

            status.done = true;
            status.lastAccess = System.currentTimeMillis();
            return null;
        }).subscribeOn(Schedulers.boundedElastic()).subscribe(
            null,
            err -> {
                log.error("同步异步执行失败", err);
                String errMsg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                synchronized (status) {
                    status.log = status.log + "\n[内部错误] " + errMsg + "\n";
                    status.done = true;
                }
            }
        );
    }

    // ─── 查询日志 ────────────────────────────────────────────────────

    private Map<String, Object> getLogs(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return Map.of("log", "", "done", false, "error", "缺少 sessionId 参数");
        }

        SyncStatus status = syncSessions.get(sessionId);
        if (status == null) {
            return Map.of("log", "", "done", true, "error", "会话不存在或已过期");
        }

        status.lastAccess = System.currentTimeMillis();

        String currentLog = status.log;
        boolean isDone = status.done;

        // 完成后保留 5 分钟再清理
        if (isDone) {
            syncSessions.remove(sessionId);
        }

        return Map.of("log", currentLog, "done", isDone);
    }

    // ─── 辅助方法 ────────────────────────────────────────────────────

    private void append(SyncStatus status, StringBuilder buf,
                         DateTimeFormatter dtf, String msg) {
        String line = "[" + LocalDateTime.now().format(dtf) + "] " + msg + "\n";
        buf.append(line);
        status.log = buf.toString();
        status.lastAccess = System.currentTimeMillis();
    }

    /** 惰性清理超过 TTL 的过期会话 */
    private void evictStaleSessions() {
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(SESSION_TTL_MINUTES);
        syncSessions.entrySet().removeIf(entry ->
            entry.getValue().lastAccess < cutoff);
    }
}

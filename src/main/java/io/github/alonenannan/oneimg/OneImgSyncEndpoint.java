package io.github.alonenannan.oneimg;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import static io.github.alonenannan.oneimg.OneImgUtils.validateApiUrl;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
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
    private static final int MAX_SESSIONS = 10;
    private static final WebClient webClient = WebClient.builder().build();

    static {
        MAPPER.getFactory().setStreamReadConstraints(
            StreamReadConstraints.builder()
                .maxStringLength(5_000_000)
                .maxNestingDepth(1000)
                .maxNumberLength(2000)
                .build());
    }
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



    // ─── 路由注册 ────────────────────────────────────────────────────

    @Bean
    RouterFunction<ServerResponse> syncRouter() {
        return RouterFunctions.route()
            // 启动同步 → 返回 sessionId （需登录鉴权）
            .POST("/apis/oneimg.halo.run/v1alpha1/sync/start",
                request -> ReactiveSecurityContextHolder.getContext()
                    .switchIfEmpty(Mono.error(
                        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录")))
                    .flatMap(ctx -> startSync()
                        .flatMap(result -> ServerResponse.ok().bodyValue(result)))
                    .onErrorResume(ResponseStatusException.class,
                        e -> ServerResponse.status(e.getStatusCode())
                            .bodyValue(Map.of("error", e.getReason()))))
            // 轮询日志 → sessionId 作为 query 参数（需登录鉴权）
            .GET("/apis/oneimg.halo.run/v1alpha1/sync/logs",
                request -> ReactiveSecurityContextHolder.getContext()
                    .switchIfEmpty(Mono.error(
                        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录")))
                    .flatMap(ctx -> {
                        String sid = request.queryParam("sessionId").orElse("");
                        return ServerResponse.ok().bodyValue(getLogs(sid));
                    })
                    .onErrorResume(ResponseStatusException.class,
                        e -> ServerResponse.status(e.getStatusCode())
                            .bodyValue(Map.of("error", e.getReason()))))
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
                        log.warn("配置解析失败", ex);
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", "配置解析失败，请检查存储策略格式是否正确"));
                    }
                    String apiUrl = cfg.has("apiUrl") ? cfg.get("apiUrl").asText() : "";
                    String token = cfg.has("token") ? cfg.get("token").asText() : "";
                    if (apiUrl.isEmpty() || token.isEmpty()) {
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", "API 地址或 Token 为空"));
                    }
                    try {
                        validateApiUrl(apiUrl);
                    } catch (RuntimeException e) {
                        return Mono.just(Map.<String, Object>of(
                            "sessionId", "", "error", e.getMessage()));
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
            boolean forwardSyncCompleted = false;
            String syncError = null;
            // 收集图床中所有图片 URL，用于反向清理
            Set<String> imageBedUrls = new HashSet<>();

            try {

                for (int page = 1; ; page++) {
                    // 检查是否已被标记为完成（异常情况）
                    if (status.done) break;

                    // 不带 role 参数：API Token 的身份被服务端强制为普通用户，
                    // 任何 role 值都会进入「总图库」模式并返回 400「仅管理员可查看总图库」；
                    // 显式 scope=mine 固定为个人图库（Token 所属用户名下的图片）。
                    String reqUrl = base + "/api/images?page=" + page
                        + "&limit=50&sort_by=created_at&sort_order=desc&scope=mine";
                    ResponseEntity<String> resp;
                    try {
                        resp = webClient.get()
                            .uri(reqUrl)
                            .header("Authorization", "oneimg_token=" + token)
                            .exchangeToMono(clientResponse -> clientResponse.toEntity(String.class))
                            .block(Duration.ofSeconds(30));
                        if (resp == null) {
                            syncError = "请求超时（30s）";
                            break;
                        }
                    } catch (Exception e) {
                        log.error("同步请求图床 API 异常", e);
                        syncError = "请求失败: "
                            + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                        break;
                    }

                    if (resp.getStatusCode().value() != 200) {
                        syncError = "HTTP " + resp.getStatusCode().value()
                            + describeApiError(resp.getBody());
                        break;
                    }

                    JsonNode root;
                    try {
                        root = MAPPER.readTree(resp.getBody());
                    } catch (Exception e) {
                        syncError = "JSON 解析失败: " + e.getMessage();
                        break;
                    }

                    if (root.get("code").asInt() != 200) {
                        String msg = root.has("message") ? root.get("message").asText() : "未知错误";
                        syncError = msg;
                        break;
                    }

                    var imgs = root.at("/data/images");
                    if (!imgs.isArray() || imgs.size() == 0) {
                        forwardSyncCompleted = true;
                        break;
                    }

                    for (JsonNode img : imgs) {
                        if (status.done) break;

                        String url = img.get("url").asText();
                        if (!url.startsWith("http")) {
                            url = base + (url.startsWith("/") ? url : "/" + url);
                        }
                        // 收集图床 URL 供反向清理使用
                        imageBedUrls.add(url);

                        String name = img.has("filename")
                            ? img.get("filename").asText() : url;

                        if (existing.contains(url)) {
                            skipped++;
                            continue;
                        }

                        try {
                            var att = new Attachment();
                            var m = new run.halo.app.extension.Metadata();
                            m.setName(UUID.randomUUID().toString());
                            // 设置外部链接注解，让 Halo 知道这是一个外部 URL
                            var annotations = new HashMap<String, String>();
                            annotations.put(Constant.EXTERNAL_LINK_ANNO_KEY, url);
                            m.setAnnotations(annotations);
                            att.setMetadata(m);
                            var sp = new Attachment.AttachmentSpec();
                            sp.setDisplayName(name);
                            // 图片列表接口返回的 MIME 字段是驼峰 mimeType（上传接口才是 mime_type）
                            sp.setMediaType(img.hasNonNull("mimeType")
                                ? img.get("mimeType").asText()
                                : img.hasNonNull("mime_type")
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

                    if (imgs.size() < 50) {
                        forwardSyncCompleted = true;
                        break;
                    }
                }
            } catch (Exception e) {
                syncError = "同步异常: " + e.getMessage();
            }

            // ─── 有错误时直接输出失败 ──────────────────────────────────
            if (syncError != null) {
                append(status, logBuf, dtf, "失败 — " + syncError);
                status.done = true;
                status.lastAccess = System.currentTimeMillis();
                return null;
            }

            String fwdSummary = "成功 " + synced + " 张，跳过 " + skipped + " 张，失败 " + failed + " 张";
            append(status, logBuf, dtf, "正向同步完成 — " + fwdSummary);

            // ─── 反向清理：删除 Halo 中图床已不存在的附件 ────────────────
            int cleaned = 0;
            if (forwardSyncCompleted && !status.done) {
                append(status, logBuf, dtf, "开始反向清理：检查失效附件");
                try {
                    List<Attachment> oneimgAttachments = client
                        .listAll(Attachment.class, new ListOptions(), Sort.unsorted())
                        .filter(a -> a.getSpec() != null
                            && policyName.equals(a.getSpec().getPolicyName()))
                        .collectList()
                        .block();
                    if (oneimgAttachments != null) {
                        for (Attachment att : oneimgAttachments) {
                            if (status.done) break;
                            String permalink = att.getStatus() != null
                                ? att.getStatus().getPermalink() : null;
                            if (permalink == null || permalink.isEmpty()) continue;
                            if (imageBedUrls.contains(permalink)) continue;

                            String attName = att.getMetadata() != null
                                ? att.getMetadata().getName() : null;
                            String displayName = att.getSpec() != null
                                ? att.getSpec().getDisplayName() : null;
                            try {
                                if (attName != null) {
                                    Attachment toDelete = client.fetch(Attachment.class, attName).block();
                                    if (toDelete != null) {
                                        client.delete(toDelete).block();
                                    }
                                }
                                cleaned++;
                                append(status, logBuf, dtf,
                                    "清理: " + (displayName != null ? displayName : permalink));
                            } catch (Exception e) {
                                append(status, logBuf, dtf,
                                    "清理失败: " + (displayName != null ? displayName : permalink)
                                        + " — " + e.getMessage());
                            }
                        }
                    }
                } catch (Exception e) {
                    append(status, logBuf, dtf, "反向清理异常: " + e.getMessage());
                }
            }
            if (!forwardSyncCompleted) {
                append(status, logBuf, dtf, "正向同步未完整完成，跳过反向清理");
            }

            String totalSummary = fwdSummary + "，清理 " + cleaned + " 条失效附件";
            append(status, logBuf, dtf, "完成 — " + totalSummary);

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

        // 完成，返回最终日志并移除会话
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

    /** 从错误响应体中提取可读原因（统一信封 {code,message}） */
    private static String describeApiError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root.hasNonNull("message")) {
                String msg = root.get("message").asText();
                return msg.isBlank() ? "" : "（" + msg + "）";
            }
        } catch (Exception ignored) {
            // 非 JSON 响应，退回原文
        }
        return body.length() > 200 ? "（" + body.substring(0, 200) + "...）" : "（" + body + "）";
    }

    /** 惰性清理超过 TTL 的过期会话 */
    private void evictStaleSessions() {
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(SESSION_TTL_MINUTES);
        syncSessions.entrySet().removeIf(entry ->
            entry.getValue().lastAccess < cutoff);
        // 上限保护，防止无限积累
        if (syncSessions.size() > MAX_SESSIONS) {
            syncSessions.entrySet().stream()
                .min((a, b) -> Long.compare(a.getValue().lastAccess, b.getValue().lastAccess))
                .ifPresent(oldest -> syncSessions.remove(oldest.getKey()));
        }
    }

}

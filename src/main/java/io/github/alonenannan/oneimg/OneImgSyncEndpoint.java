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
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
    /** 图床列表接口单页条数；同页条数只作为「最后一页」的兜底判断，优先用服务端返回的 total_pages */
    private static final int PAGE_SIZE = 50;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final WebClient WEB_CLIENT = WebClient.builder().build();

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

    /** 单飞标记：UI 只禁用按钮，多标签页或直接调接口仍能并发，两路并发会对同一批 URL 重复建附件。 */
    private final AtomicBoolean syncRunning = new AtomicBoolean(false);

    /**
     * 同步状态。日志用 StringBuilder 累积、读取时才拼成字符串，
     * 避免每次追加都全量复制一遍（图片上千时是平方级开销）。
     */
    static class SyncStatus {
        private final StringBuilder log = new StringBuilder();
        volatile boolean done = false;
        volatile long lastAccess = System.currentTimeMillis();

        synchronized void append(String line) {
            log.append(line);
            lastAccess = System.currentTimeMillis();
        }

        synchronized String logText() {
            return log.toString();
        }
    }

    // ─── 路由注册 ────────────────────────────────────────────────────

    @Bean
    RouterFunction<ServerResponse> syncRouter() {
        return RouterFunctions.route()
            // 启动同步 → 返回 sessionId（插件 API 默认仅超管可用，下面的登录检查只兜底 401）
            .POST("/apis/oneimg.halo.run/v1alpha1/sync/start",
                request -> ReactiveSecurityContextHolder.getContext()
                    .switchIfEmpty(Mono.error(
                        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要登录")))
                    .flatMap(ctx -> startSync()
                        .flatMap(result -> ServerResponse.ok().bodyValue(result)))
                    .onErrorResume(ResponseStatusException.class,
                        e -> ServerResponse.status(e.getStatusCode())
                            .bodyValue(Map.of("error", e.getReason()))))
            // 轮询日志 → sessionId 作为 query 参数（权限边界同上）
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
            .flatMap(p -> {
                String configMapName = p.getSpec().getConfigMapName();
                if (configMapName == null || configMapName.isBlank()) {
                    return Mono.just(Map.<String, Object>of(
                        "sessionId", "", "error", "存储策略未关联配置"));
                }
                return client.fetch(ConfigMap.class, configMapName)
                    .flatMap(cm -> startSession(cm, p.getMetadata().getName()))
                    // fetch 对不存在的资源返回空流，不接住会退化成误导性的「未找到存储策略」
                    .switchIfEmpty(Mono.fromSupplier(() -> Map.<String, Object>of(
                        "sessionId", "", "error", "存储策略的配置不存在，请重新保存一次存储策略")));
            })
            .defaultIfEmpty(Map.of("sessionId", "", "error", "未找到初春图床存储策略"));
    }

    private Mono<Map<String, Object>> startSession(ConfigMap cm, String policyName) {
        String raw = cm.getData() == null ? null : cm.getData().get("default");
        if (raw == null || raw.isBlank()) {
            return Mono.just(Map.<String, Object>of("sessionId", "", "error", "存储策略配置为空"));
        }
        JsonNode cfg;
        try {
            cfg = MAPPER.readTree(raw);
        } catch (Exception ex) {
            log.warn("[oneimg] 存储策略配置解析失败", ex);
            return Mono.just(Map.<String, Object>of(
                "sessionId", "", "error", "配置解析失败，请检查存储策略格式是否正确"));
        }
        String apiUrl = cfg.path("apiUrl").asText("");
        String token = cfg.path("token").asText("");
        if (apiUrl.isEmpty() || token.isEmpty()) {
            return Mono.just(Map.<String, Object>of("sessionId", "", "error", "API 地址或 Token 为空"));
        }
        try {
            validateApiUrl(apiUrl);
        } catch (IllegalArgumentException e) {
            return Mono.just(Map.<String, Object>of("sessionId", "", "error", e.getMessage()));
        }
        if (!syncRunning.compareAndSet(false, true)) {
            return Mono.just(Map.<String, Object>of(
                "sessionId", "", "error", "已有同步任务正在执行，请等待其结束"));
        }
        evictStaleSessions();
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        SyncStatus status = new SyncStatus();
        syncSessions.put(sessionId, status);
        doSyncAsync(apiUrl, token, policyName, sessionId, status);
        return Mono.just(Map.<String, Object>of("sessionId", sessionId));
    }

    // ─── 异步同步逻辑 ────────────────────────────────────────────────

    private void doSyncAsync(String apiUrl, String token, String policyName,
                              String sessionId, SyncStatus status) {
        Mono.fromCallable(() -> {
            final String base = apiUrl.endsWith("/")
                ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
            append(status, "开始同步");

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
                append(status, "获取现有附件失败: " + describeThrowable(e));
                append(status, "同步终止");
                status.done = true;
                return null;
            }
            if (existing == null) existing = new HashSet<>();

            int synced = 0, skipped = 0, failed = 0;
            boolean forwardSyncCompleted = false;
            String syncError = null;
            Set<String> imageBedUrls = new HashSet<>();

            try {
                for (int page = 1; ; page++) {
                    // 不带 role 参数：API Token 的身份被服务端强制为普通用户，
                    // 任何 role 值都会进入「总图库」模式并返回 400「仅管理员可查看总图库」；
                    // 显式 scope=mine 固定为个人图库（Token 所属用户名下的图片）。
                    String reqUrl = base + "/api/images?page=" + page
                        + "&limit=" + PAGE_SIZE + "&sort_by=created_at&sort_order=desc&scope=mine";
                    ResponseEntity<String> resp;
                    try {
                        resp = WEB_CLIENT.get()
                            .uri(reqUrl)
                            .header("Authorization", "oneimg_token=" + token)
                            .exchangeToMono(clientResponse -> clientResponse.toEntity(String.class))
                            .block(Duration.ofSeconds(30));
                        if (resp == null) {
                            syncError = "请求超时（30s）";
                            break;
                        }
                    } catch (Exception e) {
                        log.error("[oneimg] 同步请求图床 API 异常", e);
                        syncError = "请求失败: " + describeThrowable(e);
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

                    // 用 path()：缺 code 字段时 asInt(0) 会给出 0 并落到下面的错误分支，
                    // 直接用 get().asInt() 会 NPE，日志变成看不出原因的「同步异常: null」
                    if (root.path("code").asInt(0) != 200) {
                        syncError = root.path("message").asText("未知错误");
                        break;
                    }

                    JsonNode data = root.path("data");
                    JsonNode imgs = data.path("images");
                    if (!imgs.isArray()) {
                        // 结构异常不能当成「翻到底了」：那样 imageBedUrls 会是空的，
                        // 反向清理会把本策略下的所有附件判成失效并删掉
                        syncError = "图床响应缺少 data.images 数组";
                        break;
                    }
                    if (imgs.isEmpty()) {
                        forwardSyncCompleted = true;
                        break;
                    }

                    for (JsonNode img : imgs) {
                        String url = normalizeUrl(base, img.path("url").asText(""));
                        if (url.isEmpty()) {
                            failed++;
                            append(status, "失败: 图床返回的图片缺少 url，已跳过");
                            continue;
                        }
                        imageBedUrls.add(url);

                        String name = img.path("filename").asText(url);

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
                            String mime = img.path("mimeType").asText("");
                            if (mime.isBlank()) {
                                mime = img.path("mime_type").asText("");
                            }
                            // 未知格式落到 octet-stream，不写死 image/png，避免误导 Halo 与主题
                            sp.setMediaType(mime.isBlank()
                                ? MediaType.APPLICATION_OCTET_STREAM.toString() : mime);
                            sp.setSize(img.path("file_size").asLong(0));
                            sp.setPolicyName(policyName);
                            att.setSpec(sp);
                            var st = new Attachment.AttachmentStatus();
                            st.setPermalink(url);
                            att.setStatus(st);

                            client.create(att).block();
                            existing.add(url);
                            synced++;
                            append(status, "成功: " + name);
                        } catch (Exception e) {
                            failed++;
                            append(status, "失败: " + name + " — " + describeThrowable(e));
                        }
                    }

                    // 优先用服务端返回的 total_pages 判断结束；
                    // 「本页不满一页」只在缺失 total_pages 时兜底，否则服务端一旦降低每页条数会误判完成、
                    // 进而触发反向清理删掉真实存在的附件
                    int totalPages = data.path("total_pages").asInt(0);
                    if (totalPages > 0 ? page >= totalPages : imgs.size() < PAGE_SIZE) {
                        forwardSyncCompleted = true;
                        break;
                    }
                }
            } catch (Exception e) {
                syncError = "同步异常: " + describeThrowable(e);
            }

            // ─── 有错误时直接输出失败 ──────────────────────────────────
            if (syncError != null) {
                append(status, "失败 — " + syncError);
                status.done = true;
                return null;
            }

            String fwdSummary = "成功 " + synced + " 张，跳过 " + skipped + " 张，失败 " + failed + " 张";
            append(status, "正向同步完成 — " + fwdSummary);

            // ─── 反向清理：删除 Halo 中图床已不存在的附件 ────────────────
            int cleaned = 0;
            if (forwardSyncCompleted && imageBedUrls.isEmpty()) {
                // 一个 URL 都没拿到就清理等于「把附件全部判为失效」，宁可留下失效记录也不能清空
                append(status, "图床未返回任何图片，跳过反向清理");
            } else if (forwardSyncCompleted) {
                append(status, "开始反向清理：检查失效附件");
                try {
                    List<Attachment> oneimgAttachments = client
                        .listAll(Attachment.class, new ListOptions(), Sort.unsorted())
                        .filter(a -> a.getSpec() != null
                            && policyName.equals(a.getSpec().getPolicyName()))
                        .collectList()
                        .block();
                    if (oneimgAttachments != null) {
                        for (Attachment att : oneimgAttachments) {
                            String permalink = att.getStatus() != null
                                ? att.getStatus().getPermalink() : null;
                            if (permalink == null || permalink.isEmpty()) continue;
                            // 历史附件可能存的是相对路径，归一化后再比，避免把仍存在的图片误判为已删除
                            if (imageBedUrls.contains(normalizeUrl(base, permalink))) continue;

                            String attName = att.getMetadata() != null
                                ? att.getMetadata().getName() : null;
                            String displayName = att.getSpec() != null
                                ? att.getSpec().getDisplayName() : null;
                            try {
                                if (attName != null) {
                                    Attachment toDelete =
                                        client.fetch(Attachment.class, attName).block();
                                    if (toDelete != null) {
                                        client.delete(toDelete).block();
                                    }
                                }
                                cleaned++;
                                append(status,
                                    "清理: " + (displayName != null ? displayName : permalink));
                            } catch (Exception e) {
                                append(status,
                                    "清理失败: " + (displayName != null ? displayName : permalink)
                                        + " — " + describeThrowable(e));
                            }
                        }
                    }
                } catch (Exception e) {
                    append(status, "反向清理异常: " + describeThrowable(e));
                }
            } else {
                append(status, "正向同步未完整完成，跳过反向清理");
            }

            String totalSummary = fwdSummary + "，清理 " + cleaned + " 条失效附件";
            append(status, "完成 — " + totalSummary);

            status.done = true;
            return null;
        })
            .subscribeOn(Schedulers.boundedElastic())
            // 任何终止路径（正常完成、异常、取消）都必须释放单飞标记，否则后续同步永远被拒
            .doFinally(signal -> syncRunning.set(false))
            .subscribe(
                null,
                err -> {
                    log.error("[oneimg] 同步异步执行失败", err);
                    append(status, "内部错误 — " + describeThrowable(err));
                    status.done = true;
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

        String currentLog = status.logText();
        boolean isDone = status.done;

        // 完成，返回最终日志并移除会话
        if (isDone) {
            syncSessions.remove(sessionId);
        }

        return Map.of("log", currentLog, "done", isDone);
    }

    // ─── 辅助方法 ────────────────────────────────────────────────────

    private void append(SyncStatus status, String msg) {
        status.append("[" + LocalDateTime.now().format(TIME_FORMAT) + "] " + msg + "\n");
    }

    /** 图床返回相对路径（/uploads/...）需补成绝对 URL；正向导入与反向清理必须走同一个函数归一化 */
    static String normalizeUrl(String base, String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        if (url.regionMatches(true, 0, "http://", 0, 7)
            || url.regionMatches(true, 0, "https://", 0, 8)) {
            return url;
        }
        return base + (url.startsWith("/") ? url : "/" + url);
    }

    /** 异常文案：message 为空时用异常类型名，避免日志里出现「失败: null」 */
    private static String describeThrowable(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String msg = e.getMessage();
        return msg != null && !msg.isBlank() ? msg : e.getClass().getSimpleName();
    }

    /** 从错误响应体中提取可读原因（统一信封 {code,message}） */
    private static String describeApiError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            String msg = root.path("message").asText("");
            if (!msg.isBlank()) {
                return "（" + msg + "）";
            }
        } catch (Exception ignored) {
            // 服务端可能直接返回 HTML 错误页，解析失败时按原文截断
        }
        return body.length() > 200 ? "（" + body.substring(0, 200) + "...）" : "（" + body + "）";
    }

    /** 惰性清理超过 TTL 的过期会话 */
    private void evictStaleSessions() {
        long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(SESSION_TTL_MINUTES);
        syncSessions.entrySet().removeIf(entry -> entry.getValue().lastAccess < cutoff);
        // 上限保护：一次可能积压多个，逐个淘汰最旧的会话直到回到上限
        while (syncSessions.size() > MAX_SESSIONS) {
            var oldest = syncSessions.entrySet().stream()
                .min((a, b) -> Long.compare(a.getValue().lastAccess, b.getValue().lastAccess))
                .orElse(null);
            if (oldest == null) {
                break;
            }
            syncSessions.remove(oldest.getKey());
        }
    }

}

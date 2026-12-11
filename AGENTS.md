# AGENTS.md

面向 AI 协作者的开发约定。动手前先读「0. 硬规则」「3. 注释规范」「5. 架构契约」，再读改动范围对应的小节；人类协作流程见 [CONTRIBUTING.md](./CONTRIBUTING.md)。

## 0. 硬规则

1. **禁止修改版本号**：`build.gradle` 的 `version` 与 `src/main/resources/plugin.yaml` 的 `spec.version` 由维护者按发布节奏手工提升，AI 不得改动，也不得顺手「对齐」成别的值。两处必须保持一致。
2. **不私自 commit / push**：只有用户明确说「提交」「推送」时才执行，且分开执行、先列改动范围。禁止 force push，禁止 amend / rebase 已推送的提交。
3. **改完必须跑通 `./gradlew build`**：它会先 `npm run build`（`ui/`）再打包；只改 Java 时至少跑 `./gradlew compileJava`。改了 `ui/src` 必须让 `src/main/resources/console/*` 与 `ui/dist/*` 一起更新（两份都是入库产物）。
4. **先读后改**：改前读当前内容与调用方；跨文件契约（存储策略表单字段、图床 API 参数、错误语义、产物目录）必须同步改齐。
5. **注释按「3. 注释规范」**：只描述「当前代码为什么是这样」，不写日期、不写「发现问题 → 修复」的过程叙事。
6. **口径不确定先问用户**：业务语义（同步范围、自动压缩、删除联动）、默认值、对外错误文案、权限边界，决定权在用户，不在 AI。

## 1. 快速上手

初春图床（oneimg）Halo 存储插件（`plugin-oneimg`）：把 Halo 附件上传转发到自建图床，并提供「同步」标签页把图床已有图片导入 Halo 附件库（含反向清理）。

技术栈：Java 21 + Spring WebFlux（插件跑在 Halo 的 JVM 内）+ Vue 3 / TypeScript / Vite（控制台 IIFE 产物）。最低 Halo 版本见 `plugin.yaml` 的 `requires`（当前 `>=2.25.0`），Gradle wrapper 为 **9.5.0**，Java toolchain 21。

| 命令 | 作用 |
| --- | --- |
| `./gradlew clean build` | 完整构建：`ui/` 执行 `npm run build` → 复制到 `src/main/resources/console/` → 打包 `build/libs/plugin-oneimg-<version>.jar` |
| `./gradlew compileJava` | 只编译后端，改 Java 时快速验证 |
| `./gradlew haloServer` | 用 DevTools 起本地 Halo（需 Docker），默认 <http://localhost:8090/console>，账号 `admin` / `admin` |
| `./gradlew reloadPlugin` / `watch` | 把当前代码热加载进本地 Halo / 监听变更自动重载 |
| `pnpm --dir ui install` | 安装控制台前端依赖（`build.gradle` 调用的是 `npm run build`，npm / pnpm 安装均可） |
| `pnpm --dir ui build` | 只构建控制台 UI，产物输出 `ui/dist/` |

本机 JDK 不是 21 时给命令加 `JAVA_HOME=<jdk21路径>`；wrapper 首次运行需要下载 Gradle 发行包。

## 2. 目录结构速览

- `src/main/java/io/github/alonenannan/oneimg/`
  - `OneImgPlugin.java` — 插件生命周期（`BasePlugin`），仅打日志
  - `OneImgAttachmentHandler.java` — `AttachmentHandler` 实现：上传（含本地预检）、删除、`getPermalink` / `getThumbnailLinks` / `getSharedURL`
  - `OneImgSyncEndpoint.java` — 同步接口（`RouterFunction`）+ 内存会话与反向清理
  - `OneImgUtils.java` — `validateApiUrl()`：仅 HTTPS + 拒绝内网/回环地址
- `src/main/resources/`
  - `plugin.yaml` — 清单，**`spec.version` 禁止修改**；`configMapName: oneimg-configmap`、`settingName: oneimg-sync-v2`
  - `extensions/policy-template.yaml` — `PolicyTemplate(oneimg)` + 存储策略表单 `Setting(oneimg-policy-setting)`，表单组固定 `group: default`
  - `extensions/settings.yaml` — 插件设置 `Setting(oneimg-sync-v2)`，当前 `forms: []` 仅占位
  - `console/main.js`、`console/style.css` — 控制台产物，**入库**，由构建生成
  - `logo.png`
- `ui/` — 控制台前端工程：`src/index.ts`（`definePlugin` + `plugin:self:tabs:create` 注册「同步」标签页）、`src/SyncView.vue`（同步 UI 与轮询）
- `ui/dist/`、`ui/node_modules/` — 产物与依赖，**当前都在 git 跟踪范围内**（见「6. 常见坑」）
- `screenshot/` — README 用图
- `.github/workflows/` — `ci.yaml`（构建并发布 Release）、`cd.yaml`（同步应用商店），说明见 `.github/workflows.md`
- `scripts/check-version-bump.mjs` — CI 用的版本检测与两处版本一致性校验

## 3. 注释规范

只写「当前代码为什么是这样」。注释用来解释约束、坑位与反直觉因果，不复述代码。

**不写**：日期与阶段标注；过程叙事（「原先…后来改成…」「修复了…」）；对语句的翻译（`// 设置状态` 跟在 `setStatus(...)` 上方）；同一信息多处重复。

**必须写**：同步点（改这里还要改哪里）；防错警告（「不能用 A，因为会 B」并说明后果）；平台契约（图床 MIME 一致性校验、`role` 参数触发总图库、列表键名 `mimeType`）；阈值来源（1600 万像素 / 8192 px 是服务端常量）。

**格式**：中文；单行够用不写块注释；块注释超过 6 行需有明确理由（结构契约、多步约定）；改代码时顺手修掉被改处的过时注释。

## 4. 提交规范

- 格式 `<type>: <中文描述> (#N)`：issue 编号写在括号里，多个用空格分隔（如 `(#17 #19)`）；复杂改动在正文用 `-` 逐项列出。`type` 取值：

  | type | 用途 |
  | --- | --- |
  | `feat` | 新功能，以及新增设置项 / 交互 / 页面 |
  | `fix` | 修复缺陷 |
  | `perf` | 性能优化（外观与行为不变） |
  | `refactor` | 重构（外部行为不变） |
  | `style` | 界面视觉表现调整（布局、间距、配色、动效）；批量格式化也归此类 |
  | `docs` | 文档（README / AGENTS / CONTRIBUTING 等） |
  | `build` | 构建脚本、依赖、打包 |
  | `ci` | CI / 工作流配置 |
  | `chore` | 杂项（版本号、目录调整等） |
  | `revert` | 回滚既有提交 |

- 类型按「这次交付的主体」选：一次提交只表达一件事；既修缺陷又加能力时按主体归类。
- 提交信息只描述该提交相对上一个提交的交付差异，不写开发过程叙述。
- 提交前用 `git status --short` 逐项核对：不得带入 `build/`、`ui/dist/` 的无关变化、`node_modules` 变更、`*.log`、`screenshot` 临时文件；`gradle/wrapper/gradle-wrapper.*` 必须保留。
- 版本号改动默认不包含在 AI 提交里，除非用户明确要求。

## 5. 架构契约

### 5.1 配置的读取路径

存储策略配置存在 ConfigMap `oneimg-configmap`，按表单分组整包存储：group `default` → key `default` → JSON `{apiUrl, token, bucketId}`。`OneImgAttachmentHandler.readConfig()` 与 `OneImgSyncEndpoint.startSync()` 各自解析该 JSON，字段名必须是表单 `name`（`apiUrl` / `token` / `bucketId`）。

新增 / 修改存储策略字段要同步四处：

1. `extensions/policy-template.yaml` 的表单项（`group: default`）
2. 后端解析处：`OneImgAttachmentHandler.readConfig()` 与 `OneImgSyncEndpoint.startSync()`
3. 使用处：上传请求参数（`images[]` / `bucket_id`）或同步请求
4. `README.md` 的配置项表格

现状注意：表单里的 **`tagId` 已移除**（后端从未读取过该字段）。图床的上传接口**没有** `tags` 参数，标签只能在图片上传成功后另调 `POST /api/images/tag`（`{id, tags: <单个 int>}`）或 `POST /api/images/tags`（`image_ids[]` + `tag_id`）补录；若要恢复标签能力，按这个顺序接线，并处理「图片已上传、标签没打上」的半成功状态。

### 5.2 图床 API 契约（服务端 v4 起更严格）

Base URL 取配置的 `apiUrl`（去掉尾部 `/`），并经 `validateApiUrl()` 校验：**仅允许 HTTPS 公网地址**（拒绝回环 / 内网 / 无法解析的主机），这是 SSRF 边界，不要放宽。

认证：`Authorization: oneimg_token=<token>`（服务端同时接受 `Bearer <token>`）。

| 用途 | 请求 | 关键点 |
| --- | --- | --- |
| 上传 | `POST {base}/api/upload/images`，multipart | 文件字段 `images[]`（服务端另兼容 `file` / `file[]` / `files[]` / `images`）、`bucket_id`；响应 `data.files[]`，单文件项含 `success` / `message` / `error_code` / `url` / `filename` / `file_size` / `mime_type` / `width` / `height` |
| 列表 | `GET {base}/api/images?page=&limit=&sort_by=&sort_order=&scope=` | `limit` 上限 100（超限回落 20）；`sort_by` 仅 `created_at` / `file_size` / `filename`；返回 `data.total` / `data.total_pages` 必须用于判断翻页结束；列表项 MIME 键是 **`mimeType`**（上传响应才是 `mime_type`） |
| 限制 | `GET {base}/api/uploadConfig` | `max_file_size` / `max_image_pixels` / `max_image_dimension` / `allowed_types`（另有 `max_upload_files` / `default_bucket` / `buckets[]` / `tags[]`）；按 `apiUrl+token` 缓存 5 分钟，**四个限制字段全缺时不缓存** |

> 官方文档 <https://www.tr0.cn/oneimgapi/> 与实现有出入：文档写上传字段 `file[]`、认证头 `Bearer <token>`、排序参数 `order_by`，且没有 `scope` 与 `uploadConfig` 的限制字段。实测（2026-12，图床 v4+）当前的 `images[]` + `Authorization: oneimg_token=` + `scope=mine&sort_by=created_at` 都被服务端接受（上传成功返回 webp URL，列表请求返回 200）。**改这三处写法前必须先在同一实例上复测**，否则可能让已部署站点整体传图或同步失败。

三条硬约束：

- **声明的 Content-Type 必须与文件字节一致**。服务端 `ValidateDirectImage` 用魔数嗅探真实格式，与声明 MIME 不一致直接 `ErrUnsupportedFormat`，整个文件失败（历史上写死 `image/png` 会让 JPEG/WebP/GIF 全部失败）。当前实现按魔数识别，识别不出才回落扩展名，最后回落 `application/octet-stream`（服务端视作「未声明」，跳过一致性校验）。
- **列表接口不要带 `role` 参数**。`role` 非空会进入「总图库」模式并要求当前身份是管理员，而 API Token 的身份被服务端强制降为普通用户 → 必得 400「仅管理员可查看总图库」。同步固定 `scope=mine`（token 所属用户名下的图片）。
- **像素上限是服务端源码常量**（单边 8192 px、总像素 1600 万），图床后台改不了；`max_file_size`、`allowed_types` 才可在图床后台调整。

### 5.3 错误语义

Halo 的 `Exceptions.createErrorResponse` 对 `ErrorResponse`（含 `ResponseStatusException`）**短路**：直接用异常自带状态码，`reason` 作为 `detail` 下发；其余异常一律 **500 + `problemDetail.internalServerError`** 通用文案，原始 message 只留在日志里。

因此插件对外错误必须用 `ResponseStatusException`：

- 用户可自行修正的问题（超体积 / 格式不支持 / 像素超限 / 配置缺失）→ **400**；
- 上游异常（图床 4xx/5xx、响应缺字段、解析失败）→ **502**。

不要把仓库里的这层替换回裸 `RuntimeException`，否则前端只剩「服务器内部错误」。预检必须发生在发往图床之前：`upload()` 读完请求体后先 `loadUploadLimits` → `preCheck` → 才 `doUpload`，避免白传整包大文件（Halo 侧的请求体要先读完才能判尺寸，这一步省不掉）。

### 5.4 附件 handler 契约

`shouldHandle()` 以存储策略 `spec.templateName == "oneimg"` 判定。改模板名要同步 `extensions/policy-template.yaml` 的 `metadata.name`、两处 Java 的 `templateName` 判断（`OneImgAttachmentHandler.shouldHandle`、`OneImgSyncEndpoint.startSync`），以及 README 与表单里的模板显示名。

- `upload()`：返回的 `Attachment` 用 **UUID 作 `metadata.name`**（不用 `generateName`），并把图床 URL 写进 `Constant.EXTERNAL_LINK_ANNO_KEY` 注解与 `status.permalink`；`spec.mediaType` 优先取响应 `mime_type`，缺失时用本地嗅探结果。
- `getPermalink()` / `getSharedURL()`：返回外部 URL，让头像等场景能解析；`getThumbnailLinks()` 返回**空的 `Map`**（图床不生成缩略图），不要改成 `Mono.empty()`。
- `delete()`：只删除 Halo 侧记录，**不调用图床删除接口**（图床侧删除需要额外 scope，且属于不可逆操作）。

### 5.5 同步流程

| 接口 | 说明 |
| --- | --- |
| `POST /apis/oneimg.halo.run/v1alpha1/sync/start` | 找到 `oneimg` 策略 → 读配置 → 建会话 → 异步跑，立即返回 `{sessionId}` |
| `GET /apis/oneimg.halo.run/v1alpha1/sync/logs?sessionId=` | 返回 `{log, done, error?}`；`done` 时服务端移除会话 |

- 会话存在 `ConcurrentHashMap`：TTL 30 分钟、上限 10，惰性清理；前端每 1 秒轮询一次日志。
- 同步体在 `Schedulers.boundedElastic()` 上执行，内部使用 `block()`，不要在事件循环线程里复制这段写法。
- 正向：`GET /api/images` 翻页（`limit=50`、`sort_by=created_at`、`sort_order=desc`、`scope=mine`），按 `status.permalink` 跳过已存在项，逐条 `client.create(Attachment)`。
- 反向清理：仅在正向完整跑完（`forwardSyncCompleted`）后执行，删除「策略为 oneimg 且 permalink 不在本次图床结果集」的 Halo 附件。**边界**：`scope=mine` 只能看到 token 所属用户的图片，多用户图床下这等于「按该 token 的可见范围清理」，改成全量同步前必须先解决身份来源。

### 5.6 权限

Halo 把插件自定义 API 默认判给超级管理员，除非显式提供 `role-templates.yaml`。本仓库没有任何权限模板，所以两个同步接口实际只有超管能调用——实测普通账号 `POST /sync/start` 返回 403。代码里的 `ReactiveSecurityContextHolder` 校验只为在安全链放行时给出 401 文案，**不是权限边界**，别把它当成防越权手段。

控制台「同步」标签页由 `plugin:self:tabs:create` 注册在插件详情页，插件详情页本身只对管理员开放，因此不涉及菜单与 RBAC 配置。若将来要把同步开放给编辑等角色，必须同时补 `extensions/roleTemplate*.yaml`（含 `ui-permissions`）与前端按钮的权限判断，别只做一半。

## 6. 常见坑

1. **`src/main/resources/console/*` 与 `ui/dist/*` 都是入库产物**：只改 `ui/src` 而不重新构建并提交这两份，线上仍是旧 UI；两份内容必须来自同一次构建。
2. **`ui/node_modules` 已被 git 跟踪**（`.gitignore` 未排除），`ui/dist` 亦然。提交前务必 `git status --short` 逐项确认，不要把依赖目录的变动带进提交；后续若要清理可用 `git rm -r --cached ui/node_modules`（属仓库决策，先问维护者）。
3. **`build.gradle` 的 `buildFrontend` 调的是 `npm run build`**，而锁文件是 `ui/pnpm-lock.yaml`。用 pnpm 装依赖没问题（`node_modules` 已存在即可），但不要假设构建链路是 pnpm。
4. **版本号两处一致**：`build.gradle` 的 `version` 与 `plugin.yaml` 的 `spec.version`，漏改一处会导致产物名与清单版本不一致。
5. **图床像素上限不可调**：用户传 30MP 原图必然失败，这不是插件缺陷；文案里要提示「请缩小后再上传」，不要试图在服务端放宽。
6. **不要写死图片 MIME**：任何改动都必须保持「声明 MIME = 实际字节」。
7. **WebP 无 JDK ImageIO 解码器**：`readImageDimensions()` 对 WebP 返回 null，预检会自动跳过尺寸项，这是预期行为。
8. **单元测试只覆盖纯函数**（地址校验、图片格式识别、限制解析、URL 归一化），上传与同步仍靠真机冒烟（上传、超限提示、同步、删除）；`./gradlew build` 会连带跑测试，测试不过则构建失败。
9. **不要输出 Token**：日志与异常文案里不得出现 token 原文。
10. **改完必须整包替换**：控制台产物文件名固定为 `main.js` / `style.css`，但内容变化后仍需替换整个插件 JAR 并强刷浏览器缓存（Cmd/Ctrl + Shift + R）。

## 7. 发布流程

版本号是唯一的发版开关：把 `plugin.yaml` 的 `spec.version` 与 `build.gradle` 的 `version` 同时提升并推送到 `main`，CI 自动构建、打 tag、发 GitHub Release，CD 再把包同步到 Halo 应用商店。细节见 [`.github/workflows.md`](./.github/workflows.md)。

- 两处版本号必须相同，`scripts/check-version-bump.mjs` 会校验；不一致时 CI 直接失败，不会产出「文件名与清单版本对不上」的包
- tag 固定为 `v<version>`；同名 tag 已指向别的提交时失败（版本号不可复用，已发布的版本不重发）
- 产物只有 JAR，`plugin.yaml`、`console/*`、`logo.png` 都在包内，不单独上传
- 手动触发 `ci.yaml` 只能重新发布**当前**版本，它不会修改仓库版本号；发新版本必须走「改版本号 → push」
- 首次上架前若只想发 Release 不上架，把 `sync-halo` 设为 `false`（向 Release 说明注入 `skip-halo-sync` 标记，CD 见到即跳过）
- 日常 push 若未提升版本则不做构建校验，改动是否可编译以本地 `./gradlew build` 为准

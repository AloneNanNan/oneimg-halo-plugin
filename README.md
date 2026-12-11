# 初春图床 Halo 插件

将[初春图床（oneimg）](https://github.com/onexru/oneimg)集成到 Halo 2.x，支持附件上传与一键同步。

## 关于初春图床

[初春图床](https://github.com/onexru/oneimg) 是一个基于 Go + Vue 3 的现代化图床管理系统，支持本地/S3/WebDAV/FTP 等多种存储后端，上传图片自动转 WebP，提供 POW 安全验证、剪贴板粘贴上传、数据仪表板等功能，可通过 Docker Compose 一键部署。

## 功能

- **附件上传** — Halo 中上传的图片自动存储到初春图床
- **附件删除** — Halo 中删除附件不联动图床，仅删除 Halo 侧记录
- **一键同步清理** — 将初春图床中已有图片批量导入 Halo 附件库，实时显示日志，自动跳过已存在图片；同步完成后自动反向清理：对 Halo 中属于初春图床策略的附件，若对应图片在图床中已不存在，则自动删除 Halo 侧的附件记录

![截图](/screenshot/1.png)

## 安装使用

### 系统要求

- **Halo** >= 2.25.0
- **初春图床**：已部署且可访问的[初春图床](https://github.com/onexru/oneimg)实例，需在后台「系统设置」中开启 API 并生成 API Token
- **HTTPS**：图床地址必须使用 HTTPS（插件只允许 HTTPS 调用，避免 Token 明文传输）

### 在线安装（推荐）

1. Halo 应用商店搜索「初春图床」一键安装
2. 启用插件
3. 进入「附件 → 存储策略 → 新增」，模板选择「初春图床」，填写 API 地址、API Token 与存储桶 ID（见下文「配置」）
4. 在「附件」页面上传一张图片，确认图床后台能查到该图片

### 手动安装

1. 前往 [Releases](https://github.com/AloneNanNan/oneimg-halo-plugin/releases) 下载最新版本的插件 JAR
2. 进入「**Halo 后台 → 插件 → 安装**」，上传插件 JAR
3. 启用插件
4. 进入「附件 → 存储策略 → 新增」，模板选择「初春图床」并填写配置（见下文「配置」）

## 插件升级

1. 后台「插件」页面会提示可用更新，点击升级即可
2. 或前往 [Releases](https://github.com/AloneNanNan/oneimg-halo-plugin/releases) 手动下载最新版本的插件 JAR，上传覆盖安装

## 配置

### 1. 存储策略

Halo 后台「附件 → 存储策略 → 新增」选择「初春图床」：

| 配置项 | 说明 | 必填 |
|--------|------|:--:|
| API 地址 | 初春图床部署地址，务必使用 HTTPS | ✅ |
| API Token | 后台生成的 Token | ✅ |
| 存储桶 ID | 目标存储桶，默认 `1` | ✅ |
| 标签 ID | 预留字段，当前版本暂未接入上传请求 | - |

### 2. 同步已有图片

插件详情页「同步」标签页中点击「开始同步」，将初春图床中该 API Token 所属用户名下的图片批量导入 Halo 附件库。已存在的图片自动跳过，日志实时滚动显示；同步完成后会反向清理：Halo 中属于本策略、但图床已不存在的附件记录会被删除。

## 本地开发

> 面向贡献者：欢迎参与开发！贡献流程、自检项与 PR 规范请阅读 [`CONTRIBUTING.md`](./CONTRIBUTING.md)。
>
> 面向 AI 协作者：仓库根目录提供 [`AGENTS.md`](./AGENTS.md)，内含构建命令、目录约定、图床 API 契约、错误语义、注释规范与常见坑，使用 AI 编码工具（Codex / opencode / Cursor 等）前请先阅读。
>
> 环境要求：**Halo >= 2.25.0**、**JDK 21**、**Node.js 18+**、**pnpm**；`./gradlew haloServer` 另需 **Docker**。

```bash
# 克隆项目
git clone https://github.com/AloneNanNan/oneimg-halo-plugin.git
cd oneimg-halo-plugin

# 安装控制台前端依赖
pnpm --dir ui install

# 启动开发环境（需要 Docker）
./gradlew haloServer

# 构建插件（会先构建 ui/ 并复制产物到 src/main/resources/console/）
./gradlew build

# 仅改 Java 时快速验证
./gradlew compileJava
```

产物位于 `build/libs/plugin-oneimg-<version>.jar`。

### 项目结构

```
├── ui/                                  # Vue 3 控制台前端（同步标签页）
│   ├── src/
│   │   ├── index.ts                     # 插件入口，注册 plugin:self:tabs:create 扩展点
│   │   └── SyncView.vue                 # 同步 UI 组件（启动同步 / 轮询日志）
│   └── vite.config.ts                   # IIFE 构建配置，产物输出 ui/dist/
├── src/main/java/io/github/alonenannan/oneimg/
│   ├── OneImgPlugin.java                # 插件生命周期
│   ├── OneImgAttachmentHandler.java     # 上传（含本地预检）/ 删除 / permalink
│   ├── OneImgSyncEndpoint.java          # 同步接口、会话与反向清理
│   └── OneImgUtils.java                 # API 地址校验（HTTPS + 防 SSRF）
├── src/main/resources/
│   ├── plugin.yaml                      # 插件清单（版本号由维护者提升）
│   ├── console/                         # 控制台产物（由构建生成，随代码提交）
│   └── extensions/
│       ├── policy-template.yaml         # 存储策略模板与配置表单
│       └── settings.yaml                # 插件设置（当前为空表单，占位）
└── screenshot/                          # README 截图
```

## 许可证

本项目采用 [GPL-3.0](./LICENSE) 许可证。

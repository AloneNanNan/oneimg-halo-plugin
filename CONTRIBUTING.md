# 贡献指南

感谢你愿意为 **初春图床 Halo 插件（plugin-oneimg）** 贡献代码！本仓库是 Halo 插件，构建分后端（Gradle + Java）与控制台前端（Vue + Vite）两部分，和普通前端项目略有不同。

**两份文档的分工**：本文件写**协作流程**（环境准备、自检、提 PR）；代码库知识——目录约定、图床 API 契约、错误语义、同步边界、注释规范、常见坑——统一维护在根目录 [`AGENTS.md`](./AGENTS.md)，**改代码前请先读对应章节**。

> 面向 AI 协作者：请先读 AGENTS.md 的「硬规则」；AI 不得私自 `commit` / `push`，也不得改动版本号。

## 快速开始

需要 **Halo >= 2.25.0**、**JDK 21**、**Node.js 18+** 与 **pnpm**；用 DevTools 起本地 Halo 还需要 **Docker**，以及一台可访问的[初春图床](https://github.com/onexru/oneimg)实例。

```bash
# 克隆项目（Fork 后请 clone 你自己的仓库）
git clone https://github.com/AloneNanNan/oneimg-halo-plugin.git
cd oneimg-halo-plugin

# 安装控制台前端依赖
pnpm --dir ui install
```

常用命令：

| 命令 | 作用 |
| --- | --- |
| `./gradlew build` | 完整构建：`ui/` 构建 → 复制到 `src/main/resources/console/` → 打包，产物在 `build/libs/` |
| `./gradlew compileJava` | 只编译后端，改 Java 时快速验证 |
| `./gradlew haloServer` | 起本地 Halo（Docker），默认 <http://localhost:8090/console>，账号 `admin` / `admin` |
| `./gradlew reloadPlugin` | 把当前代码热加载进本地 Halo |
| `pnpm --dir ui build` | 只构建控制台 UI，产物输出 `ui/dist/` |
| `pnpm --dir ui dev` | 控制台 UI 的 watch 模式 |

> 产物说明：`src/main/resources/console/`（`main.js` / `style.css`）与 `ui/dist/` 是构建生成但**入库**的文件，改 `ui/src` 后需要跑一次构建并一并提交；`build/` 是本地构建目录，勿提交。本机 JDK 不是 21 时，命令前加 `JAVA_HOME=<jdk21路径>`。

## 本地调试

1. 在初春图床后台「系统设置」开启 API，生成 API Token。
2. `./gradlew haloServer` 启动后，在后台「插件」里启用初春图床插件。
3. 进入「附件 → 存储策略 → 新增」，模板选「初春图床」，填写 API 地址（必须 HTTPS）、API Token、存储桶 ID。
4. 在「附件」页面上传一张图片，确认图床后台能查到该图片、Halo 附件能正常预览。
5. 打开插件详情页的「同步」标签页，点击开始同步，确认日志滚动、已存在图片被跳过。

常见失败对照（日志关键字）：

| 现象 / 日志 | 原因 |
| --- | --- |
| 超出图床单文件上限 | 超过图床 `max_file_size`（默认 10 MB，最多 32 MB），需压缩后再传 |
| 超出图床总像素上限 / 单边超出图床上限 | 图床硬限制（总像素 1600 万、单边 8192 px），原图过大需先缩小；旧版本插件只会显示图床原文「图片像素过多」 |
| 同步日志出现 `HTTP 400` + `仅管理员可查看总图库` | 列表请求带了 `role` 参数，API Token 永远是普通用户身份（旧版本插件的已知问题） |
| 格式不支持 / `ErrUnsupportedFormat` / 不在图床允许的类型内 | 上传声明的 Content-Type 与文件实际格式不一致，或图床 `allowed_types` 不含该格式 |
| `API 凭据无效、已过期或 API 未开启` | Token 失效，或图床后台关闭了 API |

## 提交前自检

CI 只在**版本号提升**时构建发布，日常提交不会做编译校验（流程见 [`.github/workflows.md`](./.github/workflows.md)），所以下面两步必须在本地完成：

```bash
./gradlew clean build     # 后端编译 + 控制台 UI 构建 + 打包，必须通过
git status --short        # 确认没有 build/、node_modules 等无关变动混入
```

改到下列内容时，请额外做一次真机冒烟：

| 改动范围 | 冒烟项 |
| --- | --- |
| 上传链路（`OneImgAttachmentHandler`） | 分别上传 JPEG / PNG，确认都能成功且 Halo 侧预览正常；再传一张 3000 万像素的大图，确认立刻提示「请缩小后再上传」 |
| 存储策略表单 | 新增或改名的字段能在后台保存，后端 `readConfig()` 能读到 |
| 同步（`OneImgSyncEndpoint`） | 「开始同步」能拉完列表、跳过已存在项；图床已删除的图片会触发反向清理 |
| 删除附件 | Halo 侧删除成功，图床侧图片仍保留（预期行为） |
| 错误路径 | 停用图床 API 或填错 Token，确认后台提示的是具体原因，而不是「服务器内部错误」 |

## 提 PR 流程

常规流程：**Fork → 建分支 → 改代码 → 本地自检 → 提交 → 提 PR**。

### 1. 建分支

```bash
git checkout -b feat/xxx        # 新功能
git checkout -b fix/xxx         # 修复
git checkout -b refactor/xxx    # 重构
git checkout -b docs/xxx        # 文档
```

### 2. 提交信息规范

格式：`<type>: <中文描述> (#N)`，关联 issue 编号写在括号里，多个用空格分隔（如 `(#17 #19)`）。

- 常用 `feat`（新功能）/ `fix`（修复）/ `refactor`（重构）/ `perf`（性能）/ `docs`（文档），另有 `style`（视觉调整）/ `build`（构建、依赖）/ `ci`（工作流）/ `chore`（杂项）/ `revert`（回滚）；各类型适用场景见 [AGENTS.md](./AGENTS.md) 的「提交规范」
- 一次提交只做一件事；复杂改动在正文用 `-` 逐项列出
- 只写该提交的交付差异，不写「发现问题 → 修复」的开发过程

示例：

```
fix: 修复 JPEG 图片上传失败 (#1)
fix: 修复同步请求返回 HTTP 400 与附件媒体类型错误 (#1)
```

> 完整规则（含 AI 侧约束）见 AGENTS.md 的「提交规范」。

### 3. PR 描述模板

```markdown
## 改动内容

（这次改了什么，一句话或列表说明）

## 为什么需要

（修复的问题 / 需求背景）

## 验证方式

（本地跑过哪些命令，在哪个 Halo 版本、哪个图床版本上验证过，如何复现验证）

## 是否涉及存储策略字段 / 图床 API 参数 / 错误文案

（改动了 policy-template.yaml、请求参数或对外提示？是的话说明对现有站点与旧版图床的影响）
```

## 其他

- **硬性规定**：不得修改版本号（`build.gradle` 的 `version` 与 `src/main/resources/plugin.yaml` 的 `spec.version`，由维护者按发布节奏统一提升）；不得提交构建目录与无关产物。原因与同步点见 AGENTS.md 的「硬规则」。
- **数据与安全**：涉及 Token、内网地址校验（`validateApiUrl`）、删除与反向清理的改动，请在 PR 描述中写明影响面；不要在日志或异常文案里输出 Token 原文。
- **报 Bug / 提建议**：请在 [Issues](https://github.com/AloneNanNan/oneimg-halo-plugin/issues) 中说明 Halo 版本、插件版本、初春图床版本（v4 起上传校验更严格）、复现步骤与预期结果；能附上 `halo.log` 相关片段最好。
- **使用疑问**：可先查阅 [README](./README.md)。
- **许可证**：本项目基于 [GPL-3.0](./LICENSE) 开源，提交贡献即代表同意代码以 GPL-3.0 协议分发。

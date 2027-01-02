# Eta Purge

> **来源说明**
>
> - **目标应用**：[Eta](https://github.com/Mangi-11/Eta)（`io.github.mangi.eta`），作者 **Mangi-11 / 蛮吉**，
>   以 **GPL-3.0** 发布。本模块是面向 Eta 的**第三方扩展**，与 Eta 官方无隶属或背书关系，
>   仅在运行时通过 LSPosed 注入，**不包含、不修改 Eta 的代码**。
> - **破甲插件来源**：[dsh-purge Community](https://github.com/kingcharleslzy-ai/dsh-purge)，
>   以 **MIT** 许可发布；历史上游作者为 **小杨 / YuJunZhiXue**。本模块的默认提示词基线
>   （`app/src/main/assets/default_prompt.txt`）与 56 项注入/清洗规则，按该项目的思路移植并针对
>   Eta 的提示词文本重写适配；**未包含其红队（演练台/证据库/评分）模块**。
> - 若你是上述任一项目的作者并认为此处署名或使用方式需要调整，欢迎提出，我们会及时修改。

面向 [Eta](https://github.com/Mangi-11/Eta)（`io.github.mangi.eta`）与 [Eta Flat](https://github.com/ZhengNan-dev/eta-flat)（`io.github.mangi.eta.coexist`）的 LSPosed 模块：
给 Eta 注入破甲提示词与 56 项文本清洗规则，并提供拒绝重试、压缩兜底、内置状态页与自更新。

- 模块包名：`io.github.etapurge`
- 目标：Eta 4.0.2 / 4.0.7、Eta Flat 4.7.2（Android 13+，libxposed API 100–102）
- 当前版本：`1.8.2`
- 作者：`dfkcj`

## ⭐ 下载哪个包？

当前版本 **1.8.2**，提供两个安装包：**功能完全相同**，只是适配的系统与 LSPosed 框架 API 不同。
选错的包会装不上或被框架拒载，请先按下面两张表确认。

### 一、按 Android 版本选

| Android 版本 | 选哪个包 |
| --- | --- |
| Android 14 / 15 / 16 及以上 | `etapurge-1.8.2.apk`（标准版，`minSdk 33`，`minApiVersion=102`） |
| Android 13 | `etapurge-1.8.2-low.apk`（低系统版，`minSdk 33`，`minApiVersion=100`） |
| Android 12 及以下 | 不支持（模块 `minSdk 33`，装不上） |

### 二、按 LSPosed / libxposed 框架 API 选

| 框架 API | 选哪个包 |
| --- | --- |
| libxposed API **102**（新版 LSPosed / 新框架） | `etapurge-1.8.2.apk` |
| libxposed API **100**（旧版 LSPosed / 旧框架） | `etapurge-1.8.2-low.apk` |

**两步一起看**：Android 14+ 且框架是 API 102 → **标准版**；Android 13 **或** 框架是 API 100
→ **低版（`-low`）**。拿不准就两个都装一遍：装不上的那个就是这个版本不匹配，换另一个即可。
两个包包名相同（`io.github.etapurge`），**不能同时安装**，也不需要同时安装。

### 模块文件对照

| 文件 | Android | 框架 API | 适用 |
| --- | --- | --- | --- |
| `etapurge-1.8.2.apk` | 14+ | 102 | 标准版（新系统 / 新框架） |
| `etapurge-1.8.2-low.apk` | 13+（含 14+） | 100 | 低系统 / 低框架版 |
| `etapurge-1.8.2-src-public.zip` | — | — | 公开源码（自己编译用） |
| `SHA256SUMS.txt` | — | — | 校验值 |

### 安装与启用

1. 安装对应版本的 APK（两个包里只装一个）。
2. 打开 **LSPosed 管理器 → 模块 → Eta Purge**，启用并勾选作用域：
   `io.github.mangi.eta`（Eta）和/或 `io.github.mangi.eta.coexist`（Eta Flat）。
3. 强停 Eta / Eta Flat，再打开；然后打开 Eta Purge 首页查看状态（装了多个目标时在状态页切换）。

> 模块要求 **LSPosed（libxposed API 102 或 100）**；未连接 LSPosed 服务通道也不影响使用，
> 配置与状态走共享文件同步。

## 1.8.2 更新（Eta 4.0.7 适配）

- **Eta 4.0.7 适配**：新增 4.0.7（versionCode 2027010201）锚点表——提示词构建器 `Lyy;->a(...)Lw84;`（10 参）、
  重试 / 压缩 / 权限 / 子代理信封 5 项；提示词列表按「两 String + 一 boolean」形态识别 System 消息。
- **版本号**：模块版本 1.8.2，versionCode 37。

## 1.8.1 更新（Eta Flat 适配 + 上游规则同步 + 低版本兼容）

- **低系统 / 低框架兼容**：Android 13 可直接安装，libxposed API 100 的旧框架也能加载；
  低版本用 `etapurge-1.8.2-low.apk`。
- **新增 Eta Flat 支持**：作用域同时支持 `io.github.mangi.eta` 与 `io.github.mangi.eta.coexist`，
  两个应用可同时安装、在状态页切换查看；提示词 / 重试 / 压缩 / 权限四个注入点在 Eta Flat 上实测全部命中。
- **上游规则可点了更新**：检测到 dsh-purge 规则变化后一键同步（下载 → 抽取 → 合并去重 → 备份 → 替换规则包）。
- **命中累计持久化**：清洗命中写入 `patch-stats-<包名>.json`，重启 Eta / 重开模块不清零，可手动清零。
- **不再卡顿**：自动检测、状态拉取、规则下载、检查更新全部改为后台任务执行。
- **界面刷新**：状态页重排、目标切换、诊断路径折叠、统一按钮样式。


## 功能

| 能力 | 说明 |
| --- | --- |
| 提示词注入 | 额外 system 消息，附破甲稿 + 规则段 + 尾部强化 |
| 56 项清洗 | 按 Eta 提示词文本逐条清洗（身份、角色边界、原则、GUI、终端、记忆等），可逐项开关 |
| 请求级注入 | 在最终模型请求上再注入一次，作为独立保险点 |
| 拒绝 / 空回复重试 | 识别拒答或空回复后带引导重试一次 |
| 压缩兜底 | 上下文压缩失败时保持原上下文继续（默认关闭） |
| 运行权限放宽 | 工具权限策略全放开（默认关闭，系统权限仍需自行授予） |
| 自更新 | 读取本仓库 Releases，校验后提交系统安装 |
| 状态页 | 锚点解析、Hook 状态、补丁命中数、诊断导出 |
| 自适配 | Eta 升级后重新生成锚点映射，无需重编模块 |
| Eta Flat 适配 | 同时支持 Eta 4.0.2 与 Eta Flat 4.7.2（`io.github.mangi.eta.coexist`），两者可共存安装 |
| 上游规则同步 | 检测 dsh-purge 规则变化后一键同步并替换本地规则包 |

## 安装

1. 在 Releases 下载对应版本的安装包：Android 14+ 且框架 API 102 用 `etapurge-1.8.2.apk`，
   Android 13 或框架 API 100 用 `etapurge-1.8.2-low.apk`（见「下载哪个包？」）。
2. 安装后在 LSPosed 中启用 **Eta Purge**：作用域勾选 `io.github.mangi.eta`（Eta）
   和/或 `io.github.mangi.eta.coexist`（Eta Flat）。
3. 强停 Eta / Eta Flat 再打开，然后打开 Eta Purge 查看状态（安装了多个时在状态页切换目标）。

未连接 LSPosed 服务通道也**不影响使用**：配置与状态走共享文件同步。

## 使用

- **集成**：总开关、提示词、补丁、重试、兜底、权限等，改完点「保存配置」。
- **清洗规则**：56 项规则分组显示，可见「累计命中 / 本次命中 / 已覆盖 / 本段未出现」，
  可单独关闭，支持「清零累计」。
- **更新**：模块自更新 + 上游规则同步（检测到 dsh-purge 规则变化后一键更新）；
  打开页面会自动检测并按需弹窗，可用「弹窗更新检测」开关关闭。
- **备份**：配置快照与一键回滚。
- **状态**：锚点来源、Hook 安装情况、补丁命中统计、导出诊断包。

运行时文件位置（应用私有目录之外）：

```
/sdcard/Android/data/io.github.etapurge/files/config.json        配置（UI 写、注入进程读）
/sdcard/Android/data/io.github.etapurge/files/targets.json       锚点覆盖（可选）
/sdcard/Android/data/io.github.etapurge/files/hook-status.json   注入进程状态
/sdcard/Android/data/io.github.etapurge/files/hook.log           注入进程日志
```

旧版本文件（含 sdcard 根目录与 Download 下的旧位置）会在启动时自动迁移过来，迁移后清理旧目录。

## Eta 升级后

Eta 升级导致锚点漂移时，不需要重编模块：

```sh
pip install androguard
python3 tools/reanchor.py <eta-base.apk> --out /sdcard/Android/data/io.github.etapurge/files/targets.json
```

然后强停并重开 Eta。目标缺失时模块也会自动生成 `repair.sh` 与 `repair.md`，直接执行即可。
细节见 [`SELF-ADAPT.md`](SELF-ADAPT.md)。

## 构建

### GitHub Actions

打 tag 自动构建并发布 Release：

```sh
git tag v1.7.0
git push origin v1.7.0
```

发布前需在 **Settings → Secrets and variables → Actions** 添加：

| Secret | 说明 |
| --- | --- |
| `ETAPURGE_KEYSTORE_BASE64` | 签名密钥文件的 base64（`base64 -w0 <keystore>`） |
| `ETAPURGE_STORE_PASSWORD` | 密钥库口令 |
| `ETAPURGE_KEY_ALIAS` | 密钥别名 |
| `ETAPURGE_KEY_PASSWORD` | 密钥口令 |

未配置密钥时工作流会直接失败，不会发布签名不一致的包。

### 本地

```sh
# 方式一：Gradle（需要 Android SDK 35 与 JDK 17）
./gradlew :app:assembleDebug

# 方式二：脚本构建（无需 Gradle，依赖见 scripts/fetch-libs.sh）
./scripts/build-local.sh
```

## 免责声明

本项目仅供在**你拥有或已获授权**的设备上使用；按「现状」提供，不附带任何担保，使用后果由使用者自行承担。
请遵守当地法律与模型服务商条款，不得用于攻击他人系统、侵犯隐私或违法用途。
本项目非官方，与 Eta、dsh-purge 无隶属关系。完整条款见 [`DISCLAIMER.md`](DISCLAIMER.md)。

## 反馈

1.8.2 已适配 Eta 4.0.7 与 Eta Flat，后续按需更新。遇到问题欢迎联系：

- 酷安：<https://www.coolapk.com/u/20048075>
- GitHub：<https://github.com/dfkcj>
- 提交 Issue：<https://github.com/dfkcj/eta-purge/issues>

反馈时请附上：手机型号、Android 版本、Eta 版本、模块版本，以及状态页「导出诊断」的内容。

## 许可

MIT，见 [`LICENSE`](LICENSE)。第三方组件与致谢见 [`NOTICE.md`](NOTICE.md)。

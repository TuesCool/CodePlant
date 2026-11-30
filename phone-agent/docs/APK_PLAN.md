# 网页端转安卓 APK：框架、任务拆解与推进计划

Nov 30, 2026 · @ZHEN LEI

## 结论与路线选择

不要另起新工程，把现有的 `android-portal` 扩成唯一的主 App。网页打包进 APK，GitHub 自动生成签名安装包，App 内点一下更新。本文依据 [TuesCool/CodePlant](https://github.com/TuesCool/CodePlant) 的提交 `466b8fa`，只做了阅读，没有编译或真机运行。

“一步到位”先做到使用体验：一个图标，不开浏览器，不为看界面连服务器。后台 `pi-server` 暂时仍在手机 Termux 里运行。原因是它依赖的 Pi 要求 Node 22.19 以上，而 [nodejs-mobile](https://github.com/nodejs-mobile/nodejs-mobile/releases) 的最新发布是 Node 18.20.4。

| 路线 | 做法 | 工作量 | 结论 |
| --- | --- | --- | --- |
| A | 现有 Kotlin 工程加 WebView，网页打进安装包 | 小 | 推荐，本文采用 |
| B | 用 Capacitor 等框架重新套壳，再迁入无障碍等原生代码 | 中 | 收益不大 |
| C | 用 Jetpack Compose 重写全部界面 | 大 | 以后按页考虑 |
| D | 去掉 Termux，把 Agent 放进 APK 或用 Kotlin 重写 | 很大 | 本期结束后评估 |

开工前先处理三个问题：

1. **接口基本没有校验。** 只有 `/api/bridge/*` 检查令牌，且令牌为空时放行；执行指令、审批确认等接口谁连得上谁能调。
2. **手机控制令牌是公开的。** `codeplant-dev-token` 写死在公开仓库里，手机上其他应用拿它就能调用控屏端口。
3. **安装包没有固定签名。** 云端编的是 debug 包，每次新机器通常生成新密钥，覆盖更新会失败。

如果你现在让 `pi-server` 监听 `0.0.0.0`，并把端口开放到公网，请立刻关掉。另外，之前那份个人 Agent 文档建议用 Hermes 做中枢，写那份时我没看过这个仓库。你已基于 `pi-agent-core` 自建了中枢，建议继续用它。

## 现状与目标流程

新流程里，服务器只用来让 AI 写代码，手机只用来安装和验收。服务器不再需要对外开端口。

&#91;embedded content: 目标流程：从推送代码到手机验收\]

| 环节 | 现在 | 目标 |
| --- | --- | --- |
| 看界面 | 用 Termux 远程连服务器，再打开 IP 端口 | 打开在线预览页，或直接打开 App |
| 拿新版本 | AI 推送后，自己再去拉取和启动 | 推送后自动打包，App 提示更新 |
| 查报错 | 翻服务器终端 | App 内的诊断与日志页，一键复制给 AI |
| 真机控屏 | 需要手机和后台连得上 | 后台就在手机本机，只监听 `127.0.0.1` |

手机控屏服务只监听本机的 18788 端口。远程服务器上的 `pi-server` 不搭隧道就控制不了手机，也不建议搭。

调试按改动类型分三层，前两层都不必连服务器看端口：

| 改了什么 | 怎么验证 | 是否需要装新 APK |
| --- | --- | --- |
| 界面 | 在线预览页加模拟数据，可附自动截图 | 看效果不需要，定稿后随版本发布 |
| 后台逻辑 | 云端做类型检查和测试，手机点“更新后台” | 不需要，接口版本变了才需要 |
| 控屏、通知、权限 | 装测试版，真机走一遍 | 需要 |

## 目标架构与项目框架

手机上留两个程序：App 管界面、权限、控屏和更新，Termux 里的 `pi-server` 管模型、记忆和任务。

&#91;embedded content: 目标架构：手机内的两个程序与外部依赖\]

| 模块 | 位置（`phone-agent/` 下） | 职责 | 本期改动 |
| --- | --- | --- | --- |
| 界面 | `web/` | 页面、组件、调用接口 | 新建，逐页替换旧页面 |
| App 壳 | `android-portal` 的 `ui/` | WebView、原生桥、权限引导 | 新增 |
| 更新 | `android-portal` 的 `update/` | 查版本、下载、校验、安装 | 新增 |
| 后台管理 | `android-portal` 的 `runtime/` | 启动、停止、更新 `pi-server` | 新增 |
| 控屏与通知 | `accessibility/`、`service/`、`shell/`、`notification/` | 读屏、点击、收通知 | 换随机令牌，回调带鉴权 |
| 智能体后台 | `pi-server/` | 模型、记忆、任务、接口 | 加鉴权和版本接口 |
| 接口约定 | `shared/api.md` | 路径、字段、接口版本 | 新建 |

目录按下面的样子整理，`applicationId` 保持 `com.codeplant.portal` 不变：

```text
CodePlant/
├── .github/workflows/build-portal-apk.yml   # 改写：签名与发布
└── phone-agent/
    ├── AGENTS.md               # 给 AI 的项目规则
    ├── version.properties      # 唯一版本来源
    ├── shared/api.md
    ├── scripts/server.sh       # 后台 start / stop / update
    ├── web/                    # Vite + Vue 3 + TypeScript
    ├── android-portal/app/src/main/kotlin/com/codeplant/portal/
    │   ├── ui/  update/  runtime/                  # 新增
    │   └── accessibility/  service/  shell/  notification/
    ├── pi-server/
    └── docs/TASKS.md           # 任务看板
```

### 页面怎么连后台

页面从安装包加载，数据请求发到本机后台，后台没启动时 App 仍能打开并显示诊断。用 Android 官方的 [WebViewAssetLoader](https://developer.android.com/guide/webapps/load-local-content) 加载，不用 `file://`。

| 项目 | 做法 |
| --- | --- |
| 后台地址 | 设置页可改，默认 `http://127.0.0.1:8787` |
| 鉴权 | App 生成后台令牌和控屏令牌，一键写入 `.env`，失败时手动复制 |
| 实时消息 | `EventSource` 带不了请求头，改用 `fetch` 流式读取 |
| 启动后台 | [Termux RUN\_COMMAND](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent) 调 `server.sh` |
| 版本兼容 | 新增 `/api/version`，返回接口版本；不兼容时提示更新哪一端 |

RUN\_COMMAND 要先在 `~/.termux/termux.properties` 写入 `allow-external-apps=true`，再给 App 授予运行命令权限。

页面能否直接请求本机 `http` 地址，我没有真机验证，所以它是第一个要做的试验。先试让内置页面走 `http`（`setHttpAllowed(true)`），后台只放行这一个来源。不通就改为由原生桥代发请求；`shouldInterceptRequest` 拿不到 POST 请求体，不能拿它做代理。

## APK 内更新到最新版本

App 自己从 GitHub Releases 查版本、下载、校验，再调系统安装器。你首次授权一次，之后按系统提示确认；不要指望静默安装。

| 通道 | 什么时候生成 | App 读取的地址（仓库地址之后） |
| --- | --- | --- |
| 测试版 | 每次推送到 `main` | `/releases/download/beta/latest.json` |
| 正式版 | 你手动推送 `v` 开头的标签 | `/releases/latest/download/latest.json` |

正式地址用的是 GitHub 的[最新版下载链接](https://docs.github.com/en/enterprise-server@3.17/repositories/releasing-projects-on-github/linking-to-releases)，[预发布和草稿不算最新版](https://docs.github.com/en/rest/releases/releases)。公开仓库下载不需要登录，所以 App 里不放任何 GitHub 令牌。

`latest.json` 由流水线生成，字段如下：

```json
{
  "versionCode": 131,
  "versionName": "0.5.0-beta.31",
  "apkUrl": "https://github.com/TuesCool/CodePlant/releases/download/beta/codeplant.apk",
  "sha256": "<安装包的 SHA-256>",
  "minServerApi": 1,
  "serverRef": "<对应的提交号>",
  "notes": "本次改动说明"
}
```

### 更新步骤

1. 启动时和手动点击时读取 `latest.json`，`versionCode` 更大才提示。
2. 下载到 `cacheDir`，显示进度，失败可重试。
3. 校验 SHA-256、包名、签名证书与已装版本一致，任一不符就删除。
4. 清单声明 `REQUEST_INSTALL_PACKAGES`；若 `canRequestPackageInstalls()` 为否，跳到“安装未知应用”设置。
5. 用 [PackageInstaller](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams) 会话安装，收到“等待用户操作”状态就弹出系统确认。
6. 收到 `MY_PACKAGE_REPLACED` 后恢复前台服务，检查无障碍和通知权限。
7. 比对后台版本与 `serverRef`，不一致就提示“更新后台”。

### 后台怎么跟着更新

`server.sh update <提交号>` 依次执行拉取、切换、`npm ci`、重启，任一步失败就停下并把日志交给 App。

先把数据目录挪出仓库。现在 `data/preferences.md` 被 Git 跟踪，后台又会改写它，切换版本可能失败，个人内容也可能被提交到公开仓库。把 `DATA_DIR` 设成仓库外的绝对路径即可。

### 失败情况

| 情况 | App 怎么处理 |
| --- | --- |
| GitHub 下载慢或失败 | 重试；设置里可填镜像地址，签名校验照做 |
| 测试版正在重新发布，暂时找不到 | 提示稍后再试 |
| 校验不符 | 删除文件，显示哪一项不符 |
| 想回退旧版 | 系统不让降级覆盖；用旧代码发一个号更大的版本 |
| 更新后无障碍被关 | 引导页提示重新打开（HyperOS 是否如此待真机确认） |

## 自动构建与发布流水线

固定一把发布密钥，再让 GitHub Actions 每次推送后自动发安装包。Android 只允许[同一证书签名](https://developer.android.com/studio/publish/app-signing)的包覆盖更新。

### 一次性准备密钥

这一步你自己做，不交给 AI。在电脑或 Termux（`pkg install openjdk-17 gh`，再 `gh auth login`）里执行：

```bash
cd ~    # 不要在仓库目录里生成
keytool -genkeypair -v -keystore codeplant-release.jks -alias codeplant \
  -keyalg RSA -keysize 2048 -validity 10000
base64 -w 0 codeplant-release.jks > ks.b64
gh secret set KEYSTORE_BASE64 --repo TuesCool/CodePlant < ks.b64
gh secret set KEYSTORE_PASSWORD --repo TuesCool/CodePlant   # 按提示输入密码
rm ks.b64
```

密钥文件和密码至少备份两处，丢了就无法再给已装的 App 更新。在 `.gitignore` 里加上 `*.jks`。

### 版本与签名配置

`phone-agent/version.properties` 只写一行 `versionName=0.5.0`，`versionCode` 由流水线按运行序号自动递增。改流水线文件名会让序号重新计数，所以沿用原文件名。`app/build.gradle.kts` 的 `android {}` 里改成：

```kotlin
defaultConfig {
    // applicationId、minSdk、targetSdk 保持原样
    versionCode = (System.getenv("VERSION_CODE") ?: "4").toInt()
    versionName = System.getenv("VERSION_NAME") ?: "0.5.0-dev"
}
signingConfigs {
    create("release") {
        System.getenv("KEYSTORE_PATH")?.let { path ->
            storeFile = file(path)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }
}
buildTypes {
    release {
        signingConfig = signingConfigs.getByName("release")
        // 原有的混淆配置保持原样
    }
}
```

### 流水线文件

用下面内容整体替换 `.github/workflows/build-portal-apk.yml`。其中的脚本我用模拟目录试跑过；安卓编译和真正的发布没有跑过。

```yaml
name: Build and release CodePlant APK
on:
  push:
    branches: [main]
    tags: ["v*"]
    paths: ["phone-agent/**", ".github/workflows/build-portal-apk.yml"]
  workflow_dispatch:
permissions:
  contents: write
concurrency:
  group: apk-release
jobs:
  release-apk:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with: { node-version: "22" }
      - name: Check pi-server
        working-directory: phone-agent/pi-server
        run: npm ci && npm run typecheck
      - name: Put web UI into APK assets
        run: |
          OUT="$PWD/phone-agent/android-portal/app/src/main/assets/web"
          mkdir -p "$OUT"
          if [ -f phone-agent/web/package.json ]; then
            (cd phone-agent/web && npm ci && npm test && npm run build -- --outDir "$OUT" --emptyOutDir)
          fi
          OLD=phone-agent/pi-server/src/web/public/index.html
          if [ -f "$OLD" ]; then cp "$OLD" "$OUT/legacy.html"; fi
      - name: Resolve version
        run: |
          BASE=$(grep '^versionName=' phone-agent/version.properties | cut -d= -f2 | tr -d '\r ')
          CODE=$((100 + GITHUB_RUN_NUMBER))
          if [[ "$GITHUB_REF" == refs/tags/v* ]]; then
            test "$GITHUB_REF_NAME" = "v$BASE"
            NAME="$BASE"; TAG="$GITHUB_REF_NAME"
          else
            NAME="$BASE-beta.$GITHUB_RUN_NUMBER"; TAG=beta
          fi
          printf 'VERSION_CODE=%s\nVERSION_NAME=%s\nTAG=%s\n' "$CODE" "$NAME" "$TAG" >> "$GITHUB_ENV"
      - uses: actions/setup-java@v5
        with: { distribution: temurin, java-version: "17" }
      - name: Accept Android SDK licenses
        run: yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null || true
      - uses: gradle/actions/setup-gradle@v4
        with: { gradle-version: "8.11.1" }
      - name: Build signed release APK
        working-directory: phone-agent/android-portal
        env:
          KEYSTORE_BASE64: ${{ secrets.KEYSTORE_BASE64 }}
          KEYSTORE_PATH: ${{ runner.temp }}/release.jks
          KEYSTORE_PASSWORD: ${{ secrets.KEYSTORE_PASSWORD }}
          KEY_ALIAS: codeplant
          KEY_PASSWORD: ${{ secrets.KEYSTORE_PASSWORD }}
        run: |
          echo "$KEYSTORE_BASE64" | base64 -d > "$KEYSTORE_PATH"
          gradle assembleRelease --no-daemon --stacktrace
      - name: Package APK and latest.json
        run: |
          mkdir dist
          cp phone-agent/android-portal/app/build/outputs/apk/release/app-release.apk dist/codeplant.apk
          SIGNER=$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -n 1)
          "$SIGNER" verify --print-certs dist/codeplant.apk
          jq -n \
            --argjson code "$VERSION_CODE" \
            --arg name "$VERSION_NAME" \
            --arg url "https://github.com/$GITHUB_REPOSITORY/releases/download/$TAG/codeplant.apk" \
            --arg sha "$(sha256sum dist/codeplant.apk | cut -d' ' -f1)" \
            --arg ref "$GITHUB_SHA" \
            --arg notes "$(git log -1 --pretty=%s)" \
            '{versionCode:$code, versionName:$name, apkUrl:$url, sha256:$sha,
              minServerApi:1, serverRef:$ref, notes:$notes}' > dist/latest.json
      - name: Publish
        if: github.ref == 'refs/heads/main' || startsWith(github.ref, 'refs/tags/v')
        env:
          GH_TOKEN: ${{ github.token }}
        run: |
          if [ "$TAG" = beta ]; then
            gh release delete beta --yes --cleanup-tag || true
            gh release create beta dist/* --prerelease --target "$GITHUB_SHA" \
              --title "beta $VERSION_NAME" --notes "$(git log -1 --pretty=%s)"
          else
            gh release create "$TAG" dist/* --title "$VERSION_NAME" --generate-notes
          fi
```

旧页面在安装包里叫 `legacy.html`，App 默认打开它。新界面完成前可在设置里试用，出问题随时切回。

发正式版时，先改 `versionName` 并推送，再打同名标签（如 `git tag v0.5.0 && git push origin v0.5.0`）。第一次切到发布密钥要先卸载旧的 debug 包，再重新授予权限。

## APK 界面设计规范

沿用现有的深色主题和橙色强调色，先定规范，所有页面只用同一套变量和组件。颜色取自旧页面，尺寸是新定的。

```css
/* web/src/styles/tokens.css */
:root {
  --bg: #0e0f12; --surface: #16181d; --border: #272b34; --border-strong: #3a404f;
  --ink: #f2efe9; --muted: #8b919d; --accent: #ff5a26;
  --mint: #2ee59d; --amber: #f5a623; --sky: #58a6ff; --danger: #ff4d4f;
  --space-1: 4px; --space-2: 8px; --space-3: 12px; --space-4: 16px; --space-5: 24px;
  --radius-control: 8px; --radius-card: 12px;
  --text-s: 12px; --text-m: 14px; --text-l: 16px; --text-xl: 20px;
  --touch-min: 48px;
  --motion: 180ms ease-out;
}
```

### 页面与导航

底部四个标签对应旧页面的四块，指令输入框固定在导航上方。

| 页面 | 首屏放什么 | 主要组件 |
| --- | --- | --- |
| 管家 | 今日待办、计划、提醒 | Card、ListItem |
| 控屏 | 执行进度、待确认操作、停止按钮 | LogViewer、ConfirmDialog、StatusPill |
| 知识库 | 搜索、条目、下载 | ListItem、SegmentedControl |
| 设置 | 模型、连接、安全、更新 | ListItem、BottomSheet |
| 权限引导（原生） | 无障碍、通知、电池、安装、Termux 授权 | 状态行和跳转按钮 |
| 诊断与日志（原生） | 版本、后台状态、最近错误、一键复制 | 状态行和日志列表 |

基础组件只做这些：Card、ListItem、StatusPill、Button、BottomSheet、SegmentedControl、Toast、EmptyState、ConfirmDialog、LogViewer、UpdateBanner。需要新组件时，先加进组件库再用。

### 统一与流畅规则

- 页面里不写裸色值和自定义间距，只引用变量。
- 每个页面都有加载、空、错误、后台未启动四种状态。
- 一屏只有一个强调色主按钮，危险操作统一红色并二次确认。
- 动效只改 `transform` 和 `opacity`，并尊重系统的“减少动态效果”。
- 切换标签不重新加载；App 退到后台时暂停轮询。
- 日志只保留最近约 500 行，长列表分页。
- 字体用系统字体，不加载外网资源。
- 输入法高度交给原生 `WindowInsets`，删掉旧页面的手工偏移补偿。
- 每个界面任务都附窄屏和宽屏各一张截图。

## 任务拆解与验收标准

按阶段顺序做，一个任务一次提交，验收通过再开下一个。标“你”的由你完成，其余交给 AI，你负责验收。

### M0 安全止血（不动 APK）

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T01 | （你）关闭对外端口，监听地址改回 `127.0.0.1` | 服务器、`.env`、已保存的桥接配置 | 外网访问 IP 端口不通 |
| T02 | 除桥接的 invoke、manifest 外，所有 `/api/*` 校验 `WEB_ACCESS_TOKEN`，页面加令牌输入，实时消息和下载都改为带令牌请求；桥接令牌为空时拒绝访问 | `index.ts`、`index.html` | 不带令牌返回 401，页面功能正常 |
| T03 | 去掉默认 CORS `*`；`/api/*` 的 POST 只收 JSON；外部监听且无令牌时拒绝启动 | `index.ts`、`network-bridge.ts` | 其他网页发来的请求被拒 |
| T04 | 数据目录移出仓库，取消跟踪 `data/preferences.md` | `.env`、`.gitignore` | 改偏好后 `git status` 干净 |

### M1 签名与自动发布

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T05 | （你）生成密钥并配置 Secrets | GitHub 仓库设置 | 两个 Secrets 存在，密钥有两份备份 |
| T06 | 版本文件、Gradle 签名、改写流水线 | `version.properties`、`build.gradle.kts`、workflow | 连续两次构建打印的证书指纹相同 |
| T07 | 控屏令牌首次启动随机生成并可复制；App 可填后台令牌，回调带上它，`/webhook/*` 开始校验 | 前台服务、`MainActivity`、两个回调类、`index.ts` | 旧令牌被拒；通知和确认回调正常 |

### M2 APK 壳与连接后台

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T08 | 真机试验：内置页面请求本机后台 | 试验分支 | 写明哪种方式可用 |
| T09 | WebView 加载 legacy.html，后台地址可配；处理返回键、外链、下载、输入法 | `ui/`、`index.html` | 四个标签页功能与浏览器一致 |
| T10 | 权限引导页和诊断页 | `ui/` | 缺任一权限都能看出并跳转 |
| T11 | 启停后台，一键配对令牌 | `runtime/`、`scripts/server.sh` | 不打开 Termux 就能启动后台 |
| T12 | `/api/version` 和接口约定文档 | `index.ts`、`shared/api.md` | App 显示后台版本和接口版本 |

### M3 APK 内更新

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T13 | 检查、下载、校验、安装，可选测试版或正式版通道 | `update/`、清单文件 | 旧测试版在 App 内升到新版；篡改过的包被拒 |
| T14 | 更新后恢复服务、检查权限 | `update/` | 服务自动恢复，或给出明确提示 |
| T15 | App 内更新后台 | `runtime/`、`server.sh` | 后台切到目标提交，失败显示日志 |

### M4 界面重构

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T16 | 建前端工程、设计变量、基础组件、模拟数据、新旧界面开关；Vite 的 base 设为相对路径 | `web/` | `npm test`、构建通过，无后台可看组件 |
| T17 | 在线预览（如 GitHub Pages）和自动截图 | workflow | 推送后手机打开链接看到新界面 |
| T18 | 重写设置页 | `web/` | 对照旧功能清单逐项通过 |
| T19 | 重写控屏页 | `web/` | 执行、停止、确认都正常 |
| T20 | 重写管家页 | `web/` | 待办、计划、提醒无缺失 |
| T21 | 重写知识库页，删除旧页面 | `web/`、`pi-server` | App 默认打开新界面，功能无缺失 |

### M5 稳定与验收

| 编号 | 任务 | 改动位置 | 验收 |
| --- | --- | --- | --- |
| T22 | 鉴权、版本比较、更新校验补测试 | `pi-server`、`android-portal` | 流水线里测试通过 |
| T23 | 连续真机使用，修问题，统一版本号和 README，发正式版 | 全仓库 | 无阻断问题，版本号一致 |
| T24 | 评估免 Termux 方案 | `docs/` | 一页结论：Kotlin 重写或内嵌新版 Node |

## 推进策略与周期安排

先补安全，再打通更新，最后重做界面，估计五周完成。估算前提是 AI 写代码，你每天抽一到两小时真机验收。

&#91;embedded content: 排期（估计）\]

| 阶段 | 结束时你能看到什么 | 过关任务 |
| --- | --- | --- |
| M0 安全止血 | 端口已关闭，接口需要令牌 | T01–T04 |
| M1 签名发布 | GitHub 上自动出现签名安装包 | T05–T07 |
| M2 APK 壳 | 只开 App 就能用旧功能 | T08–T12 |
| M3 内部更新 | App 内点一下升到新版 | T13–T15 |
| M4 界面重构 | 四个页面换成新界面 | T16–T21 |
| M5 稳定验收 | 稳定正式版和免 Termux 结论 | T22–T24 |

### 推进规则

- 更新排在界面之前，这样重做界面时每次改动都能在 App 内拿到。
- 从 M1 起，每个阶段验收后打正式标签，留下可用的节点。
- 进度落后时先减 M4 的页面数，安全和更新不减。
- 本期不加新功能。之前个人 Agent 文档里的功能和排期顺延到 M5 之后。
- 每天固定节奏：发一个任务，AI 推送，你装测试版验收，把问题贴回去。

### 开工第一天

- [ ] 关闭服务器对外端口（T01）
- [ ] GitHub 账号开启两步验证
- [ ] 把本文导出放进仓库
- [ ] 给 AI 发第一条指令

## 交给 AI 的交接文件与指令

把规则和进度写进仓库，换对话、换工具时 AI 都能接上。先把本文导出为 Markdown，存成 `phone-agent/docs/APK_PLAN.md`。

### AGENTS.md

```markdown
# CodePlant phone-agent

## 项目地图
- android-portal/：唯一主 App（Kotlin），applicationId 不可改
- pi-server/：Termux 里运行的后台（Node + TypeScript）
- web/：新界面（Vite + Vue 3 + TypeScript），T16 起创建
- shared/api.md：接口约定，改接口先改它
- docs/APK_PLAN.md：总方案；docs/TASKS.md：任务看板

## 命令
- 后台：cd pi-server && npm ci && npm run typecheck
- 界面：cd web && npm ci && npm test && npm run build
- 安卓：由 GitHub Actions 构建；本机没有 SDK 时不要声称已编译通过

## 规则
- 一次只做 TASKS.md 里的一个任务，一个任务一次提交
- 不提交密钥、令牌、.env、用户数据
- 不接触签名密钥，不打 v* 标签
- 改 .github/、权限清单、鉴权或更新逻辑前先说明，等确认
- 新增依赖要说明理由
- 界面只用 tokens.css 变量和组件库

## 完成定义
- 类型检查、测试、流水线通过，并贴出结果
- 更新 TASKS.md 和改动说明
- 列出需要在手机上验证的步骤，等用户确认
```

如果用 Claude Code，在仓库根目录的 `CLAUDE.md` 加一句：“开始前先读 `phone-agent/AGENTS.md`。”

### 第一条指令

```text
读 phone-agent/docs/APK_PLAN.md 和整个仓库。本次只做准备，不改业务代码：
1. 新建 phone-agent/AGENTS.md、docs/TASKS.md（T01 到 T24，状态“未开始”）、
   shared/api.md（按 pi-server/src/index.ts 列出现有接口）。
2. 逐条核对方案里列的问题在当前代码里是否还在，写出差异。
完成后停下来等我确认。
```

### 每个任务的指令

```text
按 AGENTS.md 做 T__。先用几句话说明要改哪些文件、有什么风险，再动手。
完成后给出：改动摘要、检查结果、我要在手机上验证的步骤。不顺手做别的任务。
```

验收不过时，把诊断页复制的日志和复现步骤一起贴给 AI。

## 注意事项与风险

这个 App 有无障碍控制权，能调接口或能改代码的人都可能控制你的手机。下面的接口问题来自代码阅读，没有做攻击测试。

### 安全

| 风险 | 说明 | 应对 |
| --- | --- | --- |
| 陌生网页发请求 | 后台不检查请求类型，只改 CORS 挡不住 | 以令牌校验为主 |
| 伪造确认 | `/api/status` 给出待确认编号，确认接口无校验，安全确认可被绕过 | M0 和 T07 |
| 推送权限即控制权 | 能推到 `main` 就能让测试版带上新代码 | GitHub 开两步验证；日常用机可只装正式版；审查 `.github/` 改动 |
| 密钥明文保存 | 模型密钥存在后台数据目录的 JSON 里 | 目录移出仓库，备份时不外传 |
| 公开仓库 | 日志、截图、个人数据一旦提交就公开 | 不提交；若改私有，另建公开的发布仓库，不把令牌放进 App |

### WebView 壳

- 只开 `javaScriptEnabled` 和 `domStorageEnabled`，不开文件访问。
- 原生桥用 `addWebMessageListener` 并限定来源，只暴露固定动作，不执行网页传来的命令。
- 模型回复和抓来的网页内容一律当文本渲染，避免脚本注入碰到原生桥。
- 外链交给系统浏览器。
- 连通试验完成后，把明文网络放行收窄到实际需要的地址。

### 手机与系统

- App 和 Termux 都要允许自启动、省电策略设为无限制，Termux 执行 `termux-wake-lock`。
- 手动安装后无障碍开关若变灰，到应用信息页允许“受限制的设置”。
- Google 的[开发者验证](https://developer.android.com/blog/posts/android-developer-verification-rolling-out-to-all-developers-on-play-console-and-android-developer-console)已从 2026-09-30 起在巴西、印尼、新加坡、泰国的认证设备上执行，2027 年扩到全球。
- 验证规则留有免费的小范围分发账号、高级安装流程和 ADB；你的设备是否受影响需自行确认。

### 还没验证的事

| 事项 | 怎么确认 |
| --- | --- |
| 内置页面能否直接请求本机后台 | T08 真机试验 |
| 云端 debug 包签名每次不同（按机制推断） | 用 `apksigner verify --print-certs` 对比两次构建 |
| Gradle 改动和新流水线能否编过 | T06 首次运行；release 构建可能报 debug 没有的错 |
| HyperOS 更新后是否保留权限 | T14 真机观察 |
| 你的 Termux 版本是否支持 RUN\_COMMAND | T11；建议用 GitHub 或 F-Droid 版 |

## 参考资料

安卓、GitHub 和 Termux 的做法以下列页面为准，查阅日期为 2026-11-30。

| 资料 | 用在哪里 |
| --- | --- |
| [TuesCool/CodePlant](https://github.com/TuesCool/CodePlant) | 现状与问题分析 |
| [应用签名](https://developer.android.com/studio/publish/app-signing) | 固定密钥与覆盖更新 |
| [PackageInstaller.SessionParams](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams) | App 内安装 |
| [加载本地内容](https://developer.android.com/guide/webapps/load-local-content) | WebView 加载方式 |
| [WebViewAssetLoader](https://developer.android.com/reference/androidx/webkit/WebViewAssetLoader) | 域名与 `http` 配置 |
| [GitHub Releases 接口](https://docs.github.com/en/rest/releases/releases) | 最新版规则 |
| [发布版下载链接](https://docs.github.com/en/enterprise-server@3.17/repositories/releasing-projects-on-github/linking-to-releases) | 更新地址 |
| [Termux RUN\_COMMAND](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent) | App 启停后台 |
| [nodejs-mobile 发布页](https://github.com/nodejs-mobile/nodejs-mobile/releases) | 为何暂留 Termux |
| [Android 开发者验证](https://developer.android.com/blog/posts/android-developer-verification-rolling-out-to-all-developers-on-play-console-and-android-developer-console) | 安装限制风险 |

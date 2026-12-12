# mc-bbs-android

## 项目简介

MineBBS、苦力怕论坛（KLPBBS）与 GitHub 的 Android 客户端外壳，根 Gradle 多模块工程：

- `core` — 共用 WebView 外壳（`com.bee.webshell.WebShellActivity`，纯 Java）
- `app_minebbs` — MineBBS 站点入口
- `app_klpbbs` — 苦力怕论坛站点入口
- `app_github` — GitHub 站点入口

纯 Java + 系统 WebView，无 native 代码、无 Kotlin。

## 产物

| APK | 模块 | 站点 |
| --- | --- | --- |
| `MineBBS-1.0.0-arm64-v8a.apk` | `app_minebbs` | minebbs.com |
| `KLPBBS-1.0.0-arm64-v8a.apk` | `app_klpbbs` | klpbbs.com |
| `GitHub-1.0.0-arm64-v8a.apk` | `app_github` | github.com |

`abiFilters` 声明 `arm64-v8a`，但本项目没有 native 库，WebView 由系统提供，所以 APK 内不含 `.so`，体积只有几百 KB；除极老的 32 位设备外，任何 ABI 都能安装。

## 环境要求

- **Android 8.0+ / API 26+**
- **Android System WebView** 需为较新版本（内核过旧时页面渲染与深色模式滤镜会不正常）
- 构建侧：JDK 17、Gradle 8.11.1、AGP 8.7.3、compileSdk 35、targetSdk 34

## 编译

不本地编译，走 GitHub Actions（`.github/workflows/android.yml`）：

- push 到 `main`（`**.md` 变更不触发）或 push `v*` tag 自动构建
- 也可以在 Actions 页手动 `workflow_dispatch`

流程：JDK 17 → Android cmdline-tools → Gradle 8.11.1 → `scripts/check_refs.py` 静态自检（不通过即停）→ 注入签名 → `gradle :app_minebbs:assembleRelease :app_klpbbs:assembleRelease :app_github:assembleRelease` → 收集 APK、打印体积、生成 `SHA256SUMS.txt` → 上传 artifact `apks`。单个 APK 超过 5 MB 只输出 warning，不失败。

推送 `v*` tag 时额外创建 GitHub Release，把 `out/` 里的 APK 和校验和全部挂上。

手动 `workflow_dispatch` 或推 `v*` tag 时还会跑 `smoke` job：在 API 26（Android 8.0）与 API 34 的模拟器上安装 APK、启动、校验前台与崩溃日志，并留下截图与 logcat 证据。冒烟脚本在 `scripts/smoke.sh`，本地有 adb 与模拟器时可 `bash scripts/smoke.sh 26` 直接跑（`LOAD_WAIT` 环境变量可调等待秒数）。

> 注：`ReactiveCircus/android-emulator-runner` 会把 `script` 输入**按行**交给 `/usr/bin/sh -c`，所以脚本必须落盘后单行调用，不能直接写在 `script:` 里。

手动触发 workflow 或打 `v*` tag 时会额外跑 **模拟器冒烟测试**（API 26 / API 34，`smoke` job）：装 APK、启动、校验 MainActivity 前台 resumed、logcat 无 FATAL EXCEPTION、进程存活，并产出截图与 logcat 作为 artifact（`smoke-api26` / `smoke-api34`）。普通 push 不跑，避免拖慢日常构建。

## 签名

release 签名从 Gradle 属性 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 读取；CI 用 `-P` 传入这四个值。

本地生成凭据写入 `keystore/keystore.env`（`keystore/` 已被 `.gitignore` 忽略，不入库）。CI 需要四条 secret：

```bash
gh secret set KEYSTORE_B64      < keystore/app.jks.base64
gh secret set KEYSTORE_PASSWORD --body "<KEYSTORE_PASSWORD>"
gh secret set KEY_ALIAS         --body "mcbbsshell"
gh secret set KEY_PASSWORD      --body "<KEY_PASSWORD>"
```

`KEYSTORE_B64` 是 `keystore/app.jks` 的 base64 文本。secret 缺失时工作流会现场生成一把临时 key 兜底，构建照常成功，**但临时 key 每次运行都不同，产物无法覆盖安装已发布的版本**。

产物固定使用 release 签名（**v1 + v2 + v3 三段全签**，非 debug key），这是绕过 "Play Protect 拦截未知来源应用" 的前提之一；另外应用不申请存储以外的敏感权限（无悬浮窗、无障碍、短信、通话记录），`READ/WRITE_EXTERNAL_STORAGE` 都用 `maxSdkVersion="28"` 限定在 Android 9 及以下。

## 功能

- **下拉刷新**、顶部**进度条**、错误页与重试
- **长按图片 / 链接**弹出菜单：保存图片、复制图片地址、复制链接、新窗口打开、浏览器打开
- **文件上传**（网页 `<input type="file">` 走系统选择器）
- **系统下载器**接管下载，带完成通知
- **深色模式**：API 29+ 用系统原生 `prefers-color-scheme`，API 26–28 用滤镜兜底
- **请求桌面版**、**清缓存**、**返回键返回上一页**（无上一页时二次返回退出）

## 已知问题

- `usesCleartextTraffic="true"` 是**有意为之**：用户帖内的 http 图片需要明文加载
- Discuz 手机版模板由站点按 UA 自动识别决定，客户端不强制切换版本
- `minifyEnabled` + `shrinkResources` 已开启，反射/WebView JS 接口新增入口时需同步补 `proguard-rules.pro`
- 构建偶发因 **Maven Central 429（Too Many Requests）** 失败，与代码无关。工作流已内置 **4 次退避重试**（15/30/45 秒，`--max-workers=4` 降并发）；若仍失败，直接重跑一次 run 即可

## 致谢

- [MineBBS](https://www.minebbs.com/)
- [苦力怕论坛](https://klpbbs.com/)

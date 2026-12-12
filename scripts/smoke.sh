#!/usr/bin/env bash
# 模拟器冒烟测试：装 APK、启动、校验前台/崩溃/进程，产出截图与 logcat 证据。
#
# 为什么是独立文件：ReactiveCircus/android-emulator-runner 会把 script: 输入按行拆开，
# 每行单独丢给 `sh -c`（见其 parseScript + exec.exec('sh', ['-c', ...])），
# 多行的 if/fi、函数定义会被拆散直接语法报错。所以冒烟逻辑必须落盘成一个文件执行。
#
# 用法：bash scripts/smoke.sh <api-level>
#   例：bash scripts/smoke.sh 26
# 输出：out/smoke/API<level>-<tag>.png 与 out/smoke/API<level>-<tag>-logcat.txt
set -euo pipefail

API_LEVEL="${1:?usage: smoke.sh <api-level>（例：smoke.sh 26）}"

# action 可能是从别处调起的，显式回到仓库根，保证 apks/ 与 out/ 路径稳定
if [ -n "${GITHUB_WORKSPACE:-}" ]; then
  cd "$GITHUB_WORKSPACE"
fi

EVIDENCE_DIR="out/smoke"
# 先建目录：任何后续失败都还能留下已有证据
mkdir -p "$EVIDENCE_DIR"

# 页面加载等待秒数（真机网络慢可调大）
LOAD_WAIT="${LOAD_WAIT:-25}"

# KVM 只是可用性信号，没有也继续（runner 可能不支持嵌套虚拟化）
if ls -l /dev/kvm; then
  echo "KVM 可用"
else
  echo "no /dev/kvm（将走软件模拟，速度会慢很多）"
fi

# 网络预检：API 34 镜像默认开 Private DNS(自动) 会让外部域名解析失败（ERR_NAME_NOT_RESOLVED），
# 先关掉它。预检只打印不判失败——解析失败是已知的环境噪声，不是 App 问题。
adb shell settings put global private_dns_mode off || true
adb shell svc wifi enable || true
echo "network probe: $(adb shell ping -c 1 -W 5 8.8.8.8 2>&1 | tail -n 2 | tr '\n' ' ')"
echo "dns probe: $(adb shell ping -c 1 -W 5 www.minebbs.com 2>&1 | tail -n 2 | tr '\n' ' ')"

# -a：device 上的 grep 遇到二进制内容会写 "binary file matches" 而不输出行
wv="$(adb shell dumpsys webviewupdate 2>&1 | grep -a -m1 'Current WebView package' || true)"
if [ -n "$wv" ]; then
  echo "WebView: $wv"
else
  echo "WebView: 未取到当前实现（不硬断言）"
fi

inspect_app() {
  local apk="$1" pkg="$2" tag="$3"
  echo "===== $tag ($pkg) ====="

  if [ ! -f "$apk" ]; then
    echo "::error::$apk 不存在，artifact 是否上传成功？"
    exit 1
  fi
  adb install -r "$apk"

  # Android 8 + 老 logd 上 logcat -c 偶发返回非 0，缓冲区没清空不影响后续判定，不能让它挂掉脚本
  adb logcat -c 2>/dev/null || echo "warn: logcat -c 失败，继续（缓冲区未清空不影响后续判定）"
  # am start 失败时退出码仍可能是 0，只在 stdout 打 "Error:"，所以要显式检查
  local start_out
  start_out="$(adb shell am start -W -n "$pkg/.MainActivity" 2>&1 || true)"
  echo "$start_out"
  if echo "$start_out" | grep -qE '^(Error|Error type)'; then
    echo "::error::$tag am start 失败"
    exit 1
  fi

  echo "等待页面加载 ${LOAD_WAIT}s"
  sleep "$LOAD_WAIT"

  # 断言 1：MainActivity 在前台。
  # API 26 的 dump 是 `mResumedActivity: ActivityRecord{... pkg/.MainActivity ...}`（同行带值），
  # API 34 的 mResumedActivity 行长这样：`mResumedActivity:` 值换到下一行（还有 topResumedActivity），
  # 所以不能只看 mResumedActivity 这一行。
  echo "前台信号:"
  local sig
  sig="$(adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | grep -F "$pkg/.MainActivity" || true)"
  echo "前台信号: $sig"
  if [ -z "$sig" ]; then
    # 兜底信号：窗口焦点（API 26/34 都有 mCurrentFocus 或 mFocusedApp）
    sig="$(adb shell dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | grep -F "$pkg" || true)"
    echo "焦点信号: $sig"
  fi
  if [ -z "$sig" ]; then
    echo "::error::$tag 未处于前台（mResumedActivity/topResumedActivity/mCurrentFocus 均无命中）"
    adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|\* Task\{' | head -n 30 || true
    # 留下 logcat 现场：区分被 LMK 杀 / crash / 被别的任务顶掉
    adb logcat -d -v brief | tail -n 200 || true
    exit 1
  fi
  echo "OK 断言1 $tag 前台"

  # 断言 2：logcat 无本包崩溃。硬失败只认 FATAL EXCEPTION / E/AndroidRuntime 里的本包
  local crash
  crash="$(adb logcat -d -v brief | grep -a -E "FATAL EXCEPTION|E/AndroidRuntime.*com\.bee" || true)"
  if [ -n "$crash" ]; then
    echo "::error::$tag logcat 命中崩溃关键字"
    echo "$crash" | tail -n 80
    exit 1
  fi
  # 其他 AndroidRuntime 行只提示不失败（例如非致命的框架日志）
  local arnoise
  arnoise="$(adb logcat -d -v brief | grep -a 'AndroidRuntime' || true)"
  if [ -n "$arnoise" ]; then
    echo "::warning::$tag logcat 有其他 AndroidRuntime 行（不判失败）"
    echo "$arnoise" | tail -n 20
  fi
  echo "OK 断言2 $tag 无 FATAL EXCEPTION"

  # 断言 3：进程存活
  local pid
  pid="$(adb shell pidof "$pkg" || true)"
  pid="$(echo "$pid" | tr -d '\r\n')"
  if [ -z "$pid" ]; then
    echo "::error::$tag 进程不存在，可能启动即退出"
    adb logcat -d -v brief | tail -n 120 || true
    exit 1
  fi
  echo "OK 断言3 $tag 进程存活 pid=$pid"

  # 弱信号：已建立连接数 + 相关进程（打印用，不硬断言）
  echo "sockets: $(adb shell cat /proc/net/tcp 2>/dev/null | wc -l)"
  adb shell ps -A 2>/dev/null | grep -a -E "$pkg|webview" | grep -a -v sandboxed_process0 || true

  # 证据：截图 + logcat（截图为 0 字节仍然硬失败，这是一切断言的最终证据）
  local shot="$EVIDENCE_DIR/API${API_LEVEL}-${tag}.png"
  local logf="$EVIDENCE_DIR/API${API_LEVEL}-${tag}-logcat.txt"
  adb exec-out screencap -p > "$shot" || echo "warn: screencap 返回非 0（截图文件是否有效看下面的校验）"
  adb logcat -d -v threadtime > "$logf" || echo "warn: logcat -d -v threadtime 失败，${tag} 的 logcat 证据可能为空"
  ls -l "$shot" "$logf"
  if [ ! -s "$shot" ]; then
    echo "::error::$tag 截图大小为 0"
    exit 1
  fi
  # 白屏软告警：不判失败，只提示人工看图（加载未完成/网络不通时正常会白）
  local size
  size="$(stat -c%s "$shot")"
  if [ "$size" -lt 40960 ]; then
    echo "::warning::$tag 截图仅 ${size} 字节，可能是白屏/未渲染完成，请人工看图"
  fi
  # PNG magic：89 50 4E 47
  if [ "$(head -c 4 "$shot" | od -An -tx1 | tr -d ' \n')" != "89504e47" ]; then
    echo "::error::$tag 截图不是有效 PNG"
    exit 1
  fi
}

inspect_app apks/MineBBS-1.0.0-arm64-v8a.apk com.bee.minebbs minebbs
adb shell am force-stop com.bee.minebbs
adb logcat -c 2>/dev/null || echo "warn: logcat -c 失败，继续（缓冲区未清空不影响后续判定）"

inspect_app apks/KLPBBS-1.0.0-arm64-v8a.apk com.bee.klpbbs klpbbs

echo "冒烟测试通过：API ${API_LEVEL}"

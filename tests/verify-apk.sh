#!/usr/bin/env bash
# APK 冒烟校验：检查包名、入口 Activity、ABI、内嵌 rootfs（Stored + sha256）、bootstrap 与签名。
#
# 用法：
#   bash tests/verify-apk.sh                                    # 自动检查 dist/ 下最新 APK
#   bash tests/verify-apk.sh dist/narrafork-box-0.2.0-arm64.apk --release
#   bash tests/verify-apk.sh <apk> --rootfs=<rootfs.tar.gz> --release
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK=""
ROOTFS=""
REQUIRE_RELEASE=0

while [ $# -gt 0 ]; do
	case "$1" in
		--release) REQUIRE_RELEASE=1; shift ;;
		--rootfs) ROOTFS="${2:-}"; shift 2 ;;
		--rootfs=*) ROOTFS="${1#*=}"; shift ;;
		-*) printf '未知参数: %s\n' "$1" >&2; exit 1 ;;
		*) APK="$1"; shift ;;
	esac
done

pass() { printf '  ✓ %s\n' "$*"; }
fail() { printf '  ✗ %s\n' "$*" >&2; exit 1; }

if [ -z "$APK" ]; then
	APK="$(ls -1t "$ROOT"/dist/narrafork-box-*-arm64*.apk 2>/dev/null | head -n1 || true)"
fi
[ -n "$APK" ] && [ -f "$APK" ] || fail "找不到 APK（先构建 APK 或显式传入路径）"

if [ -z "$ROOTFS" ]; then
	ROOTFS="$(ls -1t "$ROOT"/dist/narrafork-android-rootfs-*-arm64.tar.gz 2>/dev/null | head -n1 || true)"
fi

# 定位 Android build-tools（aapt2 / apksigner）
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
BUILD_TOOLS_DIR="$(ls -1d "$SDK_ROOT"/build-tools/* 2>/dev/null | sort -V | tail -n1 || true)"
AAPT2="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/aapt2}"
APKSIGNER="${BUILD_TOOLS_DIR:+$BUILD_TOOLS_DIR/apksigner}"
[ -n "$AAPT2" ] && [ -x "$AAPT2" ] || AAPT2="$(command -v aapt2 || true)"
[ -n "$APKSIGNER" ] && [ -x "$APKSIGNER" ] || APKSIGNER="$(command -v apksigner || true)"

echo "→ 验证 APK: $APK ($(du -m "$APK" | cut -f1) MB)"

# 1. sha256 sidecar（若有）
if [ -f "${APK}.sha256" ]; then
	(cd "$(dirname "$APK")" && sha256sum -c "$(basename "${APK}.sha256")" >/dev/null) \
		&& pass "APK sha256 校验通过" || fail "APK sha256 不匹配"
fi

# 2. aapt2 badging 检查（包名、应用名、入口 Activity、ABI）
if [ -n "$AAPT2" ] && [ -x "$AAPT2" ]; then
	BADGING="$("$AAPT2" dump badging "$APK")"
	printf '%s\n' "$BADGING" | grep -q "package: name='com.narrafork.box'" \
		&& pass "包名: com.narrafork.box" || fail "包名不是 com.narrafork.box"
	printf '%s\n' "$BADGING" | grep -q "application-label:'NarraFork'" \
		&& pass "应用标签: NarraFork" || fail "应用标签不是 NarraFork"
	printf '%s\n' "$BADGING" | grep -q "launchable-activity: name='com.termux.app.narrafork.NarraForkDashboardActivity'" \
		&& pass "入口 Activity: NarraForkDashboardActivity" || fail "入口 Activity 不匹配"
	NATIVE_LINE="$(printf '%s\n' "$BADGING" | grep "^native-code:" || true)"
	if [ "$NATIVE_LINE" = "native-code: 'arm64-v8a'" ]; then
		pass "原生架构仅含 arm64-v8a"
	else
		fail "原生架构异常（应仅为 arm64-v8a）: $NATIVE_LINE"
	fi
else
	fail "未找到 aapt2（ANDROID_HOME=$SDK_ROOT）"
fi

# 3. zip 条目检查（rootfs Stored + bootstrap native lib + 无多余 ABI）
ZIP_LIST="$(unzip -lv "$APK")"

ROOTFS_ENTRY="$(printf '%s\n' "$ZIP_LIST" | awk '$NF == "assets/narrafork-rootfs-arm64.bin" { print $0 }')"
[ -n "$ROOTFS_ENTRY" ] || fail "APK 内缺少 assets/narrafork-rootfs-arm64.bin"
printf '%s\n' "$ROOTFS_ENTRY" | grep -q "Stored" \
	&& pass "assets/narrafork-rootfs-arm64.bin 为 Stored（未二次压缩）" \
	|| fail "assets/narrafork-rootfs-arm64.bin 未以 Stored 打包: $ROOTFS_ENTRY"

BOOT_SO_SIZE="$(printf '%s\n' "$ZIP_LIST" | awk '$NF == "lib/arm64-v8a/libtermux-bootstrap.so" { print $1 }')"
[ -n "$BOOT_SO_SIZE" ] && [ "$BOOT_SO_SIZE" -gt 10000000 ] \
	&& pass "libtermux-bootstrap.so 存在（$((BOOT_SO_SIZE / 1048576)) MB）" \
	|| fail "libtermux-bootstrap.so 缺失或过小（size=${BOOT_SO_SIZE:-0}）"

OTHER_ABIS="$(printf '%s\n' "$ZIP_LIST" | awk '$NF ~ /^lib\/(armeabi-v7a|x86|x86_64)\// { print $NF }' | head -n5)"
[ -z "$OTHER_ABIS" ] && pass "无不兼容的非 arm64 ABI 目录" || fail "发现非 arm64 原生库: $OTHER_ABIS"

# 4. 内嵌 rootfs 与源包逐字节 sha256 一致
if [ -n "$ROOTFS" ] && [ -f "$ROOTFS" ]; then
	SRC_SHA="$(sha256sum "$ROOTFS" | awk '{print $1}')"
	EMB_SHA="$(unzip -p "$APK" assets/narrafork-rootfs-arm64.bin | sha256sum | awk '{print $1}')"
	[ "$SRC_SHA" = "$EMB_SHA" ] \
		&& pass "内嵌 rootfs sha256 与源包逐字节一致（${EMB_SHA:0:12}…）" \
		|| fail "内嵌 rootfs sha256 不一致（源=$SRC_SHA，APK=$EMB_SHA）"
else
	printf '  - (未指定源 rootfs，跳过逐字节 sha256 比对)\n'
fi

# 5. APK 签名验证
if [ -n "$APKSIGNER" ] && [ -x "$APKSIGNER" ]; then
	CERT_OUT="$("$APKSIGNER" verify --print-certs "$APK")"
	pass "apksigner 签名校验通过"
	SIGNER_DN="$(printf '%s\n' "$CERT_OUT" | grep -m1 'certificate DN:' || true)"
	printf '    %s\n' "$SIGNER_DN"
	if [ "$REQUIRE_RELEASE" = "1" ]; then
		# testkey_untrusted.jks 的 SHA-256 指纹不应出现在正式发布包中
		if printf '%s\n' "$CERT_OUT" | grep -qi "Android Debug\|untrusted\|testkey"; then
			fail "正式发布 APK 不得使用 debug/testkey 签名"
		fi
		pass "正式发布签名检查通过"
	fi
else
	fail "未找到 apksigner（ANDROID_HOME=$SDK_ROOT）"
fi

echo ""
echo "✓ APK 验证全部通过：$APK"

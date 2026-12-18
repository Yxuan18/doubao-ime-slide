#!/bin/sh
# 豆包输入法 APK 的兼容锚点检查。
#
# 只读：把 classes*.dex 解到临时目录，用 dexdump 的方法表核对，**不执行 APK 里的任何东西**。
# 检查的是模块依赖的五个静态契约；第六个（26 键棋盘号）只能在运行期从模块日志读。
#
# 用法：tools/recon-anchors.sh <apk> | <classes*.dex 所在目录>
# 退出码：0 = 五个锚点都在且签名被模块支持；1 = 有锚点不成立；2 = 用法或环境错误。

set -eu

# dexdump 输出的类名里可能混着非法 UTF-8 字节，awk 在默认 locale 下会直接报
# "multibyte conversion failure" 并中止。按字节处理才是对的：这里没有任何字符语义。
export LC_ALL=C

PACKAGE="com.bytedance.android.doubaoime"
KEYBOARD_VIEW="Lcom/bytedance/android/input/keyboard/KeyboardView;"
IME_SERVICE="Lcom/bytedance/android/doubaoime/ImeService;"
JNI_CLASS="Lcom/bytedance/android/doubaoime/KeyboardJni;"

die() {
    printf '%s\n' "$1" >&2
    exit 2
}

[ $# -eq 1 ] || die "用法：$0 <apk 或 classes*.dex 目录>"
INPUT=$1
[ -e "$INPUT" ] || die "找不到：$INPUT"

# build-tools 里取版本号最大的那个；找不到再退回 PATH。
find_build_tool() {
    tool=$1
    if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/build-tools" ]; then
        latest=$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort | tail -1)
        if [ -n "$latest" ] && [ -x "${latest}${tool}" ]; then
            printf '%s\n' "${latest}${tool}"
            return 0
        fi
    fi
    command -v "$tool" 2>/dev/null || return 1
}

DEXDUMP=$(find_build_tool dexdump) || die "找不到 dexdump：设置 ANDROID_HOME，或把 build-tools 加进 PATH"

WORK=$(mktemp -d "${TMPDIR:-/tmp}/recon.XXXXXX")
trap 'rm -rf "$WORK"' EXIT HUP INT TERM

case "$INPUT" in
    *.apk)
        unzip -o -q "$INPUT" 'classes*.dex' -d "$WORK" 2>/dev/null \
            || die "解不出 classes*.dex：$INPUT"
        DEXDIR=$WORK
        ;;
    *)
        DEXDIR=$INPUT
        ;;
esac
ls "$DEXDIR"/classes*.dex >/dev/null 2>&1 || die "目录里没有 classes*.dex：$DEXDIR"

# 一遍 awk 只留下需要的行：类描述、方法名、方法签名。
# 不落盘整份 dexdump 输出——那有几十 MB，而这里只需要几十字节。
SCAN="$WORK/anchors.tsv"
: > "$SCAN"
for dex in "$DEXDIR"/classes*.dex; do
    "$DEXDUMP" "$dex" 2>/dev/null | awk -v kv="$KEYBOARD_VIEW" -v ime="$IME_SERVICE" -v jni="$JNI_CLASS" '
        /^  Class descriptor  : / {
            c = $0
            sub(/^  Class descriptor  : ./, "", c)
            sub(/.$/, "", c)
            if (c == kv || c == ime || c == jni) print "CLS\t" c
            next
        }
        /^    #[0-9]+ +: \(in / {
            cur = $0
            sub(/^.*\(in /, "", cur)
            sub(/\).*$/, "", cur)
            next
        }
        /^      name          : / {
            n = $0
            sub(/^.*: ./, "", n)
            sub(/.$/, "", n)
            next
        }
        /^      type          : / {
            t = $0
            sub(/^.*: ./, "", t)
            sub(/.$/, "", t)
            if (cur == kv && n == "nativeTouch") print "SIG\t" t
            if (cur == jni && n == "getCurrentKbdType") print "KBD\t" t
            next
        }
    ' >> "$SCAN"
done

has_class() {
    awk -F'\t' -v c="$1" '$1 == "CLS" && $2 == c { found = 1 } END { exit !found }' "$SCAN"
}

sigs=$(awk -F'\t' '$1 == "SIG" { print $2 }' "$SCAN" | sort -u | tr '\n' ' ')
kbd_types=$(awk -F'\t' '$1 == "KBD" { print $2 }' "$SCAN" | sort -u | tr '\n' ' ')

# 模块认的签名：5 参（≤1.5.3）、6 参（1.5.6 起）、7 参（1.5.11 起）。判据与 HookSignature 一致。
sig_ok=0
for s in $sigs; do
    case "$s" in
        "(JIIIJ)V" | "(JIIIJJ)V" | "(JIIIJJI)V") sig_ok=1 ;;
    esac
done

kv_ok=0
ime_ok=0
has_class "$KEYBOARD_VIEW" && kv_ok=1
has_class "$IME_SERVICE" && ime_ok=1

pkg=''
version=''
if [ "${INPUT%.apk}" != "$INPUT" ]; then
    AAPT=$(find_build_tool aapt) || AAPT=''
    if [ -n "$AAPT" ]; then
        badging=$("$AAPT" dump badging "$INPUT" 2>/dev/null | head -1 || true)
        pkg=$(printf '%s' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
        vname=$(printf '%s' "$badging" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")
        vcode=$(printf '%s' "$badging" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")
        [ -n "$vname" ] && version="$vname ($vcode)"
    fi
fi
pkg_state=unknown
if [ -n "$pkg" ]; then
    pkg_state=0
    [ "$pkg" = "$PACKAGE" ] && pkg_state=1
fi

fail=0
for v in "$kv_ok" "$sig_ok" "$ime_ok"; do
    [ "$v" = "1" ] || fail=1
done
[ "$pkg_state" = "0" ] && fail=1
[ -n "$kbd_types" ] || fail=1

mark() { if [ "$1" = "1" ]; then printf '✓'; else printf '✗'; fi; }

if [ "$pkg_state" = "unknown" ]; then
    printf '1 包名               （输入是目录，读不到）  ?\n'
else
    printf '1 包名               %s  %s\n' "$pkg" "$(mark "$pkg_state")"
fi
printf '2 KeyboardView       %s  %s\n' "$([ "$kv_ok" = 1 ] && echo 存在 || echo 缺失)" "$(mark "$kv_ok")"
printf '3 nativeTouch        %s  %s\n' "${sigs:-缺失}" "$(mark "$sig_ok")"
printf '4 ImeService         %s  %s\n' "$([ "$ime_ok" = 1 ] && echo 存在 || echo 缺失)" "$(mark "$ime_ok")"
printf '5 getCurrentKbdType  %s  %s\n' "${kbd_types:-缺失}" "$([ -n "$kbd_types" ] && echo ✓ || echo ✗)"
printf '6 26 键棋盘号        运行期，静态查不到  ?\n'
[ -n "$version" ] && printf '\n豆包版本：%s\n' "$version"

printf '\n'
if [ "$sig_ok" = "1" ]; then
    printf '结论：nativeTouch 签名 %s 被模块支持。\n' "${sigs% }"
else
    printf '结论：nativeTouch 签名 %s 不在模块认识的范围（(JIIIJ)V / (JIIIJJ)V / (JIIIJJI)V），需要改 HookSignature。\n' "${sigs:-（缺失）}"
fi
printf '未证实：26 键棋盘号只能在真机模块日志的 DOWN 行读；本脚本不回答功能是否正常。\n'

[ "$fail" -eq 0 ] || exit 1

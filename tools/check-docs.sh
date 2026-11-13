#!/bin/sh
# 校验文档里的计数与代码没脱节。只读，不改任何文件。
#
# 加一个类、加一组测试、插一条验收之后，要手工同步好几处数字；漏一处没人会发现。
# 这个脚本把那些数字变成断言：类数、单测数、验收编号连续性。
#
# 用法：tools/check-docs.sh
# 退出码：0 = 一致；1 = 有不一致。

set -eu
export LC_ALL=C

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT"

fail=0
ok() { printf '  ✓ %s\n' "$1"; }
bad() { printf '  ✗ %s\n' "$1"; fail=1; }

printf '1. 类数\n'
actual_classes=$(ls app/src/main/java/app/xuan/doubaoslide/*.java 2>/dev/null | wc -l | tr -d ' ')

claude_rows=$(awk '
    /^\| 类 \| 职责 \|/ { f = 1; next }
    f && /^\| `/ { n++; next }
    f && !/^\|/ { exit }
    END { print n + 0 }
' CLAUDE.md)

doc13_classes=$(sed -n 's/.* \([0-9][0-9]*\) 个类.*/\1/p' doc/13-架构.md | head -1)

printf '  实际 %s / CLAUDE.md 表格 %s / doc/13 写 %s\n' \
    "$actual_classes" "$claude_rows" "${doc13_classes:-未写}"
[ "$actual_classes" = "$claude_rows" ] \
    && ok "CLAUDE.md 类表行数" \
    || bad "CLAUDE.md 类表 $claude_rows 行 ≠ 实际 $actual_classes 个"
[ "$actual_classes" = "${doc13_classes:-0}" ] \
    && ok "doc/13 类数" \
    || bad "doc/13 写 ${doc13_classes:-未写} ≠ 实际 $actual_classes 个"

printf '2. 单测数\n'
doc_line=$(grep 'src/test/java' doc/13-架构.md | head -1)
doc_total=$(printf '%s' "$doc_line" | sed -n 's/.* \([0-9][0-9]*\) 项：.*/\1/p')
sum=0
for f in app/src/test/java/app/xuan/doubaoslide/*Test.java; do
    name=$(basename "$f" .java)
    n=$(awk '/@Test/ { n++ } END { print n + 0 }' "$f")
    sum=$((sum + n))
    doc_n=$(printf '%s' "$doc_line" | sed -n "s/.*$name \([0-9][0-9]*\).*/\1/p")
    if [ -n "$doc_n" ] && [ "$doc_n" = "$n" ]; then
        ok "$name $n 项"
    else
        bad "$name 实际 $n 项 / 文档 ${doc_n:-未写}"
    fi
done
[ "$sum" = "${doc_total:-0}" ] \
    && ok "总数 $sum 项" \
    || bad "总数 实际 $sum / 文档 ${doc_total:-未写}"

printf '3. ACCEPTANCE 编号\n'
prev=0
seq_ok=1
for n in $(grep -o '^| [0-9][0-9]* |' ACCEPTANCE.md | grep -o '[0-9][0-9]*'); do
    if [ "$n" -ne $((prev + 1)) ]; then
        bad "编号不连续：$prev → $n"
        seq_ok=0
        break
    fi
    prev=$n
done
[ "$seq_ok" = 1 ] && ok "1–$prev 连续"

printf '\n'
if [ "$fail" = 0 ]; then
    printf '结论：文档与代码一致。\n'
else
    printf '结论：有不一致，按上面的 ✗ 逐条改。\n'
fi
exit "$fail"

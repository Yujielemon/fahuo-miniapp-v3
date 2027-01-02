#!/bin/bash
# 快速验证（不代替 PR 完整 CI）。失败绝不误报成功。
# 用法: miniapp | admin | backend <类名,类名> | changed [基线ref]
set -u
SCRIPT="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
ROOT="$(dirname "$(dirname "$SCRIPT")")"
cd "$ROOT" || exit 2
START=$(date +%s); MODE=${1:-changed}; fail=0
run() { echo "+ $*"; "$@" || fail=1; }

backend() {
  # Surefire reportsDirectory has no user property, so use the real default
  # location: delete target-class reports first, then require fresh XML.
  local classes="$1" reports rc cls xml tests skipped failures errors
  # Strictly validate before Maven or deleting anything: comma-separated
  # non-empty Java simple class names only. Wildcards would let find -name
  # match a stale report (e.g. '*Test' reading an old TEST-*.OldTest.xml)
  # while the literal-name cleanup deleted nothing -> false success.
  if ! [[ "$classes" =~ ^[A-Za-z_][A-Za-z0-9_]*(,[A-Za-z_][A-Za-z0-9_]*)*$ ]]; then
    echo "FAIL invalid backend test class list: $classes"
    fail=1; return
  fi
  reports="fahuo-backend/fahuo-app/target/surefire-reports"
  mkdir -p "$reports" || { echo "FAIL cannot create $reports"; fail=1; return; }
  local IFS=,
  for cls in $classes; do
    rm -f "$reports"/TEST-*."$cls".xml "$reports"/TEST-"$cls".xml \
      || { echo "FAIL cannot clean old report for $cls"; unset IFS; fail=1; return; }
  done
  unset IFS
  (cd fahuo-backend && mvn -B -ntp -pl fahuo-app -am test -Dtest="$classes" \
    -Dsurefire.failIfNoSpecifiedTests=false)
  rc=$?
  [ $rc -ne 0 ] && fail=1
  local IFS=,
  for cls in $classes; do
    xml=$(find "$reports" -name "TEST-*.$cls.xml" -o -name "TEST-$cls.xml" | head -1)
    if [ -z "$xml" ]; then echo "FAIL no fresh report for $cls"; fail=1; continue; fi
    tests=$(grep -o 'tests="[0-9]*"' "$xml" | head -1 | grep -o '[0-9]*')
    skipped=$(grep -o 'skipped="[0-9]*"' "$xml" | head -1 | grep -o '[0-9]*')
    failures=$(grep -o 'failures="[0-9]*"' "$xml" | head -1 | grep -o '[0-9]*')
    errors=$(grep -o 'errors="[0-9]*"' "$xml" | head -1 | grep -o '[0-9]*')
    echo "$cls tests=$tests skipped=$skipped failures=$failures errors=$errors"
    if [ "${tests:-0}" -eq 0 ] || [ "${skipped:-0}" -ge "${tests:-0}" ] \
       || [ "${failures:-1}" -ne 0 ] || [ "${errors:-1}" -ne 0 ]; then fail=1; fi
  done
}

case "$MODE" in
  miniapp)
    run node scripts/run-required-node-tests.cjs --label miniapp -- \
      scripts/test-miniapp-auth-refresh.cjs \
      scripts/test-miniapp-catalog.cjs \
      scripts/test-miniapp-logistics-refresh.cjs \
      scripts/test-miniapp-orders-list.cjs \
      scripts/test-miniapp-v4-a-session.cjs \
      scripts/test-miniapp-v5-d-address-session.cjs \
      scripts/test-miniapp-*.cjs
    run python3 scripts/check-miniapp-ui.py ;;
  admin) run node scripts/run-required-node-tests.cjs --label admin -- scripts/test-admin-*.cjs scripts/test-product-save-retry.cjs ;;
  backend)
    [ -n "${2:-}" ] || { echo "用法: fast-verify.sh backend <测试类名>"; exit 2; }
    backend "$2" ;;
  changed)
    BASE=${2:-HEAD}
    git rev-parse --verify "$BASE" >/dev/null 2>&1 || { echo "FAIL bad base $BASE"; exit 1; }
    TMPF=$(mktemp -d)
    git diff --name-only "$BASE" >"$TMPF/a" 2>"$TMPF/err" || { echo "FAIL git diff $BASE"; cat "$TMPF/err"; rm -rf "$TMPF"; exit 1; }
    git diff --name-only --cached >"$TMPF/b" 2>"$TMPF/err" || { echo "FAIL git diff --cached"; cat "$TMPF/err"; rm -rf "$TMPF"; exit 1; }
    git ls-files --others --exclude-standard >"$TMPF/c" 2>"$TMPF/err" || { echo "FAIL git ls-files"; cat "$TMPF/err"; rm -rf "$TMPF"; exit 1; }
    FILES=$(cat "$TMPF/a" "$TMPF/b" "$TMPF/c" | sort -u); rm -rf "$TMPF"
    if [ -z "$FILES" ]; then echo "FAIL changed: no files (base=$BASE)"; fail=1
    else
      echo "改动文件:"; echo "$FILES"
      need_miniapp=0; need_admin=0; need_backend=0; need_script=0; unknown=""
      while IFS= read -r f; do
        case "$f" in
          miniprogram/*|scripts/test-miniapp*|scripts/check-miniapp-ui.py|scripts/run-required-node-tests.cjs|scripts/node-test-summary-reporter.cjs) need_miniapp=1 ;;
          fahuo-admin/*|scripts/test-admin*|scripts/test-product-save-retry.cjs) need_admin=1 ;;
          fahuo-backend/*) need_backend=1 ;;
          scripts/fast-verify.sh|scripts/test-fast-verify.sh) need_script=1 ;;
          docs/*|*.md) ;;
          *) unknown="$unknown
$f" ;;
        esac
      done <<EOF
$FILES
EOF
      if [ -n "$unknown" ]; then echo "FAIL changed: uncovered paths (expand manually):$unknown"; fail=1; fi
      [ $need_miniapp -eq 1 ] && { bash "$SCRIPT" miniapp || fail=1; }
      [ $need_admin -eq 1 ] && { bash "$SCRIPT" admin || fail=1; }
      if [ $need_backend -eq 1 ]; then
        CLASSES=$(echo "$FILES" | grep -oE '[A-Za-z0-9]+Test\.java' | sed 's/\.java//' | sort -u | paste -sd, -)
        if [ -n "$CLASSES" ]; then bash "$SCRIPT" backend "$CLASSES" || fail=1
        else echo "后端改动无对应测试类，请手动指定"; fail=1; fi
      fi
      [ $need_script -eq 1 ] && { bash scripts/test-fast-verify.sh || fail=1; }
    fi ;;
  *) echo "未知模式: $MODE"; exit 2 ;;
esac
echo "fast-verify mode=$MODE wall=$(( $(date +%s) - START ))s rc=$fail"
exit $fail

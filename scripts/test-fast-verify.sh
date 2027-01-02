#!/bin/bash
# Regression for fast-verify.sh using mock commands. No real tests run.
set -u
SRC="$(cd "$(dirname "$0")" && pwd)/fast-verify.sh"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP/repo/scripts" "$TMP/repo/fahuo-backend/fahuo-app" "$TMP/bin"
cp "$SRC" "$TMP/repo/scripts/fast-verify.sh"
SRCDIR="$(dirname "$SRC")"
cp "$SRCDIR/run-required-node-tests.cjs" "$SRCDIR/node-test-summary-reporter.cjs" "$TMP/repo/scripts/" 2>/dev/null || true
echo "exit(0)" > "$TMP/repo/scripts/check-miniapp-ui.py"
cd "$TMP/repo" && git init -q && git config user.email t@t && git config user.name t \
  && echo "target/" > .gitignore; echo x > base.txt && git add . && git commit -qm base
export PATH="$TMP/bin:$PATH"
pass=0; failn=0
check() { # name expected_rc actual_rc
  if [ "$2" = "$3" ]; then pass=$((pass+1)); echo "ok $1"
  else failn=$((failn+1)); echo "FAIL $1 expected=$2 actual=$3"; fi
}
mock() { printf '#!/bin/bash\n%s\n' "$2" > "$TMP/bin/$1"; chmod +x "$TMP/bin/$1"; }

# backend: mvn exit 17 must propagate
mock mvn 'exit 17'
bash scripts/fast-verify.sh backend FooTest >/dev/null 2>&1; check backend-mvn-fail 1 $?
# backend: no report (no matching class) must fail even if mvn 0
mock mvn 'exit 0'
bash scripts/fast-verify.sh backend FooTest >/dev/null 2>&1; check backend-no-report 1 $?
# backend: all skipped must fail; all green must pass; mixed must fail
mock mvn 'd=fahuo-app/target/surefire-reports; mkdir -p "$d"; printf "<testsuite tests=\"2\" skipped=\"2\" failures=\"0\" errors=\"0\"/>" > "$d/TEST-x.FooTest.xml"'
bash scripts/fast-verify.sh backend FooTest >/dev/null 2>&1; check backend-all-skipped 1 $?
mock mvn 'd=fahuo-app/target/surefire-reports; mkdir -p "$d"; printf "<testsuite tests=\"2\" skipped=\"0\" failures=\"0\" errors=\"0\"/>" > "$d/TEST-x.FooTest.xml"'
bash scripts/fast-verify.sh backend FooTest >/dev/null 2>&1; check backend-green 0 $?
bash scripts/fast-verify.sh backend FooTest,BarTest >/dev/null 2>&1; check backend-mixed-missing 1 $?
# backend: wildcard must not read a stale report as fresh success.
# Pre-place a 16-success old report; mock mvn returns 0 and writes nothing.
# '*Test' must be rejected before Maven/cleanup, leaving the old file intact.
mock mvn 'exit 0'
mkdir -p fahuo-backend/fahuo-app/target/surefire-reports
printf '<testsuite tests="16" skipped="0" failures="0" errors="0"/>' \
  > fahuo-backend/fahuo-app/target/surefire-reports/TEST-example.OldTest.xml
bash scripts/fast-verify.sh backend '*Test' >/dev/null 2>&1; check backend-wildcard-old-report 1 $?
[ -f fahuo-backend/fahuo-app/target/surefire-reports/TEST-example.OldTest.xml ]; check backend-wildcard-keeps-old-report 0 $?
# backend: empty item / path in class list must be rejected
bash scripts/fast-verify.sh backend 'FooTest,,BarTest' >/dev/null 2>&1; check backend-empty-item 1 $?
bash scripts/fast-verify.sh backend 'x/FooTest' >/dev/null 2>&1; check backend-path-name 1 $?
# backend: normal two-class run still succeeds
mock mvn 'd=fahuo-app/target/surefire-reports; mkdir -p "$d"; printf "<testsuite tests=\"2\" skipped=\"0\" failures=\"0\" errors=\"0\"/>" > "$d/TEST-x.FooTest.xml"; printf "<testsuite tests=\"3\" skipped=\"0\" failures=\"0\" errors=\"0\"/>" > "$d/TEST-x.BarTest.xml"'
bash scripts/fast-verify.sh backend FooTest,BarTest >/dev/null 2>&1; check backend-two-class-green 0 $?
# changed: miniapp+admin both fail must fail overall
mock node 'exit 1'; mock python3 'exit 1'
mkdir -p miniprogram fahuo-admin; echo x > miniprogram/a.js; echo x > fahuo-admin/b.js
bash scripts/fast-verify.sh changed >/dev/null 2>&1; check changed-both-fail 1 $?
# changed: untracked file covered (above files are untracked); unknown scope fails
rm -rf miniprogram fahuo-admin; echo x > unknown.txt
bash scripts/fast-verify.sh changed >/dev/null 2>&1; check changed-unknown 1 $?
# changed: known + unknown must fail even if known check passes.
# Clean the previous case's unknown.txt first so this case alone proves
# the workflow file is reported as uncovered.
rm -f unknown.txt
mock node 'exit 0'; mock python3 'exit 0'
mkdir -p miniprogram .github/workflows; echo x > miniprogram/a.js; echo x > .github/workflows/other.yml
bash scripts/fast-verify.sh changed >/dev/null 2>&1; check changed-known-plus-unknown 1 $?
rm -rf miniprogram .github
# changed: git subcommand partial failure must fail, not use partial list
REAL_GIT=$(command -v git)
printf '#!/bin/bash\nif [ "$1" = ls-files ]; then echo boom >&2; exit 3; fi\nexec %s "$@"\n' "$REAL_GIT" > "$TMP/bin/git"; chmod +x "$TMP/bin/git"
echo x > unknown.txt
bash scripts/fast-verify.sh changed >/dev/null 2>&1; check changed-git-partial-fail 1 $?
rm -f "$TMP/bin/git"
# changed: bad base / git failure fails, not zero-execution success
bash scripts/fast-verify.sh changed no-such-ref >/dev/null 2>&1; check changed-bad-base 1 $?
# changed: committed diff vs explicit base covered
rm unknown.txt; mkdir -p miniprogram; echo x > miniprogram/a.js; git add .; git commit -qm c2
mock node 'exit 0'; mock python3 'exit 0'
bash scripts/fast-verify.sh changed HEAD~1 >/dev/null 2>&1; check changed-committed 0 $?
# subdir launch
(cd miniprogram && bash ../scripts/fast-verify.sh miniapp >/dev/null 2>&1); check subdir-launch 0 $?
# miniapp: real required runner - all skipped / zero / missing / normal
rm -f "$TMP/bin/node" "$TMP/bin/python3"
SUITES="auth-refresh catalog logistics-refresh orders-list v4-a-session v5-d-address-session"
for n in $SUITES; do echo "require('node:test').skip('s',()=>{})" > "scripts/test-miniapp-$n.cjs"; done
bash scripts/fast-verify.sh miniapp >/dev/null 2>&1; check miniapp-all-skipped 1 $?
for n in $SUITES; do echo "// zero" > "scripts/test-miniapp-$n.cjs"; done
bash scripts/fast-verify.sh miniapp >/dev/null 2>&1; check miniapp-zero-tests 1 $?
for n in $SUITES; do printf "const t=require('node:test');const a=require('node:assert');t('ok',()=>a.ok(1))\n" > "scripts/test-miniapp-$n.cjs"; done
rm scripts/test-miniapp-catalog.cjs
bash scripts/fast-verify.sh miniapp >/dev/null 2>&1; check miniapp-missing-required 1 $?
printf "const t=require('node:test');const a=require('node:assert');t('ok',()=>a.ok(1))\n" > scripts/test-miniapp-catalog.cjs
bash scripts/fast-verify.sh miniapp >/dev/null 2>&1; check miniapp-normal 0 $?
echo "test-fast-verify pass=$pass fail=$failn"
[ $failn -eq 0 ]

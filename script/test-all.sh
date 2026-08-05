#!/usr/bin/env bash
# Run the suite on every supported runtime. Any failure fails the script.
set -euo pipefail
cd "$(dirname "$0")/.."

fail=0

echo "── JVM Clojure ─────────────────────────────────────────────"
# `clojure`, not `clj`: the latter wraps the former in rlwrap, which aborts
# with "My terminal reports width=0" when there is no TTY — i.e. under CI.
clojure -M:test || fail=1

echo
echo "── Babashka ────────────────────────────────────────────────"
bb test || fail=1

echo
echo "── clz ─────────────────────────────────────────────────────"
# clz has no classpath notion; -L adds load paths, and its own `test`
# subcommand discovers deftests. Output is captured to keep the summary
# readable, so the `|| fail=1` is what carries the exit status past `set -e` —
# without it a failing run aborts the script before it can report.
clz_out=$(clz -L src -L test test test/corevector/incremental_test.clj \
                                 test/corevector/incremental/heap_test.clj \
                                 test/corevector/incremental/order_maint_test.clj 2>&1) || fail=1
echo "$clz_out" | tail -4
# Belt and braces, since an exit code is one bit and easy to lose. The leading
# space matters: without it "10 failures, 0 errors" contains the pattern and a
# broken run reports green.
if ! echo "$clz_out" | grep -q ' 0 failures, 0 errors'; then
  fail=1
fi

echo
if [ "$fail" -eq 0 ]; then
  echo "all runtimes green"
else
  echo "FAILURES — see above"
fi
exit "$fail"

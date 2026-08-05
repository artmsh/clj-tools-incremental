#!/usr/bin/env bash
# Run the suite on every supported runtime. Any failure fails the script.
set -euo pipefail
cd "$(dirname "$0")/.."

fail=0

echo "── JVM Clojure ─────────────────────────────────────────────"
clj -M:test || fail=1

echo
echo "── Babashka ────────────────────────────────────────────────"
bb test || fail=1

echo
echo "── clz ─────────────────────────────────────────────────────"
# clz has no classpath notion; -L adds load paths, and its own `test`
# subcommand discovers deftests. It reports failures in its summary rather
# than through the exit code, so the summary is what gets checked.
clz_out=$(clz -L src -L test test test/clojure/incremental_test.clj \
                                 test/clojure/incremental/heap_test.clj \
                                 test/clojure/incremental/order_maint_test.clj 2>&1)
echo "$clz_out" | tail -4
if ! echo "$clz_out" | grep -qE '0 failures, 0 errors'; then
  fail=1
fi

echo
if [ "$fail" -eq 0 ]; then
  echo "all runtimes green"
else
  echo "FAILURES — see above"
fi
exit "$fail"

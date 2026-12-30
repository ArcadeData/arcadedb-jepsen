#!/bin/bash
# Checks how the run-*-tests.sh sweeps classify a run. A stub `docker` prints a canned
# Jepsen result instead of running a test, so no cluster is needed.
#
# Usage: ./docker/sweep-verdict.test.sh

set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STUB_DIR="$(mktemp -d)"
FAILED=0
trap 'rm -f "$STUB_DIR/docker"; rmdir "$STUB_DIR"' EXIT

cat > "$STUB_DIR/docker" <<'EOF'
#!/bin/bash
# Nested checkers are valid; only the workload and the last, top-level verdict vary.
[ "$STUB_VERDICT" = "crash" ] && { echo "Exception in thread main"; exit 1; }
echo "{:workload {:valid? $STUB_VERDICT},"
echo " :perf {:valid? true},"
echo " :clock {:valid? true},"
echo " :valid? $STUB_VERDICT}"
EOF
chmod +x "$STUB_DIR/docker"

for script in run-all-tests.sh run-follower-tests.sh run-lazyfs-tests.sh run-ha-convergence-tests.sh; do
  for case in "true PASS" "false FAIL" ":unknown UNKNOWN" "crash UNKNOWN"; do
    read -r verdict expected <<< "$case"
    actual=$(STUB_VERDICT="$verdict" PATH="$STUB_DIR:$PATH" "$ROOT/$script" 1 | grep '^Result:' | sort -u)
    if [ "$actual" = "Result: $expected" ]; then
      echo "PASS: $script reports $expected for $verdict"
    else
      echo "FAIL: $script on $verdict (expected 'Result: $expected', got '$actual')"
      FAILED=1
    fi
  done
done

exit $FAILED

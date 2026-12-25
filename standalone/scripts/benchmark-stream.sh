#!/usr/bin/env bash
# JVM microbenchmark. Extract just the event declarations, replacing the unused JSON type.
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
file=server/src/main/kotlin/ai/opencode/server/OpenCodeServerEvent.kt
{ sed -n '/^sealed interface OpenCodeLiveContentEvent/,$p' "$file" | sed 's/OpenCodeJSONValue/String/g'
cat <<'KT'
fun main() {
    val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val one = listOf(OpenCodeLiveContentEvent.TextDelta("m", 0, "abcdefgh"))
    val samples = mutableListOf<Long>()
    repeat(15) {
        val before = bean.currentThreadAllocatedBytes
        val start = System.nanoTime()
        val buf = BUFFER_TYPE
        repeat(4096) { buf.APPEND(one) }
        check((buf.RESULT.single() as OpenCodeLiveContentEvent.TextDelta).delta.length == 32768)
        val elapsed = System.nanoTime() - start
        val allocated = bean.currentThreadAllocatedBytes - before
        if (it >= 5) { samples.add(elapsed); println("ns=$elapsed bytes=$allocated") }
    }
    println("median pair ns="+samples.sorted().subList(4,6))
}
KT
} >"$tmp/Bench.kt"
if grep -q 'class PendingContent' "$file"; then
sed -i 's/BUFFER_TYPE/PendingContent()/;s/APPEND/append/;s/RESULT/drain()/' "$tmp/Bench.kt"
else
sed -i 's/BUFFER_TYPE/mutableListOf<OpenCodeLiveContentEvent>()/;s/APPEND/appendCoalescingDeltas/;s/\.RESULT//' "$tmp/Bench.kt"
fi
"${KOTLINC:-kotlinc}" "$tmp/Bench.kt" -include-runtime -d "$tmp/bench.jar"
java -Xms128m -Xmx128m -jar "$tmp/bench.jar"

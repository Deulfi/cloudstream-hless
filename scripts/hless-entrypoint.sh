#!/bin/sh
# Starts the JVM with a heap sized from the memory this container really has.
# The JVM's own container detection can see the host's memory instead (LXC), which
# would give a heap far bigger than the container, so look at /proc/meminfo and
# the cgroup limit ourselves and take the smaller.
#   HLESS_HEAP_MB       fixed heap in MB (overrides everything)
#   HLESS_HEAP_PERCENT  share of the memory for the heap (default 60)
#   HLESS_ENGINE_HEAP_MB  with the sandbox: the engine's heap (default two thirds of the above)
mem_mb=$(awk '/^MemTotal:/ {print int($2 / 1024)}' /proc/meminfo 2>/dev/null)
for f in /sys/fs/cgroup/memory.max /sys/fs/cgroup/memory/memory.limit_in_bytes; do
  limit=$(cat "$f" 2>/dev/null)
  case "$limit" in
    ''|*[!0-9]*) ;;
    *) limit_mb=$((limit / 1048576)); [ "$limit_mb" -gt 0 ] && { [ -z "$mem_mb" ] || [ "$limit_mb" -lt "$mem_mb" ]; } && mem_mb=$limit_mb ;;
  esac
done
heap=${HLESS_HEAP_MB:-$(( ${mem_mb:-512} * ${HLESS_HEAP_PERCENT:-60} / 100 ))}
[ "$heap" -lt 192 ] && heap=192

# Extensions run inside this JVM (or, sandboxed, in a child of it), so it should not run as root. Started as root
# (the container image) with a `hless` user present, hand the data directory to
# that user and drop to it. HLESS_RUN_AS_ROOT=true keeps root; already a normal
# user (systemd, docker --user), nothing changes.
data="${HLESS_DATA:-/data}"
drop=""
if [ "$(id -u)" = 0 ] && [ "${HLESS_RUN_AS_ROOT:-false}" != true ] && id hless >/dev/null 2>&1 && command -v setpriv >/dev/null 2>&1; then
  mkdir -p "$data"
  if [ "$(stat -c %U "$data" 2>/dev/null)" = hless ] || chown -R hless:hless "$data"; then
    drop="setpriv --reuid=hless --regid=hless --init-groups --no-new-privs --"
  else
    echo "hless: WARNING: could not give $data to the hless user; running as root (set HLESS_RUN_AS_ROOT=true to silence this)" >&2
  fi
fi

# With HLESS_SANDBOX=on, or auto (the default) with HLESS_SHARED=true, the addon runs
# the engine and its extensions in a bubblewrap child JVM (docs/linux-sandbox.md). When bubblewrap can create its
# namespaces here, split the heap: a third for the addon, the rest for the engine.
# hless itself decides with a full trial run; this check only sizes the heaps.
addon_heap=$heap
engine_opt=""
sandbox_mode=$(printf %s "${HLESS_SANDBOX:-auto}" | tr 'A-Z' 'a-z')
case "$sandbox_mode:$(printf %s "${HLESS_SHARED:-false}" | tr 'A-Z' 'a-z')" in
  auto:true|auto:1|auto:yes|auto:on) ;;
  auto:*) sandbox_mode=off ;;
esac
case "$1:$sandbox_mode" in
  *:off|*:false|*:0|*:no) ;;
  # Only the addon starts a sandboxed engine; the engine alone keeps the whole heap.
  *HlessMainKt:*)
    # $drop: check as the user that will run hless.
    if command -v bwrap >/dev/null 2>&1 &&
      $drop bwrap --unshare-user --unshare-pid --ro-bind / / --proc /proc --dev /dev true >/dev/null 2>&1; then
      addon_heap=$((heap / 3)); [ "$addon_heap" -lt 128 ] && addon_heap=128
      engine_heap=${HLESS_ENGINE_HEAP_MB:-$((heap - addon_heap))}; [ "$engine_heap" -lt 160 ] && engine_heap=160
      engine_opt="-Dhless.engine.heapMb=$engine_heap"
    fi
    ;;
esac

# Keep the memory near what is in use: the heap is shrunk to 20 % free in a full collection
# (hless runs one when idle), and glibc keeps two malloc arenas instead of eight per core.
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"

# $drop and $engine_opt are unquoted on purpose: empty, or options.
exec $drop java --add-modules=jdk.incubator.foreign --enable-native-access=ALL-UNNAMED \
  -XX:TieredStopAtLevel=1 -Xms16m "-Xmx${addon_heap}m" $engine_opt \
  -XX:+UseSerialGC -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -XX:-ShrinkHeapInSteps -XX:+ExitOnOutOfMemoryError \
  -Dsun.net.inetaddr.ttl=600 -Djava.awt.headless=true \
  -Dcs.cloudstream.home="${HLESS_DATA:-/data}" \
  -cp "${HLESS_JAR:-/app/daemon.jar}" "$@"

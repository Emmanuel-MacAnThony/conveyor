#!/usr/bin/env bash
# Tests for agent/Dockerfile. The agent only does something with a handler beside it, so
# this runs it the way a runner pod does: two containers sharing one network, so the
# agent's localhost:8080 is the demo handler.
#
# Run from the repo root:  make agent-image-check
# Exits non-zero if any check fails, like a red test.

set -euo pipefail

IMAGE="${IMAGE:-conveyor/agent:dev}"
HANDLER_IMAGE="${HANDLER_IMAGE:-demo/hash:dev}"
PROBE_IMAGE="conveyor/agent:image-check-probe"
# A throwaway class used by the layer check. Deleted again on exit, even on failure.
PROBE_SOURCE="agent/src/main/java/dev/conveyor/agent/ImageCheckProbe.java"
JRE_BASE="eclipse-temurin:25-jre"
APP_ALLOWANCE_MB=80
MAX_SHIPPED_KB=1024

failures=0
handler=""
agent=""

pass() { printf '  \033[32m✓\033[0m %s\n' "$1"; }
fail() { printf '  \033[31m✗\033[0m %s\n' "$1"; failures=$((failures + 1)); }
die()  { printf '  \033[31m✗\033[0m %s\n' "$1"; exit 1; }

cleanup() {
    [[ -n "$agent" ]] && docker rm -f "$agent" >/dev/null 2>&1 || true
    [[ -n "$handler" ]] && docker rm -f "$handler" >/dev/null 2>&1 || true
    rm -f "$PROBE_SOURCE"
    docker rmi -f "$PROBE_IMAGE" >/dev/null 2>&1 || true
}
trap cleanup EXIT

layers_of()  { docker image inspect -f '{{range .RootFS.Layers}}{{println .}}{{end}}' "$1"; }
history_of() { docker history --human=false --format '{{.CreatedAt}}|{{.Size}}' "$1"; }
mb()         { echo $(( $(docker image inspect -f '{{.Size}}' "$1") / 1024 / 1024 )); }

echo "1. build"
docker build -q -f customers/demo/hash/Dockerfile -t "$HANDLER_IMAGE" customers/demo >/dev/null \
    || die "demo handler image failed to build"
docker build -q -f agent/Dockerfile -t "$IMAGE" . >/dev/null \
    || die "agent image failed to build"
pass "agent and demo handler images build"

echo "2. it runs jobs through a handler beside it"
handler=$(docker run -d "$HANDLER_IMAGE")
# --network container:<handler>: join the handler's network, exactly like two containers
# in one pod. The agent's default customer URL, http://localhost:8080, is then the handler.
agent=$(docker run -d --network "container:$handler" -e AGENT_INTERVAL=1s "$IMAGE")

for _ in $(seq 1 60); do
    docker logs "$agent" 2>&1 | grep -q "succeeded" && break
    if [[ "$(docker inspect -f '{{.State.Running}}' "$agent")" != "true" ]]; then
        docker logs "$agent" 2>&1 | tail -20
        die "agent exited"
    fi
    sleep 1
done
line=$(docker logs "$agent" 2>&1 | grep -m1 "succeeded" || true)
[[ -n "$line" ]] && pass "agent ran a job: ${line##*: }" || die "no successful job within 60s"

echo "3. security"
uid=$(docker exec "$agent" id -u)
[[ "$uid" == "10001" ]] && pass "agent runs as uid 10001" || fail "agent runs as uid $uid, expected 10001"

pid1=$(docker exec "$agent" cat /proc/1/cmdline | tr '\0' ' ')
[[ "$pid1" == java* ]] && pass "java is PID 1" || fail "PID 1 is '$pid1', not java"

# The handler image has no shell to exec into (scratch), so read the user from its config.
handler_user=$(docker image inspect -f '{{.Config.User}}' "$HANDLER_IMAGE")
[[ "$handler_user" == "10001" ]] && pass "demo handler runs as uid 10001" \
    || fail "demo handler runs as '${handler_user:-root}', expected 10001"

echo "4. nothing in the image that shouldn't be"
# Searched as root: the app's uid can't read every folder, but a file it can't see is
# still in the image.
leftovers=$(docker run --rm --user 0 --entrypoint sh "$IMAGE" -c \
    'find / -xdev \( -name ".env" -o -name "*.env" -o -name "*.java" -o -name "pom.xml" \
        -o -name "mvnw" -o -name ".m2" \) 2>/dev/null; true')
[[ -z "$leftovers" ]] && pass "no .env, source or Maven files" \
    || fail "found files that shouldn't be there: $(echo "$leftovers" | head -5 | tr '\n' ' ')"

if docker run --rm --entrypoint sh "$IMAGE" -c 'command -v javac' >/dev/null 2>&1; then
    fail "javac present: the runtime base is a JDK, not a JRE"
else
    pass "no javac (JRE base)"
fi

echo "5. size"
docker image inspect "$JRE_BASE" >/dev/null 2>&1 || docker pull -q "$JRE_BASE" >/dev/null
size_mb=$(mb "$IMAGE")
limit_mb=$(( $(mb "$JRE_BASE") + APP_ALLOWANCE_MB ))
(( size_mb <= limit_mb )) && pass "image is ${size_mb} MB (≤ JRE base + ${APP_ALLOWANCE_MB} = ${limit_mb})" \
    || fail "image is ${size_mb} MB, over JRE base + ${APP_ALLOWANCE_MB} = ${limit_mb}"

echo "6. a code change ships only a small layer"
echo 'package dev.conveyor.agent; class ImageCheckProbe {}' > "$PROBE_SOURCE"
docker build -q -f agent/Dockerfile -t "$PROBE_IMAGE" . >/dev/null \
    || die "rebuild with the probe class failed"
changed=$(diff <(layers_of "$IMAGE") <(layers_of "$PROBE_IMAGE") | grep -c '^>' || true)
shipped_kb=$(paste <(history_of "$IMAGE") <(history_of "$PROBE_IMAGE") \
    | awk -F'\t' '{ split($1, old, "|"); split($2, new, "|");
                    if (old[1] != new[1]) total += new[2] }
                  END { print int(total / 1024) }')
[[ "$changed" == "1" ]] && pass "only 1 layer changed" || fail "$changed layers changed, expected 1"
(( shipped_kb <= MAX_SHIPPED_KB )) && pass "rebuilt layers total ${shipped_kb} KB (≤ ${MAX_SHIPPED_KB})" \
    || fail "rebuilt layers total ${shipped_kb} KB, over ${MAX_SHIPPED_KB}"

echo
if (( failures > 0 )); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "all checks passed"

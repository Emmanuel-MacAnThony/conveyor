#!/usr/bin/env bash
# Tests for platform/Dockerfile. A Dockerfile can't be unit-tested, so this builds the
# image and checks it from the outside, the way Kubernetes will meet it.
#
# Run from the repo root:  make image-check
# Exits non-zero if any check fails, like a red test.

set -euo pipefail

IMAGE="${IMAGE:-conveyor/platform:dev}"
PROBE_IMAGE="conveyor/platform:image-check-probe"
# A throwaway class used by the layer check. Deleted again on exit, even on failure.
PROBE_SOURCE="platform/src/main/java/dev/conveyor/ImageCheckProbe.java"
JRE_BASE="eclipse-temurin:25-jre"
APP_ALLOWANCE_MB=80
# Our classes plus the proto jar are ~100 KB; dependencies are ~28 MB. 1 MB tells them apart.
MAX_SHIPPED_KB=1024

failures=0
container=""

pass() { printf '  \033[32m✓\033[0m %s\n' "$1"; }
fail() { printf '  \033[31m✗\033[0m %s\n' "$1"; failures=$((failures + 1)); }
# For checks the rest depend on: no point testing a container that never started.
die()  { printf '  \033[31m✗\033[0m %s\n' "$1"; exit 1; }

cleanup() {
    [[ -n "$container" ]] && docker rm -f "$container" >/dev/null 2>&1 || true
    rm -f "$PROBE_SOURCE"
    docker rmi -f "$PROBE_IMAGE" >/dev/null 2>&1 || true
}
trap cleanup EXIT

layers_of()  { docker image inspect -f '{{range .RootFS.Layers}}{{println .}}{{end}}' "$1"; }
history_of() { docker history --human=false --format '{{.CreatedAt}}|{{.Size}}' "$1"; }

echo "1. build"
# Built from the repo root: platform needs the root pom and the proto module.
docker build -q -f platform/Dockerfile -t "$IMAGE" . >/dev/null \
    || die "docker build failed"
pass "image builds"

echo "2. it runs and serves jobs"
# Port 0 on the host: Docker picks a free one, so this never clashes with a local app.
container=$(docker run -d -p 127.0.0.1::8080 "$IMAGE")
port=$(docker port "$container" 8080/tcp | head -1 | cut -d: -f2)
base="http://127.0.0.1:$port"

for _ in $(seq 1 60); do
    curl -sf "$base/actuator/health" 2>/dev/null | grep -q '"UP"' && break
    if [[ "$(docker inspect -f '{{.State.Running}}' "$container")" != "true" ]]; then
        docker logs "$container" | tail -20
        die "container exited during start-up"
    fi
    sleep 1
done
curl -sf "$base/actuator/health" | grep -q '"UP"' \
    && pass "health is UP" || die "health not UP after 60s"

location=$(curl -s -o /dev/null -D - -X POST "$base/jobs" \
        -H 'Content-Type: application/json' \
        -d '{"function":"payments","type":"charge_card","payload":{"amount":50}}' \
    | tr -d '\r' | awk 'tolower($1)=="location:" {print $2}')
[[ "$location" == /jobs/* ]] \
    && pass "POST /jobs → 202 with Location $location" || fail "POST /jobs gave no Location"

status=$(curl -s -o /dev/null -w '%{http_code}' "$base${location:-/jobs/none}")
[[ "$status" == "200" ]] && pass "GET $location → 200" || fail "GET $location → $status"

echo "3. security"
uid=$(docker exec "$container" id -u)
[[ "$uid" == "10001" ]] && pass "runs as uid 10001" || fail "runs as uid $uid, expected 10001"

# Exec-form ENTRYPOINT makes java PID 1, so Kubernetes' SIGTERM reaches it directly.
# Shell form would put sh at PID 1, and sh doesn't pass the signal on.
pid1=$(docker exec "$container" cat /proc/1/cmdline | tr '\0' ' ')
[[ "$pid1" == java* ]] && pass "java is PID 1" || fail "PID 1 is '$pid1', not java"

echo "4. nothing in the image that shouldn't be"
# Secrets, source and build tools stay out: smaller image, nothing to leak or exploit.
# Searched as root: the app's uid can't read every folder, but a file it can't see is
# still in the image. "; true" because find exits non-zero on /proc oddities even so.
leftovers=$(docker run --rm --user 0 --entrypoint sh "$IMAGE" -c \
    'find / -xdev \( -name ".env" -o -name "*.env" -o -name "*.java" -o -name "pom.xml" \
        -o -name "mvnw" -o -name ".m2" \) 2>/dev/null; true')
[[ -z "$leftovers" ]] && pass "no .env, source or Maven files" \
    || fail "found files that shouldn't be there: $(echo "$leftovers" | head -5 | tr '\n' ' ')"

# javac exists only in a JDK. Running needs just the JRE.
if docker run --rm --entrypoint sh "$IMAGE" -c 'command -v javac' >/dev/null 2>&1; then
    fail "javac present: the runtime base is a JDK, not a JRE"
else
    pass "no javac (JRE base)"
fi

echo "5. size"
# Measured against the JRE base, not a fixed number: Docker's image store counts sizes
# its own way (compressed + unpacked), so only the difference means anything. A JDK base
# or a leftover Maven repo blows well past the allowance.
mb() { echo $(( $(docker image inspect -f '{{.Size}}' "$1") / 1024 / 1024 )); }
docker image inspect "$JRE_BASE" >/dev/null 2>&1 || docker pull -q "$JRE_BASE" >/dev/null
size_mb=$(mb "$IMAGE")
limit_mb=$(( $(mb "$JRE_BASE") + APP_ALLOWANCE_MB ))
(( size_mb <= limit_mb )) && pass "image is ${size_mb} MB (≤ JRE base + ${APP_ALLOWANCE_MB} = ${limit_mb})" \
    || fail "image is ${size_mb} MB, over JRE base + ${APP_ALLOWANCE_MB} = ${limit_mb}"

echo "6. a code change ships only a small layer"
# Add one class, rebuild, compare. Counting changed layers isn't enough: a single fat
# jar is also "1 changed layer", but it's 30 MB. So also add up the size of everything
# rebuilt: a cached layer keeps its original creation time, a rebuilt one gets a new one.
echo 'package dev.conveyor; class ImageCheckProbe {}' > "$PROBE_SOURCE"
docker build -q -f platform/Dockerfile -t "$PROBE_IMAGE" . >/dev/null \
    || die "rebuild with the probe class failed"
changed=$(diff <(layers_of "$IMAGE") <(layers_of "$PROBE_IMAGE") | grep -c '^>' || true)
shipped_kb=$(paste <(history_of "$IMAGE") <(history_of "$PROBE_IMAGE") \
    | awk -F'\t' '{ split($1, old, "|"); split($2, new, "|");
                    if (old[1] != new[1]) total += new[2] }
                  END { print int(total / 1024) }')
[[ "$changed" == "1" ]] && pass "only 1 layer changed" \
    || fail "$changed layers changed, expected 1"
(( shipped_kb <= MAX_SHIPPED_KB )) && pass "rebuilt layers total ${shipped_kb} KB (≤ ${MAX_SHIPPED_KB})" \
    || fail "rebuilt layers total ${shipped_kb} KB, over ${MAX_SHIPPED_KB}: dependencies aren't in their own layer"

echo
if (( failures > 0 )); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "all checks passed"

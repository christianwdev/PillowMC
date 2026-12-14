#!/usr/bin/env bash
# PillowMC Java 25 Ahead-of-Time (AOT) Cache Helper (Linux / macOS)
#
# Records a clean training run on a disposable loopback-only world, assembles a
# JDK 25 AOT cache (.aot), verifies that HotSpot loads AOT-linked classes in
# strict mode, cleans up all temporary files, and prints the launch command.
#
# Note: JDK 25 AOT is mutually exclusive with --add-modules=jdk.incubator.vector
# because HotSpot excludes incubator modules from boot-layer archiving.

set -euo pipefail

JAR=""
OUT=""
HEAP="3G"
JAVA_BIN="${JAVA_BIN:-java}"
LIBDEFLATE=""
ACCEPT_EULA=0
FORCE=0
KEEP_TEMP=0
WARMUP_PREGEN=1
SRV_PID=""

usage() {
    cat <<'EOF'
Usage: pillow-aot.sh --jar <pillow.jar> --accept-eula [options]

Required:
  --jar <path>          Path to the PillowMC server JAR (keep at its final location)
  --accept-eula         Confirm acceptance of the Minecraft EULA (https://www.minecraft.net/eula)

Options:
  --out <path>          Output .aot cache file (default: <jar-dir>/pillow.aot)
  --heap <size>         Max heap for training (default: 3G)
  --java <path>         Path to JDK 25+ java binary (default: java on PATH)
  --libdeflate <path>   Optional absolute path to libdeflate shared library
  --no-pregen           Skip quick radius-96 warmup pregen during training
  --force               Overwrite an existing output .aot file
  --keep-temp           Keep the temporary training directory for inspection
  -h, --help            Show this help message
EOF
}

require_arg() {
    if [[ "$2" -lt 2 ]]; then
        echo "Error: Option $1 requires a value." >&2
        usage >&2
        exit 2
    fi
}

shell_quote() {
    printf '%q' "$1"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --jar)         require_arg "$1" "$#"; JAR="$2"; shift 2 ;;
        --out)         require_arg "$1" "$#"; OUT="$2"; shift 2 ;;
        --heap)        require_arg "$1" "$#"; HEAP="$2"; shift 2 ;;
        --java)        require_arg "$1" "$#"; JAVA_BIN="$2"; shift 2 ;;
        --libdeflate)  require_arg "$1" "$#"; LIBDEFLATE="$2"; shift 2 ;;
        --accept-eula) ACCEPT_EULA=1; shift ;;
        --no-pregen)   WARMUP_PREGEN=0; shift ;;
        --force)       FORCE=1; shift ;;
        --keep-temp)   KEEP_TEMP=1; shift ;;
        -h|--help)     usage; exit 0 ;;
        *)             echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
done

if [[ -z "$JAR" ]]; then
    echo "Error: --jar is required." >&2
    usage >&2
    exit 2
fi

if [[ "$ACCEPT_EULA" -ne 1 ]]; then
    echo "Error: Pass --accept-eula to confirm acceptance of the Minecraft EULA (https://www.minecraft.net/eula)." >&2
    exit 2
fi

if [[ ! -f "$JAR" ]]; then
    echo "Error: JAR not found: $JAR" >&2
    exit 1
fi

JAR="$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")"
if [[ -z "$OUT" ]]; then
    OUT="$(dirname "$JAR")/pillow.aot"
else
    OUT_DIR="$(dirname "$OUT")"
    mkdir -p "$OUT_DIR"
    OUT="$(cd "$OUT_DIR" && pwd)/$(basename "$OUT")"
fi

if [[ -e "$OUT" && "$FORCE" -ne 1 ]]; then
    echo "Error: Output file already exists: $OUT (pass --force to replace)" >&2
    exit 1
fi

if ! command -v "$JAVA_BIN" >/dev/null 2>&1; then
    echo "Error: Java binary not found: $JAVA_BIN" >&2
    exit 1
fi

JAVA_VER_OUT="$("$JAVA_BIN" -version 2>&1)"
JAVA_MAJOR="$(printf '%s\n' "$JAVA_VER_OUT" | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -n 1)"
if [[ -z "$JAVA_MAJOR" || "$JAVA_MAJOR" -lt 25 ]]; then
    echo "Error: JDK 25 or newer is required for -XX:AOTCache (detected: ${JAVA_MAJOR:-unknown})." >&2
    printf '%s\n' "$JAVA_VER_OUT" >&2
    exit 1
fi

COMMON_JVM=("-XX:+UseCompactObjectHeaders")
if [[ -n "$LIBDEFLATE" ]]; then
    if [[ ! -f "$LIBDEFLATE" ]]; then
        echo "Error: libdeflate library not found: $LIBDEFLATE" >&2
        exit 1
    fi
    LIBDEFLATE="$(cd "$(dirname "$LIBDEFLATE")" && pwd)/$(basename "$LIBDEFLATE")"
    COMMON_JVM+=("--enable-native-access=ALL-UNNAMED" "-Dpillowmc.libdeflate=$LIBDEFLATE")
fi

TMP_DIR="$(mktemp -d "$(dirname "$OUT")/.pillow-aot-XXXXXX")"
cleanup() {
    if [[ -n "$SRV_PID" ]] && kill -0 "$SRV_PID" 2>/dev/null; then
        kill "$SRV_PID" 2>/dev/null || true
        wait "$SRV_PID" 2>/dev/null || true
    fi
    if [[ "$KEEP_TEMP" -eq 0 && -d "$TMP_DIR" ]]; then
        rm -rf "$TMP_DIR"
    fi
}
trap cleanup EXIT INT TERM

TRAIN_DIR="$TMP_DIR/train"
mkdir -p "$TRAIN_DIR"
printf 'eula=true\n' > "$TRAIN_DIR/eula.txt"
cat > "$TRAIN_DIR/server.properties" <<'EOF'
server-ip=127.0.0.1
server-port=0
online-mode=false
enable-query=false
enable-rcon=false
level-seed=424242
motd=PillowMC AOT Training
view-distance=6
simulation-distance=6
spawn-protection=0
pause-when-empty-seconds=0
EOF

AOT_CONF="$TMP_DIR/training.aotconfig"
TMP_CACHE="$TMP_DIR/pillow.aot"

echo "[1/3] Recording JDK $JAVA_MAJOR AOT training run..."
PIPE_IN="$TMP_DIR/stdin.fifo"
mkfifo "$PIPE_IN"

(
    cd "$TRAIN_DIR"
    "$JAVA_BIN" "${COMMON_JVM[@]}" -Xms512M "-Xmx$HEAP" \
        -XX:AOTMode=record "-XX:AOTConfiguration=$AOT_CONF" \
        -jar "$JAR" --nogui < "$PIPE_IN"
) > "$TMP_DIR/train.log" 2>&1 &
SRV_PID=$!

exec 3>"$PIPE_IN"

READY=0
DEADLINE=$((SECONDS + 180))
while kill -0 "$SRV_PID" 2>/dev/null; do
    if grep -qE 'Done \([0-9.]+s\)!' "$TMP_DIR/train.log" 2>/dev/null; then
        READY=1
        break
    fi
    if [[ "$SECONDS" -ge "$DEADLINE" ]]; then
        echo "Error: Training server timed out waiting for startup." >&2
        tail -n 40 "$TMP_DIR/train.log" >&2 || true
        exit 1
    fi
    sleep 0.25
done

if [[ "$READY" -ne 1 ]]; then
    echo "Error: Training server exited before reaching Done." >&2
    tail -n 40 "$TMP_DIR/train.log" >&2 || true
    exit 1
fi

if [[ "$WARMUP_PREGEN" -eq 1 ]]; then
    printf 'pillow pregen 0 0 96 world\n' >&3
    PREGEN_DEADLINE=$((SECONDS + 90))
    while kill -0 "$SRV_PID" 2>/dev/null; do
        if grep -qE 'Pregen .* done:|chunks/s\)|Pregen .* failed|must be integers|Unknown world|Usage: /pillow pregen|Unknown command' "$TMP_DIR/train.log" 2>/dev/null; then
            break
        fi
        if [[ "$SECONDS" -ge "$PREGEN_DEADLINE" ]]; then
            printf 'pillow pregen cancel\n' >&3
            sleep 1
            break
        fi
        sleep 0.25
    done
fi

printf 'stop\n' >&3
exec 3>&-

if ! wait "$SRV_PID"; then
    SRV_PID=""
    echo "Error: Training server exited with non-zero status." >&2
    tail -n 40 "$TMP_DIR/train.log" >&2 || true
    exit 1
fi
SRV_PID=""

if [[ ! -s "$AOT_CONF" ]]; then
    echo "Error: HotSpot did not produce $AOT_CONF." >&2
    exit 1
fi

echo "[2/3] Assembling AOT cache..."
if ! (
    cd "$TRAIN_DIR"
    "$JAVA_BIN" "${COMMON_JVM[@]}" -Xms512M "-Xmx$HEAP" \
        -XX:AOTMode=create "-XX:AOTConfiguration=$AOT_CONF" \
        "-XX:AOTCache=$TMP_CACHE" -Xlog:aot=info \
        -jar "$JAR" --nogui
) > "$TMP_DIR/create.log" 2>&1; then
    echo "Error: AOT assembly failed." >&2
    tail -n 40 "$TMP_DIR/create.log" >&2 || true
    exit 1
fi

if [[ ! -s "$TMP_CACHE" ]]; then
    echo "Error: Failed to assemble AOT cache." >&2
    tail -n 40 "$TMP_DIR/create.log" >&2 || true
    exit 1
fi

LINKED="$(sed -nE 's/.*aot-linked = *([0-9]+).*/\1/p' "$TMP_DIR/create.log" | head -n 1)"
PROFILES="$(sed -nE 's/.*MethodTrainingData *= *([0-9]+).*/\1/p' "$TMP_DIR/create.log" | head -n 1)"
if [[ -z "$LINKED" || "$LINKED" -le 0 ]]; then
    echo "Error: AOT cache contains zero linked classes." >&2
    tail -n 40 "$TMP_DIR/create.log" >&2 || true
    exit 1
fi

echo "[3/3] Verifying strict AOT load..."
VERIFY_LOG="$TMP_DIR/verify.log"
if ! (
    cd "$TRAIN_DIR"
    "$JAVA_BIN" "${COMMON_JVM[@]}" -Xms512M "-Xmx$HEAP" -DbundlerMainClass= \
        -XX:AOTMode=on "-XX:AOTCache=$TMP_CACHE" -Xlog:aot=info \
        -jar "$JAR" --nogui
) > "$VERIFY_LOG" 2>&1; then
    echo "Error: Strict AOT verification exited non-zero." >&2
    cat "$VERIFY_LOG" >&2 || true
    exit 1
fi

if ! grep -q 'Using AOT-linked classes: true' "$VERIFY_LOG"; then
    echo "Error: Strict AOT verification failed (did not report 'Using AOT-linked classes: true')." >&2
    cat "$VERIFY_LOG" >&2 || true
    exit 1
fi

mv -f "$TMP_CACHE" "$OUT"
CACHE_SIZE_MB="$(awk -v b="$(wc -c < "$OUT")" 'BEGIN { printf "%.1f", b / 1048576 }')"

echo ""
echo "PillowMC AOT cache ready!"
echo "  Cache file:      $OUT (${CACHE_SIZE_MB} MiB)"
echo "  Linked classes:  ${LINKED}"
echo "  Method profiles: ${PROFILES:-unknown}"
echo ""
echo "Launch PillowMC with:"
if [[ -n "$LIBDEFLATE" ]]; then
    printf '  java -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED -Dpillowmc.libdeflate=%s -Xms512M -Xmx%s -XX:AOTCache=%s -jar %s --nogui\n' \
        "$(shell_quote "$LIBDEFLATE")" "$HEAP" "$(shell_quote "$OUT")" "$(shell_quote "$JAR")"
else
    printf '  java -XX:+UseCompactObjectHeaders -Xms512M -Xmx%s -XX:AOTCache=%s -jar %s --nogui\n' \
        "$HEAP" "$(shell_quote "$OUT")" "$(shell_quote "$JAR")"
fi
echo ""
echo "Note: Do NOT combine -XX:AOTCache with --add-modules=jdk.incubator.vector on JDK 25."

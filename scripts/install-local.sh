#!/usr/bin/env bash
set -euo pipefail

# Build and install idempiere-cli (plus short 'idp' alias) from a local git clone.
# Usage: ./scripts/install-local.sh [--native] [--skip-build] [--install-dir=/path] [--no-alias]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
INSTALL_DIR="${INSTALL_DIR:-${HOME}/.local/bin}"
NATIVE=false
SKIP_BUILD=false
INSTALL_ALIAS=true

for arg in "$@"; do
    case "$arg" in
        --native)
            NATIVE=true
            ;;
        --skip-build)
            SKIP_BUILD=true
            ;;
        --no-alias)
            INSTALL_ALIAS=false
            ;;
        --install-dir=*)
            INSTALL_DIR="${arg#*=}"
            ;;
        -h|--help)
            echo "Usage: ./scripts/install-local.sh [--native] [--skip-build] [--install-dir=/path] [--no-alias]"
            echo ""
            echo "Options:"
            echo "  --native              Build GraalVM native executable (-Pnative)"
            echo "  --skip-build          Reuse already built target/ artifacts"
            echo "  --install-dir=/path   Target bin directory (default: ~/.local/bin)"
            echo "  --no-alias            Do not create the short 'idp' symlink"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 1
            ;;
    esac
done

mkdir -p "$INSTALL_DIR"
TARGET_BIN="${INSTALL_DIR}/idempiere-cli"
ALIAS_BIN="${INSTALL_DIR}/idp"

if [ "$SKIP_BUILD" = false ]; then
    echo "Building idempiere-cli from ${REPO_ROOT}..."
    if [ "$NATIVE" = true ]; then
        (cd "$REPO_ROOT" && ./mvnw package -Pnative -DskipTests)
    else
        (cd "$REPO_ROOT" && ./mvnw package -DskipTests)
    fi
fi

if [ "$NATIVE" = true ]; then
    RUNNER="${REPO_ROOT}/target/idempiere-cli-1.0.0-SNAPSHOT-runner"
    if [ ! -x "$RUNNER" ]; then
        RUNNER="$(find "${REPO_ROOT}/target" -maxdepth 1 -type f -name '*-runner' -perm -u+x | head -n 1 || true)"
    fi
    if [ -z "$RUNNER" ] || [ ! -x "$RUNNER" ]; then
        echo "Error: Native runner not found under ${REPO_ROOT}/target. Run without --skip-build." >&2
        exit 1
    fi
    cp "$RUNNER" "$TARGET_BIN"
    chmod +x "$TARGET_BIN"
    echo "Installed native binary: ${TARGET_BIN}"
else
    QUARKUS_JAR="${REPO_ROOT}/target/quarkus-app/quarkus-run.jar"
    if [ ! -f "$QUARKUS_JAR" ]; then
        echo "Error: ${QUARKUS_JAR} not found. Run without --skip-build." >&2
        exit 1
    fi
    cat > "$TARGET_BIN" <<EOF
#!/usr/bin/env bash
exec java -jar "${QUARKUS_JAR}" "\$@"
EOF
    chmod +x "$TARGET_BIN"
    echo "Installed JVM launcher: ${TARGET_BIN} -> ${QUARKUS_JAR}"
fi

if [ "$INSTALL_ALIAS" = true ]; then
    if [ ! -e "$ALIAS_BIN" ] || [ -L "$ALIAS_BIN" ]; then
        ln -sf "$TARGET_BIN" "$ALIAS_BIN"
        echo "Installed short alias:  ${ALIAS_BIN} -> ${TARGET_BIN}"
    else
        echo "Warning: Skipping 'idp' alias because non-symlink ${ALIAS_BIN} already exists."
    fi
fi

if [[ ":${PATH}:" != *":${INSTALL_DIR}:"* ]]; then
    echo ""
    echo "Note: ${INSTALL_DIR} is not currently in your PATH. Add it with:"
    echo "  export PATH=\"\$PATH:${INSTALL_DIR}\""
fi

echo ""
echo "Verification:"
echo -n "  idempiere-cli --version => "
"$TARGET_BIN" --version
if [ "$INSTALL_ALIAS" = true ] && [ -x "$ALIAS_BIN" ]; then
    echo -n "  idp --version           => "
    "$ALIAS_BIN" --version
fi

#!/bin/bash
set -e

# iDempiere CLI Installer
# Usage: curl -fsSL https://raw.githubusercontent.com/devcoffee/idempiere-cli/main/install.sh | bash

REPO="${REPO:-devcoffee/idempiere-cli}"
INSTALL_DIR="${INSTALL_DIR:-/usr/local/bin}"
BINARY_NAME="idempiere-cli"
ALIAS_NAME="idp"
INSTALL_ALIAS="${INSTALL_ALIAS:-true}"

# Colors for output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m' # No Color

info() {
    echo -e "${GREEN}[INFO]${NC} $1"
}

warn() {
    echo -e "${YELLOW}[WARN]${NC} $1"
}

error() {
    echo -e "${RED}[ERROR]${NC} $1"
    exit 1
}

# Detect OS
detect_os() {
    case "$(uname -s)" in
        Linux*)     echo "linux";;
        Darwin*)    echo "darwin";;
        MINGW*|MSYS*|CYGWIN*) echo "windows";;
        *)          error "Unsupported operating system: $(uname -s)";;
    esac
}

# Detect architecture
detect_arch() {
    case "$(uname -m)" in
        x86_64|amd64)   echo "amd64";;
        arm64|aarch64)  echo "arm64";;
        *)              error "Unsupported architecture: $(uname -m)";;
    esac
}

# Get latest release version from GitHub
get_latest_version() {
    curl -sL "https://api.github.com/repos/${REPO}/releases/latest" | \
        grep '"tag_name":' | \
        sed -E 's/.*"v([^"]+)".*/\1/' || echo ""
}

# Download and install
install() {
    local os=$(detect_os)
    local arch=$(detect_arch)
    local version="${VERSION:-$(get_latest_version)}"

    if [ -z "$version" ]; then
        error "Could not determine latest version. Please specify VERSION=x.x.x"
    fi

    info "Installing idempiere-cli v${version} for ${os}-${arch}..."

    local filename="idempiere-cli-${os}-${arch}"
    if [ "$os" = "windows" ]; then
        filename="${filename}.exe"
    fi

    local url="https://github.com/${REPO}/releases/download/v${version}/${filename}"

    info "Downloading from: ${url}"

    # Create temp directory
    local tmpdir=$(mktemp -d)
    trap "rm -rf $tmpdir" EXIT

    # Download binary
    if command -v curl &> /dev/null; then
        curl -fsSL "$url" -o "${tmpdir}/${filename}" || error "Download failed. Check if the release exists."
    elif command -v wget &> /dev/null; then
        wget -q "$url" -O "${tmpdir}/${filename}" || error "Download failed. Check if the release exists."
    else
        error "Neither curl nor wget found. Please install one of them."
    fi

    # Make executable (not needed for Windows but doesn't hurt)
    chmod +x "${tmpdir}/${filename}"

    # Determine install location
    local target_dir="$INSTALL_DIR"
    local target_file="${target_dir}/${BINARY_NAME}"

    if [ "$os" = "windows" ]; then
        target_file="${target_file}.exe"
    fi

    # Check if we can write to the install directory
    if [ ! -w "$target_dir" ]; then
        warn "Cannot write to ${target_dir}, trying ~/.local/bin instead"
        target_dir="${HOME}/.local/bin"
        mkdir -p "$target_dir"
        target_file="${target_dir}/${BINARY_NAME}"
        if [ "$os" = "windows" ]; then
            target_file="${target_file}.exe"
        fi
    fi

    # Install
    info "Installing to: ${target_file}"
    mv "${tmpdir}/${filename}" "$target_file"

    # Optionally install short 'idp' alias alongside idempiere-cli
    if [ "$INSTALL_ALIAS" = "true" ]; then
        local alias_file="${target_dir}/${ALIAS_NAME}"
        if [ "$os" = "windows" ]; then
            alias_file="${alias_file}.exe"
            if [ ! -e "$alias_file" ]; then
                cp "$target_file" "$alias_file"
                info "Installed short alias: ${alias_file}"
            else
                warn "Skipping '${ALIAS_NAME}' alias because ${alias_file} already exists."
            fi
        else
            if [ ! -e "$alias_file" ] || [ -L "$alias_file" ]; then
                ln -sf "$target_file" "$alias_file"
                info "Installed short alias: ${alias_file} -> ${target_file}"
            else
                warn "Skipping '${ALIAS_NAME}' alias because non-symlink ${alias_file} already exists."
            fi
        fi
    fi

    # Verify installation
    if [ -x "$target_file" ]; then
        info "Installation successful!"
        echo ""

        # On Windows, check if VC++ Runtime is available by trying to run the binary
        if [ "$os" = "windows" ]; then
            if ! "$target_file" --version &> /dev/null; then
                warn "The binary requires Visual C++ Redistributable to run."
                echo ""
                echo "Install it with:"
                echo ""
                echo "  winget install Microsoft.VCRedist.2015+.x64"
                echo ""
                echo "Or download from: https://aka.ms/vs/17/release/vc_redist.x64.exe"
                echo ""
            fi
        fi

        # Check if directory is in PATH and offer to add it permanently
        if [[ ":$PATH:" != *":${target_dir}:"* ]]; then
            warn "${target_dir} is not in your PATH"
            echo ""

            # Detect shell profile file
            local shell_profile=""
            local shell_name=$(basename "$SHELL")
            case "$shell_name" in
                zsh)  shell_profile="$HOME/.zshrc" ;;
                bash)
                    if [ -f "$HOME/.bashrc" ]; then
                        shell_profile="$HOME/.bashrc"
                    elif [ -f "$HOME/.bash_profile" ]; then
                        shell_profile="$HOME/.bash_profile"
                    else
                        shell_profile="$HOME/.bashrc"
                    fi
                    ;;
                *)    shell_profile="$HOME/.profile" ;;
            esac

            local path_line="export PATH=\"\$PATH:${target_dir}\""

            # Check if not running in a pipe (interactive terminal)
            if [ -t 0 ]; then
                echo -n "Add ${target_dir} to PATH in ${shell_profile}? [Y/n] "
                read -r answer
                if [ "$answer" != "n" ] && [ "$answer" != "N" ]; then
                    echo "" >> "$shell_profile"
                    echo "# idempiere-cli" >> "$shell_profile"
                    echo "$path_line" >> "$shell_profile"
                    info "Added to ${shell_profile}. Restart your terminal or run:"
                    echo ""
                    echo "  source ${shell_profile}"
                    echo ""
                else
                    echo ""
                    echo "Add it manually to ${shell_profile}:"
                    echo ""
                    echo "  echo '${path_line}' >> ${shell_profile}"
                    echo ""
                fi
            else
                # Running in pipe (curl | bash), add automatically
                echo "" >> "$shell_profile"
                echo "# idempiere-cli" >> "$shell_profile"
                echo "$path_line" >> "$shell_profile"
                info "Added to ${shell_profile}. Restart your terminal or run:"
                echo ""
                echo "  source ${shell_profile}"
                echo ""
            fi
        fi

        echo "Run 'idempiere-cli doctor' (or 'idp doctor') to verify your environment."
        echo ""
    else
        error "Installation failed"
    fi
}

# Show help
show_help() {
    echo "iDempiere CLI Installer"
    echo ""
    echo "Usage:"
    echo "  curl -fsSL https://raw.githubusercontent.com/${REPO}/main/install.sh | bash"
    echo ""
    echo "Options (via environment variables):"
    echo "  VERSION=x.x.x       Install specific version (default: latest)"
    echo "  INSTALL_DIR=/path   Install to specific directory (default: /usr/local/bin)"
    echo "  INSTALL_ALIAS=false Skip installing the short 'idp' alias (default: true)"
    echo "  REPO=owner/repo     Override GitHub repository (default: devcoffee/idempiere-cli)"
    echo ""
    echo "Examples:"
    echo "  # Install latest version"
    echo "  curl -fsSL https://raw.githubusercontent.com/${REPO}/main/install.sh | bash"
    echo ""
    echo "  # Install specific version"
    echo "  curl -fsSL https://raw.githubusercontent.com/${REPO}/main/install.sh | VERSION=1.0.0 bash"
    echo ""
    echo "  # Install to custom directory"
    echo "  curl -fsSL https://raw.githubusercontent.com/${REPO}/main/install.sh | INSTALL_DIR=~/.local/bin bash"
}

# Main
case "${1:-}" in
    -h|--help)
        show_help
        ;;
    *)
        echo ""
        echo "  _     _                       _                        _ _ "
        echo " (_)   | |                     (_)                      | (_)"
        echo "  _  __| | ___ _ __ ___  _ __   _  ___ _ __ ___    ___| |_ "
        echo " | |/ _\` |/ _ \\ '_ \` _ \\| '_ \\ | |/ _ \\ '__/ _ \\  / __| | |"
        echo " | | (_| |  __/ | | | | | |_) || |  __/ | |  __/ | (__| | |"
        echo " |_|\\__,_|\\___|_| |_| |_| .__/ |_|\\___|_|  \\___|  \\___|_|_|"
        echo "                        | |                                 "
        echo "                        |_|    Developer CLI for iDempiere  "
        echo ""
        install
        ;;
esac

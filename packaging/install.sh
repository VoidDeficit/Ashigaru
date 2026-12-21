#!/bin/sh
# Installs for the current user only.
set -eu
cd "$(dirname "$0")/.."
cargo build --release --locked
bin="$HOME/.local/bin/ashigaru"
apps="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
install -Dm755 target/release/ashigaru "$bin"
mkdir -p "$apps"
sed "s|^Exec=.*|Exec=\"$bin\"|" packaging/ashigaru.desktop > "$apps/ashigaru.desktop"
echo "Installiert: $bin"

#!/data/data/com.termux/files/usr/bin/bash
# Loads the newest successful Android build from GitHub Actions and opens the installer.
# All CI builds are signed with the stored Ashigaru key, so the APK installs over the previous
# version and keeps its settings. One-time setup: gh auth login (with access to the repo).
set -e
cd "${ASHIGARU_REPO:-$HOME/projects/ashigaru}"
echo "Suche den neuesten erfolgreichen Build …"
id=$(gh run list --workflow android.yml --status success --limit 1 --json databaseId --jq '.[0].databaseId')
if [ -z "$id" ] || [ "$id" = "null" ]; then
    echo "Kein erfolgreicher Android-Build gefunden. Erst pushen oder: gh workflow run android.yml"
    exit 1
fi
d="${PREFIX:-/data/data/com.termux/files/usr}/tmp/ashigaru-update"
rm -rf "$d"
mkdir -p "$d"
if ! gh run download "$id" -n ashigaru-apk -D "$d"; then
    echo "Artifact von Lauf $id nicht mehr da (GitHub hebt es nur eine Weile auf)."
    echo "Neu bauen:  gh workflow run android.yml   und danach das Skript nochmal starten."
    exit 1
fi
cp "$d/app-debug.apk" "$HOME/ashigaru.apk"
echo "Neue Version geladen (CI-Lauf $id). Installer wird geöffnet …"
termux-open "$HOME/ashigaru.apk"

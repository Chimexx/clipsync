#!/bin/bash
# Builds ClipSync.app and packs it into ClipSync.dmg with an Applications shortcut.
# Usage: ./make-dmg.sh
set -euo pipefail
cd "$(dirname "$0")"
./build-app.sh
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
ditto ClipSync.app "$STAGE/ClipSync.app"
ln -s /Applications "$STAGE/Applications"
hdiutil create -volname ClipSync -srcfolder "$STAGE" -format UDZO -ov ClipSync.dmg
echo "Built $(pwd)/ClipSync.dmg"

#!/bin/bash
# Builds ClipSync.app (a menu bar app with no Dock icon), signed ad hoc so it runs on this Mac.
# Needs Xcode or the Command Line Tools. Usage: ./build-app.sh   then   open ClipSync.app
set -euo pipefail
cd "$(dirname "$0")"
# A universal build needs the full Xcode; with only the Command Line Tools, build for this Mac.
ARCHS=()
if xcodebuild -version >/dev/null 2>&1; then ARCHS=(--arch arm64 --arch x86_64); fi
swift build -c release ${ARCHS[@]+"${ARCHS[@]}"}
BIN=$(swift build -c release ${ARCHS[@]+"${ARCHS[@]}"} --show-bin-path)/ClipSync
APP=ClipSync.app
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp "$BIN" "$APP/Contents/MacOS/ClipSync"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>app.clipsync.mac</string>
  <key>CFBundleName</key><string>ClipSync</string>
  <key>CFBundleExecutable</key><string>ClipSync</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>1.0</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>LSUIElement</key><true/>
  <key>NSHighResolutionCapable</key><true/>
</dict></plist>
PLIST
codesign --force --sign - "$APP"
echo "Built $(pwd)/$APP"

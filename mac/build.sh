#!/bin/sh
# Builds PhoneCam.app with swiftc only (no Xcode project).
#   ARCHS="arm64 x86_64"   universal build
#   SIGN_ID="Apple Development: …" TEAM_ID=ABCDE12345   sign with a real Apple team (enables the
#                          camera extension on any Mac); default is ad-hoc signing.
set -e
cd "$(dirname "$0")"
VERSION=${VERSION:-1.0}
ARCHS=${ARCHS:-$(uname -m)}
SIGN_ID=${SIGN_ID:--}
GROUP=${TEAM_ID:-phonecam}.com.phonecam.mac.camera   # app group = mach service prefix
APP=build/PhoneCam.app
EXT_ID=com.phonecam.mac.camera
EXT=$APP/Contents/Library/SystemExtensions/$EXT_ID.systemextension
SDK=$(xcrun --sdk macosx --show-sdk-path)

compile() { # name output sources…
  name=$1; out=$2; shift 2
  for arch in $ARCHS; do
    xcrun swiftc -O -sdk "$SDK" -target "$arch-apple-macos13.0" "$@" -o "build/$name-$arch"
  done
  lipo -create -output "$out" build/$name-*
}

plist() { # file, then key/value XML
  f=$1; shift
  { echo '<?xml version="1.0" encoding="UTF-8"?>'
    echo '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">'
    echo '<plist version="1.0"><dict>'; echo "$@"; echo '</dict></plist>'; } > "$f"
}

rm -rf build && mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$EXT/Contents/MacOS"
compile PhoneCam "$APP/Contents/MacOS/PhoneCam" -parse-as-library App/*.swift
compile installer "$APP/Contents/MacOS/phonecam-camera-installer" Activator/main.swift
compile extension "$EXT/Contents/MacOS/$EXT_ID" Extension/main.swift

plist "$APP/Contents/Info.plist" "
  <key>CFBundleIdentifier</key><string>com.phonecam.mac</string>
  <key>CFBundleName</key><string>PhoneCam</string>
  <key>CFBundleDisplayName</key><string>PhoneCam</string>
  <key>CFBundleExecutable</key><string>PhoneCam</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>$VERSION</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>LSApplicationCategoryType</key><string>public.app-category.video</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSCameraUsageDescription</key><string>PhoneCam sends your phone's video to its virtual camera.</string>"

plist "$EXT/Contents/Info.plist" "
  <key>CFBundleIdentifier</key><string>$EXT_ID</string>
  <key>CFBundleName</key><string>PhoneCam Camera</string>
  <key>CFBundleDisplayName</key><string>PhoneCam</string>
  <key>CFBundleExecutable</key><string>$EXT_ID</string>
  <key>CFBundlePackageType</key><string>SYSX</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>$VERSION</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>NSSystemExtensionUsageDescription</key><string>Lets video apps use your phone as a webcam.</string>
  <key>CMIOExtension</key><dict><key>CMIOExtensionMachServiceName</key><string>$GROUP</string></dict>"

plist build/extension.entitlements "
  <key>com.apple.security.app-sandbox</key><true/>
  <key>com.apple.security.application-groups</key><array><string>$GROUP</string></array>"
plist build/installer.entitlements "
  <key>com.apple.developer.system-extension.install</key><true/>"

# App icon (drawn by a tiny script, no image assets in the repo).
xcrun swift Icon/make-icon.swift build/AppIcon.iconset >/dev/null && iconutil -c icns build/AppIcon.iconset -o "$APP/Contents/Resources/AppIcon.icns"

# The Mac app installs the phone app over USB, so ship the APK inside it (and adb, if given).
[ -f ../android/build/PhoneCam.apk ] && cp ../android/build/PhoneCam.apk "$APP/Contents/Resources/"
[ -n "$BUNDLE_ADB" ] && cp "$BUNDLE_ADB" "$APP/Contents/Resources/adb"

# Sign inside-out. Timestamps/hardened runtime only matter for notarized builds.
codesign --force --sign "$SIGN_ID" --entitlements build/extension.entitlements "$EXT"
codesign --force --sign "$SIGN_ID" --entitlements build/installer.entitlements "$APP/Contents/MacOS/phonecam-camera-installer"
codesign --force --sign "$SIGN_ID" "$APP"
du -sh "$APP" | awk '{print "built", $2, $1}'

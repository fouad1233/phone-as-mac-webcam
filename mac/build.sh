#!/bin/sh
# Builds PhoneCam.app with swiftc only (no Xcode project). ARCHS="arm64 x86_64" for a universal build.
set -e
cd "$(dirname "$0")"
VERSION=${VERSION:-1.0}
ARCHS=${ARCHS:-$(uname -m)}
APP=build/PhoneCam.app
SDK=$(xcrun --sdk macosx --show-sdk-path)

rm -rf build && mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
for arch in $ARCHS; do
  xcrun swiftc -O -sdk "$SDK" -target "$arch-apple-macos13.0" -parse-as-library \
    -o "build/PhoneCam-$arch" App/*.swift
done
lipo -create -output "$APP/Contents/MacOS/PhoneCam" build/PhoneCam-*

cat > "$APP/Contents/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>com.phonecam.mac</string>
  <key>CFBundleName</key><string>PhoneCam</string>
  <key>CFBundleDisplayName</key><string>PhoneCam</string>
  <key>CFBundleExecutable</key><string>PhoneCam</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>$VERSION</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>LSApplicationCategoryType</key><string>public.app-category.video</string>
  <key>NSHighResolutionCapable</key><true/>
</dict></plist>
EOF

# The Mac app installs the phone app over USB, so ship the APK inside it.
[ -f ../android/build/PhoneCam.apk ] && cp ../android/build/PhoneCam.apk "$APP/Contents/Resources/"
codesign --force --sign - "$APP"
du -sh "$APP" | awk '{print "built", $2, $1}'

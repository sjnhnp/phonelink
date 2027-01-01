#!/usr/bin/env bash
# 构建未签名 IPA（需 macOS 与 Xcode 16+），由用户自行签名或侧载。
set -euo pipefail
cd "$(dirname "$0")/../ios"
rm -rf build/Payload
xcodebuild -project PhoneLink.xcodeproj -target PhoneLink -configuration Release -sdk iphoneos \
  SYMROOT="$PWD/build" OBJROOT="$PWD/build/obj" CODE_SIGNING_ALLOWED=NO -quiet build
APP=build/Release-iphoneos/PhoneLink.app
VERSION=$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' "$APP/Info.plist")
IPA="build/phonelink-ios-v${VERSION}-unsigned.ipa"
mkdir -p build/Payload
cp -R "$APP" build/Payload/
rm -f "$IPA"
(cd build && zip -qry "$(basename "$IPA")" Payload)
rm -rf build/Payload
echo "ios/$IPA"

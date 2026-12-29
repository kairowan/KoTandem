#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
if [ "$(uname -s):$(uname -m)" != Darwin:arm64 ]; then
    echo "iOS requires an Apple Silicon Mac with Xcode." >&2
    exit 1
fi
dest="generic/platform=iOS Simulator"
if [ "$1" = run-ios ]; then
    device=${IOS_SIMULATOR_UDID:-$(xcrun simctl list devices available | awk -F '[()]' '
        /^    iPhone/ && /\(Booted\)/ { print $(NF-3); found=1; exit }
        /^    iPhone/ && !first { first=$(NF-3) }
        END { if (!found) print first }
    ')}
    if [ -z "$device" ]; then
        echo "Create an iPhone simulator in Xcode > Window > Devices and Simulators, then retry." >&2
        exit 1
    fi
    dest="platform=iOS Simulator,id=$device"
fi
xcodebuild -project "ios/@AppPrefix@.xcodeproj" -scheme "@AppPrefix@" -configuration Debug \
    -destination "$dest" -derivedDataPath "$PWD/build/ios" build
app="$PWD/build/ios/Build/Products/Debug-iphonesimulator/@AppPrefix@.app"
if [ "$1" = run-ios ]; then
    xcrun simctl bootstatus "$device" -b
    open -a Simulator --args -CurrentDeviceUDID "$device"
    xcrun simctl install "$device" "$app"
    xcrun simctl launch "$device" "@pkg@.ios"
else
    echo "$app"
fi

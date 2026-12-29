#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ] && [ -f local.properties ]; then
    sdk=$(sed -n 's/^sdk.dir=//p' local.properties)
fi
if [ -z "$sdk" ]; then
    case "$(uname -s)" in
        Darwin) sdk="$HOME/Library/Android/sdk" ;;
        Linux) sdk="$HOME/Android/Sdk" ;;
    esac
fi
if [ -d "$sdk" ]; then
    export ANDROID_HOME="$sdk"
    PATH="$sdk/platform-tools:$PATH"
fi
if [ "$1" = run-android ]; then
    if ! command -v adb >/dev/null || ! adb get-state >/dev/null; then
        echo "Start an emulator in Android Studio > Device Manager. For multiple devices set ANDROID_SERIAL." >&2
        exit 1
    fi
    adb reverse tcp:@port@ tcp:@port@
fi
./gradlew --configuration-cache --console=plain -PkoTarget=jvm -PkoMobile=android :android:assembleDebug
apk=android/build/outputs/apk/debug/android-debug.apk
if [ "$1" = run-android ]; then
    adb install -r "$apk"
    adb shell am start -W -n "@pkg@.android/@pkg@.android.app.MainActivity"
else
    echo "$apk"
fi

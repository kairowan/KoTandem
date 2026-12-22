#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
case "$(uname -s):$(uname -m)" in
    Darwin:arm64)
        target=macosArm64
        if [ -z "${DEVELOPER_DIR:-}" ] && [ "$(xcode-select -p)" = /Library/Developer/CommandLineTools ] &&
            [ -d /Applications/Xcode.app/Contents/Developer ]; then
            export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
        fi ;;
    Linux:x86_64) target=linuxX64 ;;
    Linux:aarch64) target=linuxArm64 ;;
    *) echo "Unsupported host" >&2; exit 2 ;;
esac
./gradlew --configuration-cache --console=plain "-PkoTarget=$target" checkContractCompatibility linkDebugExecutable
echo "server/build/bin/$target/debugExecutable/server.kexe"
echo "client/build/bin/$target/debugExecutable/client.kexe"

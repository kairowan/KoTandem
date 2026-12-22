#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"

usage() {
    echo "Usage: ./build.sh one core|server|monitoring|backend [target] [debug|release]
       ./build.sh all|rebuild [target] [debug|release]
       ./build.sh test [target]
Targets: jvm (default), macosArm64, linuxX64, linuxArm64. JVM libraries have no release variant." >&2
    exit 2
}

mode=${1:-}
case "$mode" in
    one)
        case "${2:-}" in core|server|monitoring|backend) module=$2 ;; *) usage ;; esac
        shift 2 ;;
    all|rebuild|test) module=backend; shift ;;
    *) usage ;;
esac
[ "$#" -le 2 ] || usage
target=${1:-jvm}
case "$target" in
    jvm) suffix=Jvm ;;
    macosArm64) suffix=MacosArm64 ;;
    linuxX64) suffix=LinuxX64 ;;
    linuxArm64) suffix=LinuxArm64 ;;
    *) usage ;;
esac
case "${2:-debug}" in
    debug) variant=Debug ;;
    release) [ "$module" = backend ] && [ "$target" != jvm ] || usage; variant=Release ;;
    *) usage ;;
esac
if [ "$mode" = test ]; then
    [ "$#" -le 1 ] || usage
    case "$target:$(uname -s):$(uname -m)" in
        jvm:*|macosArm64:Darwin:arm64|linuxX64:Linux:x86_64) ;;
        *) echo "Unsupported test host for $target. Run the executable on its target." >&2; exit 2 ;;
    esac
    set -- "${target}Test"
else
    task="compileKotlin$suffix"
    if [ "$target" = jvm ]; then
        task=jvmJar
    elif [ "$module" = backend ]; then
        task="link${variant}Executable$suffix"
    fi
    set -- ":$module:$task"
    if [ "$mode" != one ]; then
        # Gradle 任务选择器遍历所有子项目，也覆盖入口未引用的库。
        set -- "compileKotlin$suffix" "$@"
        if [ "$target" = jvm ]; then set -- jvmJar; fi
    fi
fi
if [ "$mode" = rebuild ]; then
    set -- --rerun-tasks --no-build-cache "$@"
fi
exec ./gradlew "-PexampleTarget=$target" --console=plain --configuration-cache "$@"

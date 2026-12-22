#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"

usage() {
    echo 'Usage: ./build.sh one MODULE [TARGET] [debug|release]
       ./build.sh all|rebuild [TARGET] [debug|release]
       ./build.sh test [TARGET]
       ./build.sh smoke [debug|release]
       ./build.sh package [TARGET] [debug|release]
       ./build.sh postgres|sync|redis|scaffold|ci
Targets: jvm, macosArm64, linuxX64, linuxArm64, iosArm64, iosSimulatorArm64, js' >&2
    exit 2
}

host=jvm
case "$(uname -s):$(uname -m)" in
    Darwin:arm64) host=macosArm64 ;;
    Linux:x86_64) host=linuxX64 ;;
    Linux:aarch64) host=linuxArm64 ;;
esac
mode=${1:-}
module=
case "$mode" in
    one)
        case "${2:-}" in
            kotandem-cli|kotandem-gradle-plugin)
                [ "$#" -le 3 ] && [ "${3:-jvm}" = jvm ] || usage
                if [ "$2" = kotandem-cli ]; then
                    exec ./gradlew -p "$2" --console=plain --configuration-cache installDist
                fi
                exec ./gradlew -p "$2" --console=plain --configuration-cache validatePlugins jar ;;
            kotandem-config|kotandem-cache|kotandem-cache-redis|kotandem-monitoring|kotandem-codegen|kotandem-core|kotandem-contract|kotandem-rpc|kotandem-server|kotandem-auth|kotandem-sync|kotandem-client|kotandem-data|kotandem-data-postgres|kotandem-data-sqlite|kotandem-data-mysql|kotandem-scheduler|kotandem-declarative|kotandem-file|kotandem-offline|user-contract|user-service|backend|user-client) module=$2 ;;
            *) usage ;;
        esac
        shift 2 ;;
    postgres|sync|redis|scaffold|ci) [ "$#" = 1 ] && [ "$host" != jvm ] || usage; shift ;;
    all|rebuild|test|smoke|package) shift ;;
    *) usage ;;
esac
if [ "$mode" = ci ]; then
    ./gradlew --console=plain --configuration-cache -PkoTarget=jvm checkStandards
    python3 tools/test_standards.py
    ./build.sh test jvm
    ./build.sh test "$host"
    ./build.sh smoke
    python3 tools/test_faults.py "$host"
    python3 tools/test_soak.py "$host" --storage memory --hours 0.002 --workers 2 --health-interval 100
    ./build.sh postgres
    ./build.sh sync
    ./build.sh redis
    ./build.sh scaffold
    ./build.sh one kotandem-cli jvm
    python3 tools/test_cli.py --no-build
    ./build.sh package "$host" debug
    python3 tools/test_release.py "$host" debug
    echo "KoTandem CI acceptance passed: $host"
    exit 0
fi
if [ "$mode" = smoke ]; then
    [ "$#" -le 1 ] && [ "$host" != jvm ] || usage
    set -- "$host" "${1:-debug}"
fi
[ "$#" -le 2 ] || usage
target=${1:-$host}
if [ "$module" = kotandem-codegen ]; then
    target=${1:-jvm}
    [ "$target" = jvm ] || usage
fi
if [ "$mode" = test ] && [ "$#" = 0 ]; then target=jvm; fi
case "$target" in
    jvm) suffix=Jvm ;;
    macosArm64) [ "$host" = macosArm64 ] || usage; suffix=MacosArm64 ;;
    linuxX64) suffix=LinuxX64 ;;
    linuxArm64) suffix=LinuxArm64 ;;
    iosArm64) [ "$host" = macosArm64 ] || usage; suffix=IosArm64 ;;
    iosSimulatorArm64) [ "$host" = macosArm64 ] || usage; suffix=IosSimulatorArm64 ;;
    js) suffix=Js ;;
    *) usage ;;
esac
case "$target:$module" in
    js:kotandem-cache*|ios*:kotandem-cache*|jvm:kotandem-cache-redis) usage ;;
    js:kotandem-config|ios*:kotandem-config|js:kotandem-monitoring|ios*:kotandem-monitoring|js:kotandem-auth|ios*:kotandem-auth|jvm:kotandem-data-postgres|js:kotandem-data*|ios*:kotandem-data*) usage ;;
    js:backend|ios*:backend|js:user-service|ios*:user-service|js:kotandem-server|ios*:kotandem-server) usage ;;
esac
if [ "$target" = macosArm64 ] || [ "$target" = iosSimulatorArm64 ] || [ "$target" = iosArm64 ]; then
    if [ -z "${DEVELOPER_DIR:-}" ] && [ "$(xcode-select -p)" = /Library/Developer/CommandLineTools ] &&
        [ -d /Applications/Xcode.app/Contents/Developer ]; then
        export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
    fi
fi

if [ "$mode" = scaffold ]; then exec python3 tools/test_scaffold.py "$host"; fi
if [ "$mode" = package ]; then
    case "$target" in macosArm64|linuxX64|linuxArm64) ;; *) usage ;; esac
fi
if [ "$mode" = package ] && [ "$#" -le 1 ]; then set -- "$target" release; fi
variant=${2:-debug}
case "$variant" in debug) kind=Debug ;; release) kind=Release ;; *) usage ;; esac
if [ "$mode" = test ]; then
    [ "$#" -le 1 ] || usage
    case "$target" in
        jvm) ;;
        macosArm64|linuxX64) [ "$target" = "$host" ] || usage ;;
        *) echo "Use a supported test host or run the native smoke check." >&2; exit 2 ;;
    esac
    set -- "${target}Test"
else
    compile="compileKotlin$suffix"
    if [ "$target" = jvm ]; then compile=jvmJar; fi
    link="link${kind}Executable$suffix"
    case "$target" in
        jvm|ios*|js) [ "$variant" = debug ] || usage; link= ;;
    esac
    if [ "$mode" = one ]; then
        case "$module" in
            backend|user-client) [ -n "$link" ] || [ "$module" != backend ] || usage
                set -- ":$module:${link:-$compile}" ;;
            *) [ "$variant" = debug ] || usage; set -- ":$module:$compile" ;;
        esac
    else
        set -- "$compile"
        if [ -n "$link" ]; then set -- "$@" "$link"; fi
    fi
fi
if [ "$mode" = redis ]; then
    set -- "$@" -PkoRedisTest=true ":kotandem-cache-redis:linkDebugTest$suffix"
fi
if [ "$mode" = postgres ] || [ "$mode" = sync ] || [ "$mode" = redis ]; then
    set -- "$@" -PkoPostgresTest=true ":kotandem-data-postgres:linkDebugTest$suffix"
fi
if [ "$mode" = package ]; then set -- ":backend:$link" ":user-client:$link"; fi
if [ "$mode" = rebuild ]; then set -- --rerun-tasks --no-build-cache "$@"; fi
if [ -n "${KOTANDEM_VERSION:-}" ]; then
    ./gradlew --console=plain --configuration-cache "-PkoTarget=$target" "-PkoVersion=$KOTANDEM_VERSION" "$@"
else
    ./gradlew --console=plain --configuration-cache "-PkoTarget=$target" "$@"
fi
if [ "$mode" = package ]; then
    if [ -n "${KOTANDEM_VERSION:-}" ]; then
        exec python3 tools/package_release.py "$target" "$variant" --version "$KOTANDEM_VERSION"
    fi
    exec python3 tools/package_release.py "$target" "$variant"
fi
if [ "$mode" = smoke ]; then exec python3 tools/test_native.py "$target" "$variant"; fi
if [ "$mode" = postgres ]; then exec python3 tools/test_postgres.py "$target"; fi
if [ "$mode" = sync ]; then exec python3 tools/test_postgres.py "$target" --sync; fi
if [ "$mode" = redis ]; then exec python3 tools/test_postgres.py "$target" --redis; fi

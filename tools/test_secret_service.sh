#!/bin/sh
# Optional second argument runs the Linux CLI and backend against the same private service.
set -eu
test_binary=${1:?Pass the Linux kotandem-offline integration test executable}
test -x "$test_binary"
umask 077
home=$(mktemp -d)
trap 'rm -rf -- "$home"' EXIT
mkdir "$home/run" "$home/data"
env -i PATH="$PATH" HOME="$home" XDG_RUNTIME_DIR="$home/run" XDG_DATA_HOME="$home/data" \
    dbus-run-session -- /bin/sh -ec '
        gnome-keyring-daemon --components=secrets --unlock </proc/sys/kernel/random/uuid >/dev/null
        export KOTANDEM_TEST_SECRET_SERVICE=1
        suite=io.kotandem.offline.store.LinuxSecretStoreTest
        "$1" --ktest_filter="$suite.write"
        DBUS_SESSION_BUS_ADDRESS="unix:path=$HOME/missing" "$1" --ktest_filter="$suite.unavailable"
        "$1" --ktest_filter="$suite.reopen"
        if [ -n "$2" ]; then
            if [ -n "$3" ]; then export KOTANDEM_PG_BIN="$3"; fi
            python3 "$4/test_keychain.py" "$2"
        fi
    ' sh "$test_binary" "${2:-}" "${KOTANDEM_PG_BIN:-}" "$(dirname "$0")" >"$home/result" || { cat "$home/result"; exit 1; }
cat "$home/result"
# A regular unit-test executable would otherwise pass an empty filter.
for method in write unavailable reopen; do
    grep -Fq "[       OK ] io.kotandem.offline.store.LinuxSecretStoreTest.$method " "$home/result"
done

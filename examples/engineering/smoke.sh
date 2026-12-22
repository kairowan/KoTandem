#!/usr/bin/env sh
# 在目标主机验证可执行文件与日志契约，不调用 Gradle 或 Java。
set -eu
case "$#" in
    1|2) binary=$1; id=${2:-local} ;;
    *) echo 'Usage: ./smoke.sh ./backend.kexe [buildId]' >&2; exit 2 ;;
esac
case "$id" in ''|*[!a-zA-Z0-9._-]*) echo 'Invalid buildId' >&2; exit 2 ;; esac
[ "${#id}" -le 64 ] || exit 2
actual=$("$binary")
expected=$(printf '{"build_id":"%s","event":"%s"}\n' "$id" monitor.started "$id" server.ready "$id" monitor.stopped)
if [ "$actual" != "$expected" ]; then
    echo 'Unexpected event stream or build ID' >&2
    exit 1
fi
printf '%s\n' "$actual"

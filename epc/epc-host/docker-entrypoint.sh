#!/usr/bin/env bash
# EPC control plane node. JVM_AOT_DIR: see jvm-aot.sh.
set -euo pipefail
. /usr/local/bin/jvm-aot.sh
# shellcheck disable=SC2046
exec java $(jvm_aot_opts /work) $(jvm_preload_opts) $(jvm_jfr_opts) -jar /work/quarkus-run.jar "$@"

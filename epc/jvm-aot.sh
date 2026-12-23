# Sourced by the container entry points. Start the JVM from an AOT cache (JEP 514, JEP 515): the classes and the method
# profiles of an earlier run. Without it the first transaction of a node takes seconds instead of milliseconds, longer
# than the peers' timers (GTPv2-C T3, SIP T1, Gx Tx).
#
#   JVM_AOT_DIR    directory that survives the container; unset = no cache
#   JVM_AOT_NAME   one name per role: the profile of an HSS is of no use to a PGW
#
# The first run with a new image records the cache when the JVM ends (give the container time to stop). Later runs use it.
# The file name depends on the jars and the JVM, so a new image never sees an old cache.
jvm_aot_opts() {
    # A diagnostic JFR run starts without the AOT cache: the JVM disables JFR while it records a cache ("JFR will be
    # disabled during CDS dumping") and refuses a cache recorded without jdk.jfr ("Mismatched values for property
    # jdk.module.addmods"), seen 2026-12-23.
    [ -n "${JVM_JFR_DIR:-}" ] && return 0
    [ -n "${JVM_AOT_DIR:-}" ] && mkdir -p "$JVM_AOT_DIR" 2>/dev/null || return 0
    key=$( { find "$1" -name '*.jar' -printf '%P %s %T@\n' | sort; java -version 2>&1 | grep -v '^Picked up'; } | cksum | cut -d' ' -f1)
    cache="$JVM_AOT_DIR/${JVM_AOT_NAME:-app}-$key.aot"
    # A container killed while it was writing leaves a truncated file: only a cache the JVM accepts is taken over.
    rm -f "$cache.new.config" # left by a JVM that was killed while it recorded
    if [ -s "$cache.new" ]; then
        if java -XX:AOTMode=on -XX:AOTCache="$cache.new" -cp "$1/quarkus-run.jar" -version >/dev/null 2>&1; then
            mv -f "$cache.new" "$cache"
        else
            rm -f "$cache.new"
        fi
    fi
    if [ -s "$cache" ]; then
        echo "-XX:AOTCache=$cache"
    else
        echo "-XX:AOTCacheOutput=$cache.new"
    fi
}

# Optional diagnostic (off by default): JVM_JFR_DIR set = record a Java Flight Recording of the whole run into
# $JVM_JFR_DIR/$JVM_AOT_NAME.jfr, written when the JVM ends. Used to attribute first-transaction time (W30 / P1-24).
jvm_jfr_opts() {
    [ -n "${JVM_JFR_DIR:-}" ] && mkdir -p "$JVM_JFR_DIR" 2>/dev/null || return 0
    echo "-XX:StartFlightRecording=filename=$JVM_JFR_DIR/${JVM_AOT_NAME:-app}.jfr,settings=profile,dumponexit=true"
}

# Class list (W30 / P1-24): the classes this role loaded in its previous run. ClassPreloader loads them again at the next
# start, before the node takes traffic, so its first transaction does not read classes from the jars (on the lab's
# rotational docker disk one such read took 20-310 ms; the first CCR spent 1.65 s and the first AIR 2.1 s in them,
# JFR 2026-12-23). Unlike the AOT cache the list is keyed by role only: class names survive a new image.
# One file per JVM (%p): with -XX:AOTCacheOutput the JVM starts a second JVM at exit to assemble the cache (JEP 514); it
# inherits -Xlog and would otherwise archive the run's list to "<file>.0" and overwrite it with its own short one.
jvm_preload_opts() {
    [ -n "${JVM_AOT_DIR:-}" ] && mkdir -p "$JVM_AOT_DIR" 2>/dev/null || return 0
    list="$JVM_AOT_DIR/${JVM_AOT_NAME:-app}.classes"
    if ls "$list"-* >/dev/null 2>&1; then
        cat "$list"-* > "$list.prev" 2>/dev/null || true
        rm -f "$list"-*
    fi
    rm -f "$list" "$list".[0-9]*  # written by the first version of this function
    [ -s "$list.prev" ] && echo "-Djvm.preload.list=$list.prev"
    echo "-Xlog:class+load=info:file=$list-%p:none"
}

# epc-upd: C GTP-U user plane daemon + EPC host JVM (one image).
# Build context is epc/:
#   docker build -f upd/Dockerfile -t epc-upd .
FROM eclipse-temurin:25-jdk-jammy AS build

RUN apt-get update \
    && apt-get install -y --no-install-recommends gcc libc6-dev make \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /build
COPY upd/src/ ./src/
COPY upd/Makefile ./
RUN make BDIR=/out all

FROM eclipse-temurin:25-jdk-jammy

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl iproute2 iptables \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /work
COPY epc-host/target/quarkus-app/ /work/
COPY upd/entrypoint.sh /usr/local/bin/epc-upd-entrypoint
COPY --from=build /out/epc-upd /usr/local/bin/epc-upd
COPY jvm-aot.sh /usr/local/bin/jvm-aot.sh
RUN chmod +x /usr/local/bin/epc-upd-entrypoint

EXPOSE 8099 2152/udp

# Budget widened turn 7 (2026-12-19): see epc-host/Dockerfile (cold JVM > 40s+8x10s).
HEALTHCHECK --interval=10s --timeout=5s --start-period=180s --retries=20 \
  CMD curl -fsS http://127.0.0.1:8099/epc/status || exit 1

ENTRYPOINT ["/usr/local/bin/epc-upd-entrypoint"]

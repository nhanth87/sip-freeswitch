# EPC host — one image, HSS / SGW-C / PGW-C via EPC_ROLE_* flags. JDK 25.
# NOTE: JDK base, not JRE — ra-diameter's Corsac DiameterParser registers AVPs
# through javax.tools.JavaCompiler at runtime; a JRE image NPEs in
# loadClassesWithCompiler and the Diameter RA never activates (2026-08-23 wire).
# Prefers a pre-built tree: (cd epc && mvn -pl epc-host -am package)
FROM eclipse-temurin:25-jdk-jammy

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /work
COPY epc-host/target/quarkus-app/ /work/

EXPOSE 8099 3868 2123/udp 8805/udp

# Budget widened turn 7 (2026-12-19): cold JVMs on this 4-core box exceed 40s+8x10s to
# healthy under load, so compose --wait aborted runs whose nodes turned healthy seconds
# later (P1-24). Startup patience only; the probe itself is unchanged.
HEALTHCHECK --interval=10s --timeout=5s --start-period=180s --retries=20 \
  CMD curl -fsS http://127.0.0.1:8099/epc/status || exit 1

COPY jvm-aot.sh /usr/local/bin/jvm-aot.sh
COPY epc-host/docker-entrypoint.sh /usr/local/bin/epc-host-entrypoint
RUN chmod +x /usr/local/bin/epc-host-entrypoint
ENTRYPOINT ["/usr/local/bin/epc-host-entrypoint"]

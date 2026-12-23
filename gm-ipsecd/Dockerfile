# gm-ipsecd: the Gm IPsec SA daemon (C, xfrm backend). Slice A only; the JVM
# (slice B) drives it over a unix socket. Build context is gm-ipsecd/.
#   docker build -t gm-ipsecd .
FROM debian:bookworm-slim AS build

RUN apt-get update \
    && apt-get install -y --no-install-recommends gcc libc6-dev libmnl-dev make \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /build
COPY src/ ./src/
COPY tests/ ./tests/
COPY Makefile ./
RUN make BDIR=/out all

FROM debian:bookworm-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends libmnl0 iproute2 \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build /out/gm-ipsecd /usr/local/bin/gm-ipsecd

# Programming xfrm needs CAP_NET_ADMIN; the container gets its own netns via
# compose `cap_add: NET_ADMIN` (no compose wiring is in this tree yet).
ENTRYPOINT ["/usr/local/bin/gm-ipsecd", "--sock", "/run/gm-ipsecd.sock"]

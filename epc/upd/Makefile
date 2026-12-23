CC ?= cc
CFLAGS ?= -std=c17 -Wall -Wextra -Werror -O2 -D_GNU_SOURCE
SAN_FLAGS = -fsanitize=address,undefined -fno-omit-frame-pointer -g -O1
BDIR ?= .tmp
BIN = $(BDIR)/epc-upd
SAN_BIN = $(BDIR)/epc-upd-asan
UNIT = $(BDIR)/unit
SRC = src/util.c src/gtpu.c src/flow.c src/qer.c src/session.c \
      src/control.c src/datapath.c
HDR = src/upd.h

.PHONY: all unit test e2e e2e-san check clean

all: $(BIN)

unit: $(UNIT)

$(BDIR):
	mkdir -p $(BDIR)

$(BIN): src/main.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) -I src -o $@ src/main.c $(SRC)

$(SAN_BIN): src/main.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) $(SAN_FLAGS) -I src -o $@ src/main.c $(SRC)

$(UNIT): tests/unit.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) $(SAN_FLAGS) -I src -o $@ tests/unit.c $(SRC)

# Unit tests run with ASan/UBSan and leak detection; e2e drives the real
# daemon over real sockets (TUN part under unshare -Urn when available).
test: $(UNIT) $(BIN)
	ASAN_OPTIONS=detect_leaks=1:abort_on_error=1 ./$(UNIT)
	python3 tests/e2e.py
	bash -n entrypoint.sh

e2e: $(BIN)
	python3 tests/e2e.py

# Same e2e against an ASan/UBSan build of the daemon itself.
e2e-san: $(SAN_BIN)
	ASAN_OPTIONS=detect_leaks=1:abort_on_error=1 \
	    EPC_UPD_BIN=$(abspath $(SAN_BIN)) python3 tests/e2e.py

check: test e2e-san

clean:
	rm -rf $(BDIR)

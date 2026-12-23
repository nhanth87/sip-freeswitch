CC ?= cc
CFLAGS ?= -std=c17 -Wall -Wextra -Werror -O2 -D_GNU_SOURCE
SAN_FLAGS = -fsanitize=address,undefined -fno-omit-frame-pointer -g -O1
BDIR ?= .tmp
BIN = $(BDIR)/gm-ipsecd
SAN_BIN = $(BDIR)/gm-ipsecd-asan
UNIT = $(BDIR)/unit
SRC = src/util.c src/backend.c src/xfrm.c src/sa.c src/control.c
HDR = src/gmid.h
LDLIBS = -lmnl

.PHONY: all unit test e2e e2e-san check clean

all: $(BIN)

unit: $(UNIT)

$(BDIR):
	mkdir -p $(BDIR)

$(BIN): src/main.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) -I src -o $@ src/main.c $(SRC) $(LDLIBS)

$(SAN_BIN): src/main.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) $(SAN_FLAGS) -I src -o $@ src/main.c $(SRC) $(LDLIBS)

$(UNIT): tests/unit.c $(SRC) $(HDR) | $(BDIR)
	$(CC) $(CFLAGS) $(SAN_FLAGS) -I src -o $@ tests/unit.c $(SRC) $(LDLIBS)

# Unit tests run under ASan/UBSan with leak detection; e2e drives the real
# daemon over a real unix socket and checks the resulting `ip xfrm` state in a
# user+network namespace (unshare -Urn) where available.
test: $(UNIT) $(BIN)
	ASAN_OPTIONS=detect_leaks=1:abort_on_error=1 ./$(UNIT)
	python3 tests/e2e.py

e2e: $(BIN)
	python3 tests/e2e.py

e2e-san: $(SAN_BIN)
	ASAN_OPTIONS=detect_leaks=1:abort_on_error=1 \
	    GM_IPSECD_BIN=$(abspath $(SAN_BIN)) python3 tests/e2e.py

check: test e2e-san

clean:
	rm -rf $(BDIR)

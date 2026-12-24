.PHONY: help dev lint fmt test test-integration build clean dist archive check-tag release publish install
.DEFAULT_GOAL := help

SCALA_CLI := scala-cli --power
# Where to find libraries outside the default places, for example: --native-compile -I/x/include --native-linking -L/x/lib
NATIVE_FLAGS ?=
PROGRAM_VERSION := $(shell awk -F'"' '/val ProgramVersion/ {print $$2}' src/main/scala/org/bargsten/rudy/Cli.scala)
# Shown by rudy --version. Empty outside of a git repository.
COMMIT := $(shell git describe --always --dirty --abbrev=7 --exclude='*' 2>/dev/null)
PACKAGE = $(SCALA_CLI) package . $(NATIVE_FLAGS) $(if $(COMMIT),--project-version $(COMMIT))
PLATFORM := $(shell uname -sm | tr 'A-Z ' 'a-z-')
# Names as in autoconf: sudo make install prefix=/usr/local
prefix = $(HOME)/.local
exec_prefix = $(prefix)
bindir = $(exec_prefix)/bin

help: ## this help
	@awk 'BEGIN {FS = ":.*?## "} /^[a-zA-Z0-9._-]+:.*?## / {printf "\033[1m\033[36m%-38s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

dev: ## build an unoptimised binary, target/rudy
	mkdir -p target
	$(PACKAGE) -o target/rudy -f < /dev/null

lint: ## check formatting
	$(SCALA_CLI) fmt --check . < /dev/null

fmt: ## format the sources
	$(SCALA_CLI) fmt . < /dev/null

test: ## run the unit tests on Scala Native
	$(SCALA_CLI) test . $(NATIVE_FLAGS) < /dev/null

# IntegrationSuite is skipped without RUDY_BINARY. scala-cli cannot select suites on Native, so the unit tests run too.
test-integration: dev ## run all tests, also those of the binary against local git repositories
	RUDY_BINARY=$(abspath target/rudy) $(SCALA_CLI) test . $(NATIVE_FLAGS) < /dev/null

build: ## compile
	$(SCALA_CLI) compile . $(NATIVE_FLAGS) < /dev/null

clean: ## delete build output
	$(SCALA_CLI) clean . < /dev/null
	rm -rf target dist

dist: lint test-integration ## build the optimised binary, dist/rudy
	mkdir -p dist
	$(PACKAGE) --native-mode release-fast -o dist/rudy -f < /dev/null

# Does not depend on dist, so that a failed upload can be retried.
archive: ## pack dist/rudy for the releases page (needs make dist)
	@test -f dist/rudy || { echo "run make dist first" >&2; exit 1; }
	@test "$$(dist/rudy --version)" = "$(PROGRAM_VERSION)$(if $(COMMIT), ($(COMMIT)))" || \
	  { echo "dist/rudy was not built from this commit: run make dist" >&2; exit 1; }
	tar -czf dist/rudy-$(PROGRAM_VERSION)-$(PLATFORM).tar.gz LICENSE THIRD-PARTY-LICENSES -C dist rudy

check-tag: ## check that TAG is the version of the sources, or a release candidate of it
	@case "$(TAG)" in "v$(PROGRAM_VERSION)"|"v$(PROGRAM_VERSION)-rc"*) ;; *) echo "usage: make check-tag TAG=v$(PROGRAM_VERSION)" >&2; exit 1;; esac

release: ## build for macOS, tag main and start the Linux build: make VERSION=v0.1.0 release
	@test -n "$(VERSION)" || { echo "usage: make VERSION=v$(PROGRAM_VERSION) release" >&2; exit 1; }
	./script/release "$(VERSION)"

# Does not depend on dist: script/release built it from the tagged commit.
publish: ## complete the draft release and make it public: make VERSION=v0.1.0 publish
	@test -n "$(VERSION)" || { echo "usage: make VERSION=v$(PROGRAM_VERSION) publish" >&2; exit 1; }
	./script/publish "$(VERSION)"

# Does not depend on dist, so that sudo never builds.
install: ## install dist/rudy to prefix/bin, by default ~/.local/bin (needs make dist)
	@test -f dist/rudy || { echo "run make dist first" >&2; exit 1; }
	mkdir -p "$(DESTDIR)$(bindir)"
	install -m 755 dist/rudy "$(DESTDIR)$(bindir)/rudy"

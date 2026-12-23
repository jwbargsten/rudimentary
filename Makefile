.PHONY: help dev lint fmt test test-integration build clean dist install
.DEFAULT_GOAL := help

SCALA_CLI := scala-cli --power
# Names as in autoconf: sudo make install prefix=/usr/local
prefix = $(HOME)/.local
exec_prefix = $(prefix)
bindir = $(exec_prefix)/bin

help: ## this help
	@awk 'BEGIN {FS = ":.*?## "} /^[a-zA-Z0-9._-]+:.*?## / {printf "\033[1m\033[36m%-38s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

dev: ## build an unoptimised binary, target/rudy
	mkdir -p target
	$(SCALA_CLI) package . -o target/rudy -f < /dev/null

lint: ## check formatting
	$(SCALA_CLI) fmt --check . < /dev/null

fmt: ## format the sources
	$(SCALA_CLI) fmt . < /dev/null

test: ## run the unit tests on Scala Native
	$(SCALA_CLI) test . < /dev/null

# IntegrationSuite is skipped without RUDY_BINARY. scala-cli cannot select suites on Native, so the unit tests run too.
test-integration: dev ## run all tests, also those of the binary against local git repositories
	RUDY_BINARY=$(abspath target/rudy) $(SCALA_CLI) test . < /dev/null

build: ## compile
	$(SCALA_CLI) compile . < /dev/null

clean: ## delete build output
	$(SCALA_CLI) clean . < /dev/null
	rm -rf target dist

dist: lint test-integration ## build the optimised binary, dist/rudy
	mkdir -p dist
	$(SCALA_CLI) package . --native-mode release-fast -o dist/rudy -f < /dev/null

# Does not depend on dist, so that sudo never builds.
install: ## install dist/rudy to prefix/bin, by default ~/.local/bin (needs make dist)
	@test -f dist/rudy || { echo "run make dist first" >&2; exit 1; }
	mkdir -p "$(DESTDIR)$(bindir)"
	install -m 755 dist/rudy "$(DESTDIR)$(bindir)/rudy"

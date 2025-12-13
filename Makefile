.PHONY: all clean test help build fmt

.DEFAULT_GOAL := help

COMMIT_ID=$(shell git rev-parse --short=8 HEAD || echo dev)

build: ## build the solution
	cargo build

release: ## build the solution using the release profile
	cargo build --release

test: ## run tests
	cargo test

fmt: ## format and lint
	cargo clippy --fix --allow-dirty
	cargo fmt

lint: ## check linting (for use in e.g. ci/cd)
	cargo clippy

clean: ## clean and remove dist dir
	cargo clean
	rm -rf ./dist

help: ## this help
	@awk 'BEGIN {FS = ":.*?## "} /^[a-zA-Z0-9._-]+:.*?## / {printf "\033[1m\033[36m%-38s\033[0m %s\n", $$1, $$2}' $(MAKEFILE_LIST)

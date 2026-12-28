#!/usr/bin/env bash
# Local verification gate: the checks a green CI run would perform, runnable without CI.
#
#   ./scripts/verify.sh          # Script checks, Java, frontend type/unit checks, whitespace
#   ./scripts/verify.sh --e2e    # additionally runs the Playwright suite (packages a jar; see note)
#
# Note: --e2e packages target/*.jar. Never run it over a JAR used by a live service.
# Use an isolated checkout and output path for verification builds.
# PostgreSQL contracts require SBA_POSTGRES_TEST_* locally; CI always supplies its disposable service.
# The restore contract also needs matching pg_dump and pg_restore clients on PATH.
#
# Install as a pre-push hook (runs the default set before every push):
#   git config core.hooksPath scripts/git-hooks
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
RUN_E2E=false
for arg in "$@"; do
    case "$arg" in
    --e2e) RUN_E2E=true ;;
    -h | --help)
        sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    *)
        echo "unknown argument: $arg" >&2
        exit 2
        ;;
    esac
done

step() { printf '\n==> %s\n' "$*"; }

step "Offline lifecycle rehearsal"
python3 -B -m unittest discover -s scripts/lifecycle -p 'test_*.py'

step "Evaluation harness contracts (no model calls)"
python3 -B -m unittest discover -s scripts/benchmarks/blackbox_memory -p 'test_*.py'
python3 -B -m unittest discover -s scripts/evaluation -p 'test_*.py'

step "git diff --check (whitespace errors in tracked changes)"
git diff --check
git diff --cached --check

step "Tracked public-repository data"
python3 -B -m unittest discover -s scripts/privacy -p 'test_*.py'
python3 -B scripts/privacy/public_privacy.py

step "Hook durability and deployment recovery"
./scripts/test-agent-hook.sh
./scripts/test-recall-hook.sh
./scripts/test-deploy-local.sh
python3 -B scripts/chatgpt_mcp/test_launch_labels.py

step "Cloud startup configuration guard (offline)"
python3 -B -m unittest discover -s scripts/cloud -p 'cloud_entrypoint_test.py'

step "Database snapshot safety (offline fixtures)"
python3 -B -m unittest discover -s scripts/storage -p 'test_*.py'

step "Demo launcher isolation (no service or model calls)"
python3 -B -m unittest discover -s scripts/demo -p 'test_*.py'

step "Java suite: ./mvnw -B -q test"
./mvnw -B -q test

step "Frontend: eslint"
(cd frontend && npm run lint --silent)

step "Frontend: prettier --check"
(cd frontend && npm run format:check --silent)

step "Frontend type check and packaged asset comparison"
./scripts/check-frontend-assets.sh

step "Frontend: vitest"
(cd frontend && npm test --silent)

if [ "$RUN_E2E" = true ]; then
    step "Frontend: Playwright e2e (packages a jar)"
    (cd frontend && npm run e2e)
fi

step "verify.sh passed"

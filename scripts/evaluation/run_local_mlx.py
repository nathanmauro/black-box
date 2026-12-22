#!/usr/bin/env python3
"""Run the resumption evaluation against a throwaway local MLX model server.

Starts mlx_lm.server on a free loopback port with Hugging Face offline flags, runs
resumption_eval.py into a fresh private folder, then stops the server. The manifest
(questions and answer key) stays private and outside Git; only its path is passed in.

    python3 scripts/evaluation/run_local_mlx.py
    python3 scripts/evaluation/run_local_mlx.py --dry-run
"""

import argparse
import glob
import hashlib
import json
import os
import socket
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
EVAL_HOME = Path.home() / ".local/share/blackbox-evaluation"
DEFAULT_MANIFEST = EVAL_HOME / "questions" / "real-five-20260918.json"
DEFAULT_MODEL = Path.home() / ".lmstudio/models/lmstudio-community/Qwen3-4B-Instruct-2507-MLX-4bit"
LMSTUDIO_MLX_PYTHON = (
    "~/.lmstudio/extensions/backends/vendor/_amphibian/app-mlx-generate-*/bin/python"
)
OFFLINE_FLAGS = ("HF_HUB_OFFLINE", "TRANSFORMERS_OFFLINE", "HF_HUB_DISABLE_TELEMETRY")
STARTUP_SECONDS = 180


def find_mlx_python():
    """Prefer an explicit interpreter, else the newest LM Studio MLX backend."""
    explicit = os.environ.get("BLACKBOX_EVAL_MLX_PYTHON")
    if explicit:
        return explicit

    candidates = sorted(glob.glob(os.path.expanduser(LMSTUDIO_MLX_PYTHON)))
    if candidates:
        return candidates[-1]

    return sys.executable


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def wait_until_ready(server, origin):
    deadline = time.monotonic() + STARTUP_SECONDS
    while time.monotonic() < deadline:
        if server.poll() is not None:
            raise RuntimeError("local model server exited during startup; see runtime log")

        try:
            urllib.request.urlopen(origin + "/v1/models", timeout=1).close()
            return
        except OSError:
            time.sleep(1)

    raise RuntimeError("local model server did not start in time")


def write_private_json(path, payload):
    opener = lambda name, flags: os.open(name, flags, 0o600)
    with open(path, "x", opener=opener) as handle:
        json.dump(payload, handle, indent=2)


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--model", type=Path, default=DEFAULT_MODEL)
    parser.add_argument("--mlx-python", default=find_mlx_python())
    parser.add_argument("--output-root", type=Path, default=EVAL_HOME)
    parser.add_argument("--timeout", type=float, default=120)
    parser.add_argument("--dry-run", action="store_true", help="print the plan and exit")
    return parser.parse_args()


def main():
    args = parse_args()
    run_dir = args.output_root / "runs" / (time.strftime("%Y-%m-%d-%H%M%S") + "-mlx")
    results = run_dir / "results"
    runtime = run_dir / "runtime"
    port = free_port()
    origin = f"http://127.0.0.1:{port}"

    plan = {
        "manifest": str(args.manifest),
        "model": str(args.model),
        "mlx_python": args.mlx_python,
        "results": str(results),
        "runtime_log": str(runtime / "mlx-runtime.log"),
    }
    if args.dry_run:
        print(json.dumps(plan, indent=2))
        return 0

    for required in (args.manifest, args.model / "model.safetensors", Path(args.mlx_python)):
        if not required.exists():
            raise SystemExit(f"missing: {required}")

    run_dir.mkdir(mode=0o700, parents=True)

    runtime.mkdir(mode=0o700)
    env = {**os.environ, **{flag: "1" for flag in OFFLINE_FLAGS}}
    server_cmd = [
        args.mlx_python,
        "-m",
        "mlx_lm",
        "server",
        "--model",
        str(args.model),
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
        "--log-level",
        "ERROR",
        "--prompt-cache-size",
        "0",
    ]

    with open(runtime / "mlx-runtime.log", "x") as log:
        server = subprocess.Popen(server_cmd, env=env, stdout=log, stderr=log)
        try:
            print(f"starting {args.model.name} on {origin} ...", flush=True)
            wait_until_ready(server, origin)
            weights = (args.model / "model.safetensors").read_bytes()
            write_private_json(
                runtime / "mlx-runtime-receipt.json",
                {
                    **plan,
                    "port": port,
                    "pid": server.pid,
                    "offline_flags": list(OFFLINE_FLAGS),
                    "weights_sha256": hashlib.sha256(weights).hexdigest(),
                },
            )

            eval_cmd = [
                sys.executable,
                "scripts/evaluation/resumption_eval.py",
                str(args.manifest),
                "--output",
                str(results),
                "--model-origin",
                origin,
                "--model",
                str(args.model),
                "--timeout",
                str(args.timeout),
            ]
            outcome = subprocess.run(eval_cmd, cwd=REPO)
        finally:
            server.terminate()
            try:
                server.wait(timeout=15)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()

    print(f"results: {results}")
    return outcome.returncode


if __name__ == "__main__":
    sys.exit(main())

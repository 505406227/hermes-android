"""Invoke the pinned Hermes CLI exactly as a foreground desktop gateway."""
import os
import runpy
import sys

if not sys.flags.isolated or not sys.flags.dont_write_bytecode:
    raise RuntimeError("isolated interpreter required")
if sys.argv[1:] not in (["gateway", "run", "-q"], ["gateway", "tickets", "--serve"]):
    raise RuntimeError("unexpected command")
os.environ.pop("LD_PRELOAD", None)
os.environ.pop("LD_LIBRARY_PATH", None)
sys.path[:0] = ["/app", "/deps"]
sys.argv[0] = "hermes"
runpy.run_module("hermes_cli.main", run_name="__main__")

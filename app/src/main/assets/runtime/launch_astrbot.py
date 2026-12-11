"""Launch AstrBot under the Android manager and report startup results."""
import json
import os
from pathlib import Path
import runpy
import sys
import uuid
from astrbot_update_compat import install_dashboard_setup_status, observe_startup

from astrbot_instance import AstrBotInstance, InstanceBlocked, configured_endpoint

try:
    instance_lock = AstrBotInstance().acquire(configured_endpoint())
except (InstanceBlocked, OSError):
    print("AstrBot instance guard: startup blocked; check the existing instance and dashboard port.", flush=True)
    sys.exit(73)

sys.path.insert(0, "/opt/astrbot")
nonce = os.environ["ASTRBOT_MANAGER_OBSERVATION_NONCE"]

# Use the same local-session contract as upstream AstrBot Desktop. Password
# authentication stays available for ordinary browser/LAN clients.
session = json.loads(Path("/manager/astrbot-local-session.json").read_text(encoding="utf-8"))
if (session.get("schema") != 1 or session.get("nonce") != nonce
        or not isinstance(session.get("secret"), str)
        or len(session["secret"]) != 64
        or any(char not in "0123456789abcdef" for char in session["secret"])):
    raise RuntimeError("Invalid local manager session")
os.environ["ASTRBOT_DESKTOP_MANAGED"] = "1"
os.environ["ASTRBOT_DESKTOP_SESSION_SECRET"] = session["secret"]
del session
target = Path("/manager/astrbot-startup.json")
log_policy = "pending"
restart_policy = "pending"
launch_id = uuid.uuid4().hex


def record(phase, version=""):
    temporary = target.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8") as stream:
        json.dump({"schema": 1, "nonce": nonce, "migration": phase, "version": version,
                   "logPolicy": log_policy, "restartPolicy": restart_policy,
                   "launchId": launch_id}, stream)
        stream.flush()
        os.fsync(stream.fileno())
    temporary.replace(target)


record("pending")
import runtime_bootstrap
runtime_bootstrap.initialize_runtime_bootstrap()
install_dashboard_setup_status()
from astrbot import __version__
from astrbot.core import core_lifecycle
from log_limits import install as install_log_limits
from managed_restart import install as install_restart

log_policy = install_log_limits()
restart_policy = install_restart(__version__, lambda: record("restart-requested", __version__))
record("pending", __version__)

observe_startup(core_lifecycle, lambda phase: record(phase, __version__))
if os.environ.get("ASTRBOT_MANAGER_OWNED_SERVICE") == "1":
    from dashboard_update import install as install_dashboard_update

    install_dashboard_update(nonce)

sys.argv[0] = "/opt/astrbot/main.py"
runpy.run_path(sys.argv[0], run_name="__main__")

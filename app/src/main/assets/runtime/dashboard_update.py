"""Hand authenticated dashboard updates to the Android update transaction."""
import functools
import inspect
import json
import os
import re
import time
import uuid
from pathlib import Path


STATE = Path("/manager/dashboard-update.json")
VERSION = re.compile(r"v?\d{1,5}\.\d{1,5}\.\d{1,5}(?:-(?:alpha|beta|rc)(?:\.\d{1,5})?)?", re.ASCII)
PROGRESS_ID = re.compile(r"[0-9a-zA-Z_-]{1,80}")


def read():
    try:
        with STATE.open(encoding="utf-8") as stream:
            value = json.loads(stream.read(8192))
            return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def install(nonce):
    try:
        from astrbot.dashboard.services.update_service import UpdateService, UpdateServiceError, UpdateServiceResult
    except ImportError:
        return
    original_update = getattr(UpdateService, "update_project", None)
    original_progress = getattr(UpdateService, "get_update_progress", None)
    if not inspect.iscoroutinefunction(original_update) or not callable(original_progress):
        return

    @functools.wraps(original_update)
    async def update_project(service, data):
        # The existing dashboard routes continue to enforce their authentication.
        payload = data if isinstance(data, dict) else {}
        version = payload.get("version") or "latest"
        progress_id = payload.get("progress_id") or uuid.uuid4().hex
        if not isinstance(version, str) or (version != "latest" and not VERSION.fullmatch(version)):
            raise UpdateServiceError("Invalid AstrBot release version.")
        if not isinstance(progress_id, str) or not PROGRESS_ID.fullmatch(progress_id):
            raise UpdateServiceError("Invalid update progress ID.")
        existing = read()
        if existing.get("id") == progress_id:
            return get_update_progress(service, progress_id)
        if existing.get("status") in ("queued", "running"):
            raise UpdateServiceError("An Android manager update is already running.")

        version = version.removeprefix("v")
        state = {
            "id": progress_id, "nonce": nonce, "version": version, "status": "queued",
            "previousStartTime": getattr(service.core_lifecycle, "start_time", 0),
        }
        temporary = STATE.with_suffix(".request")
        try:
            with temporary.open("w", encoding="utf-8") as stream:
                json.dump(state, stream)
                stream.flush()
                os.fsync(stream.fileno())
            temporary.replace(STATE)
        except OSError as exc:
            raise UpdateServiceError("Could not start the Android manager update.") from exc
        return UpdateServiceResult(data={"id": progress_id, "status": "running"})

    @functools.wraps(original_progress)
    def get_update_progress(service, progress_id):
        state = read()
        if state.get("id") != progress_id:
            return original_progress(service, progress_id)
        status = state["status"]
        return UpdateServiceResult(data={
            "id": progress_id,
            "version": state["version"],
            "status": status if status in ("error", "success") else "running",
            "stage": state.get("stage", "preparing"),
            "message": state.get("message", "Preparing AstrBot update…"),
            "overall_percent": state.get("percent", 0),
        })

    UpdateService.update_project = update_project
    UpdateService.get_update_progress = get_update_progress

    try:
        from astrbot.dashboard.services.stat_service import StatService
        get_start_time = StatService.get_start_time
    except (ImportError, AttributeError):
        return

    @functools.wraps(get_start_time)
    def managed_start_time(service):
        result = get_start_time(service)
        state = read()
        previous = state.get("previousStartTime")
        updated_at = state.get("updatedAt", 0)
        recent_failure = (state.get("status") == "error" and isinstance(updated_at, int)
                          and 0 <= time.time() * 1000 - updated_at < 30_000)
        # The WebUI also polls start_time. Wait for commit, or let the failure
        # progress arrive before the WebUI can interpret a rollback as success.
        if type(previous) is int and previous > 0 and (state.get("status") == "running" or recent_failure):
            result["start_time"] = previous
        return result

    if not inspect.iscoroutinefunction(get_start_time):
        StatService.get_start_time = managed_start_time

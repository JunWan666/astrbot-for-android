"""Observe upstream startup and preserve password setup for browser clients."""
import functools
import hashlib
import inspect
import logging
from contextlib import contextmanager
from contextvars import ContextVar


def observe_startup(core_lifecycle, record):
    lifecycle = getattr(core_lifecycle, "AstrBotCoreLifecycle", None)
    initialize = getattr(lifecycle, "initialize", None)
    if not inspect.iscoroutinefunction(initialize):
        record("unsupported")
        return

    observation = ContextVar("astrbot_startup_observation", default=None)
    in_migration = ContextVar("astrbot_migration_active", default=False)

    def failed():
        state = observation.get()
        if state is not None and state["active"] and not state["failed"]:
            state["failed"] = True
            record("failed")

    class MigrationErrors(logging.Filter):
        def filter(self, entry):
            path = entry.pathname.replace("\\", "/")
            if entry.levelno >= logging.ERROR and (
                in_migration.get() or "/astrbot/core/db/migration/" in path
                or path.endswith("/astrbot/core/utils/migra_helper.py")
            ):
                failed()
            return True

    @contextmanager
    def during_migration():
        token = in_migration.set(True)
        try:
            yield
        except BaseException:
            failed()
            raise
        finally:
            in_migration.reset(token)

    migrate = getattr(core_lifecycle, "migra", None)
    if callable(migrate):
        upstream_logger = getattr(migrate, "__globals__", {}).get("logger")
        if upstream_logger is not None:
            class MigrationLogger:
                def __getattr__(self, name):
                    function = getattr(upstream_logger, name)
                    if name not in ("error", "exception", "critical"):
                        return function

                    def observe_error(*args, **kwargs):
                        if in_migration.get():
                            failed()
                        return function(*args, **kwargs)

                    return observe_error

            migrate.__globals__["logger"] = MigrationLogger()

        if inspect.iscoroutinefunction(migrate):
            @functools.wraps(migrate)
            async def observed_migration(*args, **kwargs):
                with during_migration():
                    return await migrate(*args, **kwargs)

            core_lifecycle.migra = observed_migration
        else:
            core_lifecycle.migra = during_migration()(migrate)

    @functools.wraps(initialize)
    async def observed_initialize(*args, **kwargs):
        state = {"active": True, "failed": False}
        token = observation.set(state)
        logger = logging.getLogger("astrbot")
        migration_errors = MigrationErrors()
        logger.addFilter(migration_errors)
        try:
            result = await initialize(*args, **kwargs)
        except BaseException:
            failed()
            raise
        finally:
            logger.removeFilter(migration_errors)
            state["active"] = False
            observation.reset(token)
        if not state["failed"]:
            record("passed")
        return result

    lifecycle.initialize = observed_initialize


# AuthService.setup_status in the reviewed 4.29.3/4.29.4 and 4.30.0 alpha.1/beta.1
# sources reports setup_required=False for all clients when desktop sessions are enabled.
_DESKTOP_SETUP_STATUS_SHA256 = "e6de336f170963b996e5e5fb0cee10942dc42f185492c7be9f1b01adce2d1f9a"


def install_dashboard_setup_status():
    try:
        from astrbot.core.desktop_runtime import is_desktop_session_auth_enabled
        from astrbot.dashboard.services.auth_service import AuthService

        original = AuthService.setup_status
        if not inspect.iscoroutinefunction(original):
            return
        source = inspect.getsource(original)
    except (ImportError, AttributeError, OSError, TypeError):
        return
    if hashlib.sha256(source.encode("utf-8")).hexdigest() != _DESKTOP_SETUP_STATUS_SHA256:
        return

    @functools.wraps(original)
    async def setup_status(service):
        result = await original(service)
        if is_desktop_session_auth_enabled():
            # Report the real setup state to password-authenticated browsers.
            # The setup endpoint and its authentication requirements stay upstream.
            result.data["setup_required"] = await service.is_setup_required()
        return result

    AuthService.setup_status = setup_status

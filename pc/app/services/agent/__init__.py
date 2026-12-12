from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from app.config import Settings
from app.services.agent.async_worker import AsyncAgentWorkerManager, ProcessLauncher
from app.services.agent.guardrails import (
    AGENT_DISABLED_MESSAGE_ZH,
    PUBLIC_LOCK_MESSAGE_ZH,
    AgentAuditLogger,
    ConfirmationManager,
    ConfirmationStatus,
    PathSandbox,
    PathSecurityError,
    PendingAction,
    RiskLevel,
    check_public_allowed,
    discover_default_user_folders,
    is_cancel_reply,
    is_confirm_reply,
)
from app.services.agent.registry import ToolRegistry, ToolSpec
from app.services.agent.tools_files import FileTools
from app.services.agent.tools_notes_todos import (
    NotesTodosStore,
    ReminderWatcher,
    ToastFn,
    parse_chinese_time,
    send_windows_toast,
)
from app.services.agent.tools_web import DdgsSearchFn, WebTools


@dataclass
class AgentToolbox:
    """Bundled PC Agent components ready for wiring into GatewayState."""

    sandbox: PathSandbox
    audit_logger: AgentAuditLogger
    confirmations: ConfirmationManager
    notes_store: NotesTodosStore
    reminder_watcher: ReminderWatcher
    file_tools: FileTools
    web_tools: WebTools
    worker_manager: AsyncAgentWorkerManager
    registry: ToolRegistry

    def start_background_services(self) -> None:
        self.reminder_watcher.start()
        self.worker_manager.start()

    async def close(self) -> None:
        await self.reminder_watcher.stop()
        await self.worker_manager.stop()
        await self.web_tools.close()


def create_agent_toolbox(
    settings: Settings,
    *,
    sandbox: PathSandbox | None = None,
    db_path: Path | None = None,
    process_launcher: ProcessLauncher | None = None,
    toast_fn: ToastFn | None = None,
    ddgs_search_fn: DdgsSearchFn | None = None,
    worker_timeout_s: float = 300.0,
    reminder_interval_s: float = 15.0,
) -> AgentToolbox:
    """Create and wire the full guarded PC Agent toolbox (fast-track tools + slow-track worker)."""
    resolved_db = db_path or (settings.data_path / "assistant.db")
    resolved_sandbox = sandbox or PathSandbox(settings=settings)
    audit_logger = AgentAuditLogger(resolved_db)
    confirmations = ConfirmationManager(settings=settings, audit_logger=audit_logger)
    notes_store = NotesTodosStore(resolved_db)
    reminder_watcher = ReminderWatcher(
        notes_store,
        interval_s=reminder_interval_s,
        toast_fn=toast_fn,
    )
    file_tools = FileTools(resolved_sandbox)
    worker_manager = AsyncAgentWorkerManager(
        settings=settings,
        sandbox=resolved_sandbox,
        db_path=resolved_db,
        timeout_s=worker_timeout_s,
        process_launcher=process_launcher,
        toast_fn=toast_fn,
    )
    web_tools = WebTools(
        settings=settings,
        notes_store=notes_store,
        worker_manager=worker_manager,
        ddgs_search_fn=ddgs_search_fn,
    )

    registry = ToolRegistry(
        settings=settings,
        confirmations=confirmations,
        audit_logger=audit_logger,
    )
    registry.register_many(file_tools.build_tool_specs())
    registry.register_many(notes_store.build_tool_specs())
    registry.register_many(web_tools.build_tool_specs())
    registry.register_many(worker_manager.build_tool_specs())

    return AgentToolbox(
        sandbox=resolved_sandbox,
        audit_logger=audit_logger,
        confirmations=confirmations,
        notes_store=notes_store,
        reminder_watcher=reminder_watcher,
        file_tools=file_tools,
        web_tools=web_tools,
        worker_manager=worker_manager,
        registry=registry,
    )


__all__ = [
    "AGENT_DISABLED_MESSAGE_ZH",
    "PUBLIC_LOCK_MESSAGE_ZH",
    "AgentAuditLogger",
    "AgentToolbox",
    "AsyncAgentWorkerManager",
    "ConfirmationManager",
    "ConfirmationStatus",
    "FileTools",
    "NotesTodosStore",
    "PathSandbox",
    "PathSecurityError",
    "PendingAction",
    "ReminderWatcher",
    "RiskLevel",
    "ToolRegistry",
    "ToolSpec",
    "WebTools",
    "check_public_allowed",
    "create_agent_toolbox",
    "discover_default_user_folders",
    "is_cancel_reply",
    "is_confirm_reply",
    "parse_chinese_time",
    "send_windows_toast",
]

from __future__ import annotations

import asyncio
import inspect
import json
import logging
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from typing import Any

from app.config import Settings
from app.services.agent.guardrails import (
    AgentAuditLogger,
    ConfirmationManager,
    PathSecurityError,
    RiskLevel,
    check_public_allowed,
)

logger = logging.getLogger(__name__)

ToolHandler = Callable[..., Awaitable[dict[str, Any]] | dict[str, Any]]
RiskResolver = Callable[[dict[str, Any]], RiskLevel]
SummaryBuilder = Callable[[dict[str, Any]], str]
ArgsValidator = Callable[[dict[str, Any]], None]


@dataclass
class ToolSpec:
    """Declarative specification for a PC Agent tool."""

    name: str
    description: str
    parameters_schema: dict[str, Any]
    risk: RiskLevel
    handler: ToolHandler
    risk_resolver: RiskResolver | None = None
    summary_builder: SummaryBuilder | None = None
    validator: ArgsValidator | None = None
    category: str = "general"

    def effective_risk(self, arguments: dict[str, Any]) -> RiskLevel:
        if self.risk_resolver is not None:
            return self.risk_resolver(arguments)
        return self.risk

    def build_summary_zh(self, arguments: dict[str, Any]) -> str:
        if self.summary_builder is not None:
            return self.summary_builder(arguments)
        return f"执行工具 {self.name}（参数：{json.dumps(arguments, ensure_ascii=False)}）"

    def to_openai_tool(self) -> dict[str, Any]:
        return {
            "type": "function",
            "function": {
                "name": self.name,
                "description": self.description,
                "parameters": self.parameters_schema,
            },
        }


async def _invoke_tool_handler(
    handler: ToolHandler,
    arguments: dict[str, Any],
    *,
    confirmed: bool = False,
    session_id: str = "default",
) -> dict[str, Any]:
    """Call a sync or async tool handler with validated kwargs."""
    sig = inspect.signature(handler)
    params = sig.parameters
    accepts_var_kw = any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params.values())

    call_kwargs: dict[str, Any] = {}
    for k, v in arguments.items():
        if accepts_var_kw or k in params:
            call_kwargs[k] = v
    if "_confirmed" in params:
        call_kwargs["_confirmed"] = confirmed
    if "_session_id" in params:
        call_kwargs["_session_id"] = session_id

    if inspect.iscoroutinefunction(handler):
        result = await handler(**call_kwargs)
    else:
        res = await asyncio.to_thread(handler, **call_kwargs)
        result = await res if inspect.isawaitable(res) else res

    if not isinstance(result, dict):
        return {"status": "ok", "result": result}
    result.setdefault("status", "ok")
    return result


class ToolRegistry:
    """Central registry enforcing safety tiers, confirmation queuing, public lock, and auditing."""

    def __init__(
        self,
        settings: Settings | None = None,
        *,
        confirmations: ConfirmationManager | None = None,
        audit_logger: AgentAuditLogger | None = None,
    ) -> None:
        self._settings = settings
        self._tools: dict[str, ToolSpec] = {}
        if confirmations is not None:
            self.confirmations = confirmations
            self.audit_logger = audit_logger or confirmations.audit_logger
        else:
            self.confirmations = ConfirmationManager(settings=settings, audit_logger=audit_logger)
            self.audit_logger = audit_logger or self.confirmations.audit_logger

    def register(self, spec: ToolSpec) -> None:
        self._tools[spec.name] = spec

    def register_many(self, specs: list[ToolSpec]) -> None:
        for spec in specs:
            self.register(spec)

    def get(self, name: str) -> ToolSpec | None:
        return self._tools.get(name)

    def list_tools(self) -> list[ToolSpec]:
        return list(self._tools.values())

    def tool_names(self) -> list[str]:
        return list(self._tools.keys())

    def check_public_allowed(self, is_public: bool) -> tuple[bool, str]:
        return check_public_allowed(is_public, self._settings)

    def openai_tools(self) -> list[dict[str, Any]]:
        """Export registered tools in OpenAI Function Calling JSON schema format."""
        if self._settings is not None and not self._settings.pc_agent_enabled:
            return []
        return [spec.to_openai_tool() for spec in self._tools.values()]

    def agy_tools_prompt(self) -> str:
        """Render a concise tool catalog for text-protocol tool calling (e.g. AgyEngine)."""
        if self._settings is not None and not self._settings.pc_agent_enabled:
            return ""
        lines = [
            "可用本地助手工具（如需调用，请单独输出一行 `[TOOL_CALL]{\"name\":\"工具名\",\"arguments\":{...}}`）："
        ]
        for spec in self._tools.values():
            props = spec.parameters_schema.get("properties", {})
            required = set(spec.parameters_schema.get("required", []))
            arg_desc = ", ".join(
                f"{k}{'*' if k in required else ''}" for k in props.keys()
            )
            lines.append(f"- {spec.name}({arg_desc}) [{spec.risk}]: {spec.description}")
        return "\n".join(lines)

    async def _audit(
        self,
        *,
        session_id: str,
        tool_name: str,
        risk: str,
        status: str,
        is_public: bool = False,
        confirmation_id: str = "",
        arguments: dict[str, Any] | None = None,
        summary: str = "",
        undo_info: Any = None,
        error: str = "",
    ) -> None:
        if self.audit_logger is None:
            return
        try:
            await asyncio.to_thread(
                self.audit_logger.log,
                session_id=session_id,
                tool_name=tool_name,
                risk=risk,
                status=status,
                is_public=is_public,
                confirmation_id=confirmation_id,
                arguments=arguments,
                summary=summary,
                undo_info=undo_info,
                error=error,
            )
        except Exception as exc:
            logger.warning("Failed to write agent audit log: %s", exc)

    def make_tool_executor(
        self,
        *,
        session_id: str,
        is_public: bool = False,
    ) -> Callable[[str, dict[str, Any]], Awaitable[dict[str, Any]]]:
        """Bind session_id and is_public into a `tool_executor(name, args)` closure for engines."""

        async def _executor(name: str, arguments: dict[str, Any]) -> dict[str, Any]:
            return await self.execute(
                name,
                arguments,
                session_id=session_id,
                is_public=is_public,
            )

        return _executor

    async def execute(
        self,
        name: str,
        arguments: dict[str, Any] | None = None,
        *,
        session_id: str = "default",
        is_public: bool = False,
    ) -> dict[str, Any]:
        """Execute a tool under safety guardrails (disabled/public lock, risk tiering, audit)."""
        args = dict(arguments or {})

        allowed, refusal_msg = self.check_public_allowed(is_public)
        if not allowed:
            reason = (
                "pc_agent_disabled"
                if (self._settings is not None and not self._settings.pc_agent_enabled)
                else "public_edge_locked"
            )
            await self._audit(
                session_id=session_id,
                tool_name=name,
                risk="blocked",
                status="blocked",
                is_public=is_public,
                arguments=args,
                summary=refusal_msg,
                error=reason,
            )
            return {
                "status": "blocked",
                "reason": reason,
                "message": refusal_msg,
            }

        spec = self._tools.get(name)
        if spec is None:
            return {
                "status": "error",
                "reason": "unknown_tool",
                "error": f"未找到名为 {name} 的工具。",
            }

        # Validate arguments & compute dynamic risk before queuing or executing
        try:
            if spec.validator is not None:
                await asyncio.to_thread(spec.validator, args)
            risk = await asyncio.to_thread(spec.effective_risk, args)
        except PathSecurityError as exc:
            await self._audit(
                session_id=session_id,
                tool_name=name,
                risk=spec.risk,
                status="denied",
                is_public=is_public,
                arguments=args,
                error=str(exc),
            )
            return {
                "status": "denied",
                "reason": exc.code,
                "error": str(exc),
            }
        except (ValueError, FileNotFoundError, IsADirectoryError) as exc:
            await self._audit(
                session_id=session_id,
                tool_name=name,
                risk=spec.risk,
                status="error",
                is_public=is_public,
                arguments=args,
                error=str(exc),
            )
            return {
                "status": "error",
                "error": str(exc),
            }

        if risk == "high_risk":
            try:
                summary_zh = await asyncio.to_thread(spec.build_summary_zh, args)
            except PathSecurityError as exc:
                await self._audit(
                    session_id=session_id,
                    tool_name=name,
                    risk="high_risk",
                    status="denied",
                    is_public=is_public,
                    arguments=args,
                    error=str(exc),
                )
                return {
                    "status": "denied",
                    "reason": exc.code,
                    "error": str(exc),
                }

            action = await asyncio.to_thread(
                self.confirmations.create,
                session_id,
                name,
                args,
                summary_zh,
                is_public=is_public,
            )
            return {
                "status": "pending_confirmation",
                "confirmation_id": action.action_id,
                "summary": action.summary_zh,
                "tool_name": name,
                "risk": "high_risk",
                "expires_in_s": max(1, int(action.expires_at - action.created_at)),
                "message": f"该操作属于高风险操作，需要确认后才能执行：{action.summary_zh}。请说“确认执行”或“取消”。",
            }

        # read_only & safe_write execute immediately
        try:
            result = await _invoke_tool_handler(
                spec.handler,
                args,
                confirmed=False,
                session_id=session_id,
            )
        except PathSecurityError as exc:
            await self._audit(
                session_id=session_id,
                tool_name=name,
                risk=risk,
                status="denied",
                is_public=is_public,
                arguments=args,
                error=str(exc),
            )
            return {
                "status": "denied",
                "reason": exc.code,
                "error": str(exc),
            }
        except Exception as exc:
            logger.exception("Tool '%s' failed during execution", name)
            await self._audit(
                session_id=session_id,
                tool_name=name,
                risk=risk,
                status="error",
                is_public=is_public,
                arguments=args,
                error=str(exc),
            )
            return {
                "status": "error",
                "error": str(exc),
            }

        undo_info = result.get("undo_map") or result.get("undo")
        await self._audit(
            session_id=session_id,
            tool_name=name,
            risk=risk,
            status=str(result.get("status", "ok")),
            is_public=is_public,
            arguments=args,
            summary=str(result.get("message") or result.get("summary") or ""),
            undo_info=undo_info,
            error=str(result.get("error") or ""),
        )
        return result

    async def run_confirmed(
        self,
        action_id: str,
        *,
        is_public: bool = False,
    ) -> dict[str, Any]:
        """Execute a previously queued high-risk PendingAction after approval."""
        allowed, refusal_msg = self.check_public_allowed(is_public)
        if not allowed:
            reason = (
                "pc_agent_disabled"
                if (self._settings is not None and not self._settings.pc_agent_enabled)
                else "public_edge_locked"
            )
            await self._audit(
                session_id="",
                tool_name="run_confirmed",
                risk="high_risk",
                status="blocked",
                is_public=is_public,
                confirmation_id=action_id,
                summary=refusal_msg,
                error=reason,
            )
            return {
                "status": "blocked",
                "reason": reason,
                "confirmation_id": action_id,
                "message": refusal_msg,
            }

        action, claim_status = await asyncio.to_thread(
            self.confirmations.claim_for_execution,
            action_id,
            note="confirmed_via_run_confirmed",
        )
        if claim_status == "not_found" or action is None:
            return {
                "status": "error",
                "reason": "not_found",
                "confirmation_id": action_id,
                "error": "未找到对应的待确认操作。",
            }
        if claim_status == "expired":
            return {
                "status": "expired",
                "reason": "expired",
                "confirmation_id": action_id,
                "error": "该确认请求已超时自动取消，如需执行请重新发起。",
            }
        if claim_status == "rejected":
            return {
                "status": "rejected",
                "reason": "rejected",
                "confirmation_id": action_id,
                "error": "该操作已被取消。",
            }
        if claim_status == "already_executing":
            return {
                "status": "error",
                "reason": "already_executing",
                "confirmation_id": action_id,
                "error": "该操作正在执行中，请勿重复确认。",
            }
        if claim_status != "ok":
            return {
                "status": "error",
                "reason": "already_resolved",
                "confirmation_id": action_id,
                "error": "该操作已执行完毕，请勿重复确认。",
            }

        spec = self._tools.get(action.tool_name)
        if spec is None:
            await asyncio.to_thread(
                self.confirmations.mark_executed,
                action_id,
                ok=False,
                note="unknown_tool",
            )
            return {
                "status": "error",
                "confirmation_id": action_id,
                "error": f"未找到工具：{action.tool_name}",
            }

        try:
            if spec.validator is not None:
                await asyncio.to_thread(spec.validator, action.arguments)
            result = await _invoke_tool_handler(
                spec.handler,
                action.arguments,
                confirmed=True,
                session_id=action.session_id,
            )
        except PathSecurityError as exc:
            await asyncio.to_thread(
                self.confirmations.mark_executed,
                action_id,
                ok=False,
                note=exc.code,
            )
            await self._audit(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="denied",
                is_public=is_public,
                confirmation_id=action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
                error=str(exc),
            )
            return {
                "status": "denied",
                "reason": exc.code,
                "confirmation_id": action_id,
                "error": str(exc),
            }
        except Exception as exc:
            logger.exception("Confirmed tool '%s' (%s) failed", action.tool_name, action_id)
            await asyncio.to_thread(
                self.confirmations.mark_executed,
                action_id,
                ok=False,
                note=str(exc),
            )
            await self._audit(
                session_id=action.session_id,
                tool_name=action.tool_name,
                risk="high_risk",
                status="error",
                is_public=is_public,
                confirmation_id=action_id,
                arguments=action.arguments,
                summary=action.summary_zh,
                error=str(exc),
            )
            return {
                "status": "error",
                "confirmation_id": action_id,
                "error": str(exc),
            }

        ok = result.get("status") not in ("error", "denied", "blocked")
        await asyncio.to_thread(
            self.confirmations.mark_executed,
            action_id,
            ok=ok,
            note=str(result.get("status", "ok")),
        )
        undo_info = result.get("undo_map") or result.get("undo")
        await self._audit(
            session_id=action.session_id,
            tool_name=action.tool_name,
            risk="high_risk",
            status="executed" if ok else str(result.get("status", "error")),
            is_public=is_public,
            confirmation_id=action_id,
            arguments=action.arguments,
            summary=action.summary_zh,
            undo_info=undo_info,
            error=str(result.get("error") or ""),
        )
        enriched = dict(result)
        enriched.setdefault("confirmation_id", action_id)
        enriched.setdefault("summary", action.summary_zh)
        return enriched

from __future__ import annotations

import asyncio
import copy
import logging
import time
from collections.abc import Callable
from datetime import datetime
from typing import Any

import httpx

from app.config import Settings
from app.services.agent.registry import ToolSpec

logger = logging.getLogger(__name__)

DdgsSearchFn = Callable[[str, int], list[dict[str, Any]]]

_WMO_CODES_ZH: dict[int, str] = {
    0: "晴",
    1: "大部晴朗",
    2: "多云",
    3: "阴",
    45: "雾",
    48: "冻雾",
    51: "毛毛雨",
    53: "小毛毛雨",
    55: "浓毛毛雨",
    56: "冻毛毛雨",
    57: "浓冻毛毛雨",
    61: "小雨",
    63: "中雨",
    65: "大雨",
    66: "小冻雨",
    67: "大冻雨",
    71: "小雪",
    73: "中雪",
    75: "大雪",
    77: "米雪",
    80: "小阵雨",
    81: "中阵雨",
    82: "强阵雨",
    85: "小阵雪",
    86: "大阵雪",
    95: "雷阵雨",
    96: "雷阵雨伴冰雹",
    99: "强雷阵雨伴冰雹",
}


def _wmo_desc(code: Any) -> str:
    try:
        return _WMO_CODES_ZH.get(int(code), "多云")
    except (TypeError, ValueError):
        return "未知"


def _build_weather_advice(
    temp_c: float | None,
    precip_prob: float | None,
    weather_code: int | None,
) -> str:
    tips: list[str] = []
    if (precip_prob is not None and precip_prob >= 40) or (
        weather_code is not None and weather_code >= 51
    ):
        tips.append("有降水可能，出门记得带伞")
    if temp_c is not None:
        if temp_c <= 5:
            tips.append("天气较冷，注意穿羽绒服或厚外套保暖")
        elif temp_c <= 15:
            tips.append("偏凉，建议穿外套或卫衣")
        elif temp_c <= 25:
            tips.append("温度比较舒适，穿轻便长袖或薄外套即可")
        else:
            tips.append("天气偏热，注意防晒补水")
    return "；".join(tips) if tips else "天气平稳，祝你出行顺利"


class WebTools:
    """Real-time web search (DuckDuckGo / optional Tavily), Open-Meteo weather, and morning briefing."""

    def __init__(
        self,
        settings: Settings | None = None,
        *,
        notes_store: Any = None,
        worker_manager: Any = None,
        http_client: httpx.AsyncClient | None = None,
        ddgs_search_fn: DdgsSearchFn | None = None,
        weather_cache_ttl_s: float = 600.0,
        now_fn: Callable[[], float] | None = None,
    ) -> None:
        self._settings = settings
        self._notes_store = notes_store
        self._worker_manager = worker_manager
        self._external_client = http_client
        self._owned_client: httpx.AsyncClient | None = None
        self._ddgs_search_fn = ddgs_search_fn
        self._weather_cache_ttl_s = max(1.0, float(weather_cache_ttl_s))
        self._now_fn = now_fn or time.time
        self._weather_cache: dict[str, tuple[float, dict[str, Any]]] = {}

    def _get_proxy(self) -> str | None:
        if self._settings is None:
            return None
        proxy = (self._settings.openai_proxy or "").strip()
        return proxy or None

    def _get_http_client(self) -> httpx.AsyncClient:
        if self._external_client is not None:
            return self._external_client
        if self._owned_client is None or self._owned_client.is_closed:
            proxy = self._get_proxy()
            kwargs: dict[str, Any] = {
                "timeout": httpx.Timeout(12.0, connect=6.0),
                "follow_redirects": True,
            }
            if proxy:
                kwargs["proxy"] = proxy
            self._owned_client = httpx.AsyncClient(**kwargs)
        return self._owned_client

    async def close(self) -> None:
        if self._owned_client is not None and not self._owned_client.is_closed:
            await self._owned_client.aclose()
            self._owned_client = None

    def _run_ddgs_sync(self, query: str, max_results: int) -> list[dict[str, Any]]:
        if self._ddgs_search_fn is not None:
            return self._ddgs_search_fn(query, max_results)
        from ddgs import DDGS

        proxy = self._get_proxy()
        with DDGS(proxy=proxy, timeout=10) as client:
            raw = client.text(query, max_results=max_results)
        return list(raw or [])

    async def _search_tavily(self, query: str, max_results: int, api_key: str) -> list[dict[str, Any]]:
        client = self._get_http_client()
        resp = await client.post(
            "https://api.tavily.com/search",
            json={
                "api_key": api_key,
                "query": query,
                "max_results": max_results,
                "search_depth": "basic",
            },
            timeout=12.0,
        )
        resp.raise_for_status()
        payload = resp.json()
        raw_results = payload.get("results") or []
        out: list[dict[str, Any]] = []
        for item in raw_results[:max_results]:
            if not isinstance(item, dict):
                continue
            out.append(
                {
                    "title": str(item.get("title") or "").strip(),
                    "url": str(item.get("url") or "").strip(),
                    "snippet": str(item.get("content") or item.get("snippet") or "").strip()[:400],
                }
            )
        return out

    async def web_search(self, query: str, max_results: int = 5) -> dict[str, Any]:
        q = (query or "").strip()
        if not q:
            return {"status": "error", "query": "", "results": [], "error": "搜索关键词不能为空。"}
        clamped = max(1, min(int(max_results), 10))

        tavily_key = (
            (self._settings.web_search_tavily_key or "").strip()
            if self._settings is not None
            else ""
        )

        # Prefer Tavily when API key is configured; gracefully fall back to DuckDuckGo on failure
        if tavily_key:
            try:
                items = await self._search_tavily(q, clamped, tavily_key)
                return {
                    "status": "ok",
                    "provider": "tavily",
                    "query": q,
                    "count": len(items),
                    "results": items,
                }
            except Exception as exc:
                logger.warning("Tavily search failed (falling back to DuckDuckGo): %s", type(exc).__name__)

        try:
            raw_items = await asyncio.to_thread(self._run_ddgs_sync, q, clamped)
            normalized: list[dict[str, Any]] = []
            for item in raw_items[:clamped]:
                if not isinstance(item, dict):
                    continue
                normalized.append(
                    {
                        "title": str(item.get("title") or "").strip(),
                        "url": str(item.get("href") or item.get("url") or "").strip(),
                        "snippet": str(
                            item.get("body") or item.get("snippet") or item.get("content") or ""
                        ).strip()[:400],
                    }
                )
            return {
                "status": "ok",
                "provider": "duckduckgo",
                "query": q,
                "count": len(normalized),
                "results": normalized,
            }
        except Exception as exc:
            logger.warning("DuckDuckGo web_search failed: %s", exc)
            return {
                "status": "error",
                "provider": "duckduckgo",
                "query": q,
                "count": 0,
                "results": [],
                "error": f"联网搜索暂时不可用：{type(exc).__name__}",
            }

    async def _detect_city_by_ip(self) -> str:
        client = self._get_http_client()
        try:
            resp = await client.get("https://ipwho.is/", timeout=4.0)
            resp.raise_for_status()
            data = resp.json()
            if isinstance(data, dict) and data.get("success", True):
                city = str(data.get("city") or "").strip()
                if city:
                    return city
        except Exception as exc:
            logger.debug("IP geolocation fallback failed: %s", exc)
        return ""

    async def get_weather(self, city: str = "") -> dict[str, Any]:
        target_city = (city or "").strip()
        if not target_city and self._settings is not None:
            target_city = (self._settings.weather_default_city or "").strip()
        if not target_city:
            target_city = await self._detect_city_by_ip()
        if not target_city:
            return {
                "status": "error",
                "error": "未指定城市且自动定位失败，请告诉我你想查询哪个城市的天气。",
            }

        cache_key = target_city.lower()
        now = self._now_fn()
        cached = self._weather_cache.get(cache_key)
        if cached is not None and (now - cached[0]) < self._weather_cache_ttl_s:
            hit = copy.deepcopy(cached[1])
            hit["cached"] = True
            return hit

        client = self._get_http_client()
        try:
            geo_resp = await client.get(
                "https://geocoding-api.open-meteo.com/v1/search",
                params={"name": target_city, "count": 1, "language": "zh", "format": "json"},
                timeout=10.0,
            )
            geo_resp.raise_for_status()
            geo_data = geo_resp.json()
            geo_results = geo_data.get("results") or []
            if not geo_results:
                return {
                    "status": "error",
                    "city": target_city,
                    "error": f"未能找到城市「{target_city}」的位置信息，请换个更明确的城市名试试。",
                }

            loc = geo_results[0]
            lat = loc["latitude"]
            lon = loc["longitude"]
            resolved_name = str(loc.get("name") or target_city)
            country = str(loc.get("country") or "")

            fc_resp = await client.get(
                "https://api.open-meteo.com/v1/forecast",
                params={
                    "latitude": lat,
                    "longitude": lon,
                    "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m",
                    "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code",
                    "timezone": "auto",
                    "forecast_days": 2,
                },
                timeout=10.0,
            )
            fc_resp.raise_for_status()
            fc_data = fc_resp.json()
        except Exception as exc:
            logger.warning("Open-Meteo weather query failed for '%s': %s", target_city, exc)
            return {
                "status": "error",
                "city": target_city,
                "error": f"天气服务暂时不可用：{type(exc).__name__}",
            }

        current = fc_data.get("current") or {}
        daily = fc_data.get("daily") or {}

        def _at(arr: Any, i: int) -> Any:
            return arr[i] if isinstance(arr, list) and 0 <= i < len(arr) else None

        def _daily_item(idx: int) -> dict[str, Any]:
            dates = daily.get("time") or []
            if not isinstance(dates, list) or idx >= len(dates):
                return {}
            t_max = _at(daily.get("temperature_2m_max"), idx)
            t_min = _at(daily.get("temperature_2m_min"), idx)
            precip = _at(daily.get("precipitation_probability_max"), idx)
            wcode = _at(daily.get("weather_code"), idx)
            return {
                "date": dates[idx],
                "temp_max_c": t_max,
                "temp_min_c": t_min,
                "precip_probability_pct": precip,
                "weather_code": wcode,
                "condition": _wmo_desc(wcode),
            }

        cur_temp = current.get("temperature_2m")
        cur_code = current.get("weather_code")
        today_info = _daily_item(0)
        tomorrow_info = _daily_item(1)
        advice = _build_weather_advice(
            float(cur_temp) if cur_temp is not None else None,
            float(today_info["precip_probability_pct"])
            if today_info.get("precip_probability_pct") is not None
            else None,
            int(cur_code) if cur_code is not None else None,
        )

        result = {
            "status": "ok",
            "cached": False,
            "city": resolved_name,
            "country": country,
            "current": {
                "temp_c": cur_temp,
                "apparent_temp_c": current.get("apparent_temperature"),
                "humidity_pct": current.get("relative_humidity_2m"),
                "wind_speed_kmh": current.get("wind_speed_10m"),
                "weather_code": cur_code,
                "condition": _wmo_desc(cur_code),
            },
            "today": today_info,
            "tomorrow": tomorrow_info,
            "advice_zh": advice,
        }
        self._weather_cache[cache_key] = (now, dict(result))
        return result

    async def get_morning_briefing(self, city: str = "") -> dict[str, Any]:
        weather_res = await self.get_weather(city=city)

        todos_data: dict[str, Any] = {"open_count": 0, "items": []}
        reminders_data: dict[str, Any] = {"pending_count": 0, "items": []}
        if self._notes_store is not None:
            todos_res = await self._notes_store.list_todos(status="open", limit=10)
            todo_items = todos_res.get("todos") or []
            todos_data = {"open_count": len(todo_items), "items": todo_items}

            rem_res = await self._notes_store.list_reminders(include_fired=False, limit=10)
            rem_items = rem_res.get("reminders") or []
            reminders_data = {"pending_count": len(rem_items), "items": rem_items}

        jobs_data: dict[str, Any] = {"running_count": 0, "recent_finished": []}
        if self._worker_manager is not None:
            jobs = await asyncio.to_thread(self._worker_manager.list_jobs, 10)
            running = [j for j in jobs if j.get("status") in ("running", "queued")]
            finished = [
                {
                    "job_id": j["job_id"],
                    "title": j["title"],
                    "status": j["status"],
                    "output_summary": j.get("output_summary", ""),
                    "finished_at": j.get("finished_at"),
                }
                for j in jobs
                if j.get("status") in ("completed", "failed", "timeout")
            ][:5]
            jobs_data = {
                "running_count": len(running),
                "recent_finished": finished,
            }

        return {
            "status": "ok",
            "generated_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
            "weather": weather_res,
            "todos": todos_data,
            "reminders": reminders_data,
            "background_jobs": jobs_data,
        }

    def build_tool_specs(self) -> list[ToolSpec]:
        return [
            ToolSpec(
                name="web_search",
                description="实时联网搜索最新资讯、百科知识或公开网页内容，返回标题与摘要。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "query": {"type": "string", "description": "搜索关键词。"},
                        "max_results": {
                            "type": "integer",
                            "description": "返回结果条数（1-10），默认 5。",
                            "default": 5,
                        },
                    },
                    "required": ["query"],
                },
                risk="read_only",
                handler=self.web_search,
                category="web",
            ),
            ToolSpec(
                name="get_weather",
                description="查询指定城市或默认城市的实时天气、今日与明日气温、降水概率及穿衣出行建议。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "city": {
                            "type": "string",
                            "description": "城市名称（如 北京、上海）；留空则使用默认城市或自动定位。",
                            "default": "",
                        },
                    },
                },
                risk="read_only",
                handler=self.get_weather,
                category="web",
            ),
            ToolSpec(
                name="get_morning_briefing",
                description="汇总今日天气、未完成待办事项、待触发提醒与已完成的后台任务，生成结构化早安简报数据。",
                parameters_schema={
                    "type": "object",
                    "properties": {
                        "city": {
                            "type": "string",
                            "description": "可选城市名称，留空使用默认城市。",
                            "default": "",
                        },
                    },
                },
                risk="read_only",
                handler=self.get_morning_briefing,
                category="web",
            ),
        ]

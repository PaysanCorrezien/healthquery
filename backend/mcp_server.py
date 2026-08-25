"""HealthQuery's read-only MCP server.

The same ``mcp`` object powers the legacy stdio subprocess and the remote
Streamable HTTP app exported by :mod:`routers.mcp`.  Stdio authenticates to
the local HealthQuery API with ``HEALTHQUERY_READ_TOKEN``; HTTP credentials
are verified by the mount middleware before a tool is invoked.
"""

from __future__ import annotations

import html
import sys
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from datetime import date
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from fastapi.responses import HTMLResponse, RedirectResponse
from mcp.server.auth.middleware.auth_context import get_access_token
from mcp.server.auth.settings import (
    AuthSettings,
    ClientRegistrationOptions,
    RevocationOptions,
)
from mcp.server.mcpserver import MCPServer
from starlette.requests import Request
from starlette.responses import Response

_PACKAGE_PARENT = Path(__file__).resolve().parent.parent
if str(_PACKAGE_PARENT) not in sys.path:
    sys.path.insert(0, str(_PACKAGE_PARENT))

from services.browser_auth import (
    audit_browser_event,
    issue_session_cookie,
    require_same_origin,
    session_is_valid,
    verify_admin_password,
)
from services.mcp_auth import (
    CURRENT_MCP_CREDENTIAL,
    require_scope,
)
from services.mcp_credentials import MCP_SCOPE_SQL
from services.mcp_oauth import (
    OAUTH_SCOPES,
    oauth_issuer,
    oauth_provider,
    oauth_resource,
)
from services.safe_sql import SafeSqlTimeoutError, execute_safe_select
from services.sql_guard import SqlGuardError

from healthquery_client import AsyncHealthQueryClient

MAX_TOOL_ROWS = 500
MCP_QUERY_TIMEOUT_SECONDS = 2.0
MCP_CATALOG_TIMEOUT_SECONDS = 5.0

DATA_TYPES: dict[str, dict[str, Any]] = {
    "daily_summaries": {
        "label": "Daily summaries",
        "categories": ["activity", "sleep"],
        "table": "daily_summaries",
        "time_column": "summary_date",
        "columns": ["summary_date", "steps", "active_minutes", "sleep_minutes", "workouts", "updated_at"],
        "value_columns": ["steps", "active_minutes", "sleep_minutes", "workouts"],
        "description": "One row per date with steps, active minutes, sleep minutes, and workout count.",
    },
    "metric_points": {
        "label": "Point metrics",
        "categories": ["vitals", "body"],
        "table": "metric_points",
        "time_column": "recorded_at",
        "columns": ["record_key", "source", "metric_type", "recorded_at", "numeric_value", "text_value", "unit", "updated_at"],
        "value_columns": ["numeric_value"],
        "description": "Point-in-time measurements such as heart rate, weight, glucose, and oxygen saturation.",
    },
    "metric_intervals": {
        "label": "Interval metrics",
        "categories": ["activity", "hydration", "mindfulness"],
        "table": "metric_intervals",
        "time_column": "start_time",
        "columns": ["record_key", "source", "metric_type", "start_time", "end_time", "numeric_value", "text_value", "unit", "updated_at"],
        "value_columns": ["numeric_value"],
        "description": "Metrics measured over intervals, including steps, distance, calories, hydration, and mindfulness.",
    },
    "sleep_sessions": {
        "label": "Sleep sessions",
        "categories": ["sleep"],
        "table": "sleep_sessions",
        "time_column": "start_time",
        "columns": ["session_key", "source", "start_time", "end_time", "duration_minutes", "efficiency_pct", "updated_at"],
        "value_columns": ["duration_minutes", "efficiency_pct"],
        "description": "Sleep session summaries. Use get_session_data for stage rows.",
    },
    "sleep_stages": {
        "label": "Sleep stages",
        "categories": ["sleep"],
        "table": "sleep_stages",
        "time_column": "start_time",
        "columns": ["stage_key", "session_key", "source", "stage_type", "start_time", "end_time", "duration_seconds", "updated_at"],
        "value_columns": ["duration_seconds"],
        "description": "Stages belonging to sleep sessions.",
    },
    "workouts": {
        "label": "Workouts",
        "categories": ["training"],
        "table": "workouts",
        "time_column": "start_time",
        "columns": ["workout_key", "source", "activity_type", "start_time", "end_time", "duration_minutes", "calories", "avg_hr", "updated_at"],
        "value_columns": ["duration_minutes", "calories", "avg_hr"],
        "description": "Exercise sessions with activity type, duration, calories, and average heart rate.",
    },
    "health_connect_records": {
        "label": "Health Connect records",
        "categories": ["raw", "activity", "sleep", "vitals", "body", "nutrition", "hydration", "mindfulness"],
        "table": "health_connect_records",
        "time_column": "updated_at",
        "columns": ["device_id", "record_type", "record_id", "payload_json", "first_seen_at", "updated_at", "deleted_at", "last_batch_id"],
        "value_columns": [],
        "description": "Lossless raw records synchronized from Android Health Connect devices.",
    },
    "device_sync_batches": {
        "label": "Device sync batches",
        "categories": ["sync"],
        "table": "device_sync_batches",
        "time_column": "received_at",
        "columns": ["batch_id", "device_id", "protocol_version", "mode", "payload_sha256", "received_at", "completed_at", "status", "accepted_count", "upserted_count", "deleted_count", "error_count", "next_change_token", "error_json"],
        "value_columns": ["accepted_count", "upserted_count", "deleted_count", "error_count"],
        "description": "Read-only synchronization batch status and counts.",
    },
}

_ALIAS_TO_TYPE = {
    "metrics": "metric_points",
    "points": "metric_points",
    "intervals": "metric_intervals",
    "sleep": "sleep_sessions",
    "exercise": "workouts",
    "workout": "workouts",
}


def _resolve_type(data_type: str) -> tuple[str, dict[str, Any]]:
    key = _ALIAS_TO_TYPE.get(data_type.strip().lower(), data_type.strip().lower())
    try:
        return key, DATA_TYPES[key]
    except KeyError as exc:
        raise ValueError(f"Unknown data_type: {data_type}") from exc


def _parse_date(value: date | str | None) -> date | None:
    if value is None or isinstance(value, date):
        return value
    clean = value.strip()
    return date.fromisoformat(clean) if clean else None


def _date_filter(column: str, start_date: date | str | None, end_date: date | str | None) -> str:
    start = _parse_date(start_date)
    end = _parse_date(end_date)
    clauses: list[str] = []
    if start:
        clauses.append(f"date({column}) >= date('{start.isoformat()}')")
    if end:
        clauses.append(f"date({column}) <= date('{end.isoformat()}')")
    return " AND ".join(clauses) or "1 = 1"


def _sql_quote(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def _limit(value: int) -> int:
    if value < 1 or value > MAX_TOOL_ROWS:
        raise ValueError(f"limit must be between 1 and {MAX_TOOL_ROWS}")
    return value


def _raw_record_time_expression() -> str:
    """Use Health Connect event time for raw date filtering when available.

    Sync timestamps are useful for freshness, but they are not the time at
    which a workout, sleep session, or vital was recorded.  Unknown future
    record shapes fall back to ``updated_at`` so no raw record disappears.
    """
    return (
        "COALESCE(json_extract(payload_json, '$.startTime'), "
        "json_extract(payload_json, '$.time'), "
        "json_extract(payload_json, '$.endTime'), updated_at)"
    )


@asynccontextmanager
async def _client() -> AsyncIterator[AsyncHealthQueryClient]:
    async with AsyncHealthQueryClient() as client:
        yield client


async def _post_query(sql: str, *, timeout_seconds: float = MCP_QUERY_TIMEOUT_SECONDS) -> dict[str, Any]:
    """Use local bounded execution for HTTP MCP, legacy API for stdio."""
    if CURRENT_MCP_CREDENTIAL.get() is not None or get_access_token() is not None:
        try:
            result = await execute_safe_select(
                sql,
                max_rows=500,
                max_bytes=1_000_000,
                timeout_seconds=timeout_seconds,
            )
        except (SqlGuardError, SafeSqlTimeoutError) as exc:
            raise ValueError(str(exc)) from exc
        return result.as_dict()
    async with _client() as client:
        return (await client.post_query(sql)).model_dump()


mcp = MCPServer(
    "HealthQuery",
    instructions=(
        "Read-only HealthQuery data access. Tools expose locally stored health "
        "records and safe aggregate/query output. No health-data mutation tools are available."
    ),
    auth=AuthSettings(
        issuer_url=oauth_issuer(),
        resource_server_url=oauth_resource(),
        required_scopes=["health:read"],
        client_registration_options=ClientRegistrationOptions(
            enabled=True,
            valid_scopes=OAUTH_SCOPES,
            default_scopes=["health:read"],
        ),
        revocation_options=RevocationOptions(enabled=True),
    ),
    auth_server_provider=oauth_provider,
)


@mcp.tool()
async def list_data_types() -> dict[str, object]:
    """List health data collections available to read."""
    return {
        "data_types": [
            {
                "name": name,
                "label": spec["label"],
                "categories": spec["categories"],
                "raw_payload": name == "health_connect_records",
                "description": spec["description"],
                "time_column": spec["time_column"],
                "columns": spec["columns"],
                "value_columns": spec["value_columns"],
            }
            for name, spec in DATA_TYPES.items()
        ]
    }


@mcp.tool()
async def describe_data_type(data_type: str) -> dict[str, object]:
    """Describe the columns and time semantics for one collection."""
    name, spec = _resolve_type(data_type)
    return {
        "name": name,
        "label": spec["label"],
        "categories": spec["categories"],
        "description": spec["description"],
        "table": spec["table"],
        "time_column": spec["time_column"],
        "columns": spec["columns"],
        "value_columns": spec["value_columns"],
        "raw_payload": name == "health_connect_records",
        "date_filter_semantics": (
            "Health Connect event start/time/end when present; updated_at for unknown shapes"
            if name == "health_connect_records"
            else f"date({spec['time_column']})"
        ),
    }


@mcp.tool()
async def query_records(
    data_type: str,
    start_date: str | None = None,
    end_date: str | None = None,
    limit: int = 100,
    descending: bool = True,
    record_type: str | None = None,
    device_id: str | None = None,
    include_deleted: bool = False,
    metric_type: str | None = None,
) -> dict[str, object]:
    """Read bounded records from a named health collection and date range.

    ``record_type``, ``device_id``, and ``include_deleted`` apply only to the
    lossless ``health_connect_records`` collection. ``metric_type`` applies to
    normalized point/interval metrics. Raw tombstones are hidden by default
    while remaining explicitly discoverable for audit/reconciliation.
    """
    return await _query_records_impl(
        data_type,
        start_date,
        end_date,
        limit,
        descending,
        record_type=record_type,
        device_id=device_id,
        include_deleted=include_deleted,
        metric_type=metric_type,
    )


async def _query_records_impl(
    data_type: str,
    start_date: str | None = None,
    end_date: str | None = None,
    limit: int = 100,
    descending: bool = True,
    *,
    record_type: str | None = None,
    device_id: str | None = None,
    include_deleted: bool = False,
    metric_type: str | None = None,
) -> dict[str, object]:
    name, spec = _resolve_type(data_type)
    raw_filters_requested = record_type is not None or device_id is not None or include_deleted
    if raw_filters_requested and name != "health_connect_records":
        raise ValueError("record_type, device_id, and include_deleted apply only to health_connect_records")
    if metric_type is not None and name not in {"metric_points", "metric_intervals"}:
        raise ValueError("metric_type applies only to metric_points or metric_intervals")
    if record_type is not None and not record_type.strip():
        raise ValueError("record_type must not be empty")
    if device_id is not None and not device_id.strip():
        raise ValueError("device_id must not be empty")
    if metric_type is not None and not metric_type.strip():
        raise ValueError("metric_type must not be empty")
    bounded_limit = _limit(limit)
    order = "DESC" if descending else "ASC"
    time_expression = _raw_record_time_expression() if name == "health_connect_records" else spec["time_column"]
    clauses = [_date_filter(time_expression, start_date, end_date)]
    if name == "health_connect_records":
        if record_type is not None:
            clauses.append(f"record_type = {_sql_quote(record_type.strip())}")
        if device_id is not None:
            clauses.append(f"device_id = {_sql_quote(device_id.strip())}")
        if not include_deleted:
            clauses.append("deleted_at IS NULL")
    if metric_type is not None:
        clauses.append(f"metric_type = {_sql_quote(metric_type.strip())}")
    sql = (
        f"SELECT {', '.join(spec['columns'])} FROM {spec['table']} "
        f"WHERE {' AND '.join(clauses)} "
        f"ORDER BY {time_expression} {order} LIMIT {bounded_limit}"
    )
    result = await _post_query(sql)
    return {
        "data_type": name,
        "start_date": _parse_date(start_date).isoformat() if _parse_date(start_date) else None,
        "end_date": _parse_date(end_date).isoformat() if _parse_date(end_date) else None,
        "limit": bounded_limit,
        "record_type": record_type.strip() if record_type is not None else None,
        "device_id": device_id.strip() if device_id is not None else None,
        "include_deleted": include_deleted if name == "health_connect_records" else None,
        "metric_type": metric_type.strip() if metric_type is not None else None,
        **result,
    }


@mcp.tool()
async def list_workouts(
    start_date: str | None = None,
    end_date: str | None = None,
    limit: int = 100,
) -> dict[str, object]:
    """List bounded workout sessions."""
    return await _query_records_impl("workouts", start_date=start_date, end_date=end_date, limit=limit)


@mcp.tool()
async def get_workout(workout_key: str) -> dict[str, object]:
    """Fetch one workout by its stable record key."""
    key = workout_key.strip()
    if not key:
        raise ValueError("workout_key is required")
    result = await _post_query(f"SELECT * FROM workouts WHERE workout_key = {_sql_quote(key)} LIMIT 1")
    return {"workout_key": key, **result}


@mcp.tool()
async def get_session_data(session_key: str) -> dict[str, object]:
    """Fetch one sleep session and its stage rows."""
    key = session_key.strip()
    if not key:
        raise ValueError("session_key is required")
    session = await _post_query(f"SELECT * FROM sleep_sessions WHERE session_key = {_sql_quote(key)} LIMIT 1")
    stages = await _post_query(f"SELECT * FROM sleep_stages WHERE session_key = {_sql_quote(key)} ORDER BY start_time ASC LIMIT {MAX_TOOL_ROWS}")
    return {"session_key": key, "session": session, "stages": stages}


@mcp.tool()
async def aggregate(
    data_type: str,
    aggregation: str = "count",
    value_column: str | None = None,
    start_date: str | None = None,
    end_date: str | None = None,
    interval: str = "total",
) -> dict[str, object]:
    """Compute a bounded count/sum/average/min/max over a collection."""
    name, spec = _resolve_type(data_type)
    operation = aggregation.strip().lower()
    if operation not in {"count", "sum", "avg", "min", "max"}:
        raise ValueError("aggregation must be count, sum, avg, min, or max")
    column = value_column or ("numeric_value" if "numeric_value" in spec["columns"] else spec["time_column"])
    if column not in spec["columns"]:
        raise ValueError(f"Unknown value_column for {name}: {column}")
    interval_key = interval.strip().lower()
    if interval_key not in {"total", "day", "week", "month"}:
        raise ValueError("interval must be total, day, week, or month")
    value_expr = "COUNT(*)" if operation == "count" else f"{operation.upper()}({column})"
    date_clause = _date_filter(spec["time_column"], start_date, end_date)
    if interval_key == "total":
        sql = f"SELECT {value_expr} AS value FROM {spec['table']} WHERE {date_clause}"
    else:
        format_value = {"day": "%Y-%m-%d", "week": "%Y-%W", "month": "%Y-%m"}[interval_key]
        sql = f"SELECT strftime('{format_value}', {spec['time_column']}) AS bucket, {value_expr} AS value FROM {spec['table']} WHERE {date_clause} GROUP BY bucket ORDER BY bucket ASC LIMIT {MAX_TOOL_ROWS}"
    result = await _post_query(sql)
    return {"data_type": name, "aggregation": operation, "value_column": column, "interval": interval_key, **result}


@mcp.tool()
async def get_data_coverage(
    data_type: str,
    start_date: str | None = None,
    end_date: str | None = None,
) -> dict[str, object]:
    """Return bounded coverage and missing-value facts for one collection.

    This is descriptive only: it reports how much data exists, its time span,
    source/device breadth, and null counts.  It does not infer health status.
    """
    name, spec = _resolve_type(data_type)
    coverage_time_expression = _raw_record_time_expression() if name == "health_connect_records" else spec["time_column"]
    date_clause = _date_filter(coverage_time_expression, start_date, end_date)
    columns = spec["columns"]
    source_expr = "COUNT(DISTINCT source)" if "source" in columns else "0"
    device_expr = "COUNT(DISTINCT device_id)" if "device_id" in columns else "0"
    null_exprs = ", ".join(
        f"COALESCE(SUM(CASE WHEN {column} IS NULL THEN 1 ELSE 0 END), 0) AS null_{column}"
        for column in columns
    )
    payload_expr = (
        "COALESCE(SUM(CASE WHEN payload_json IS NOT NULL THEN 1 ELSE 0 END), 0)"
        if "payload_json" in columns
        else "0"
    )
    deleted_expr = (
        "COALESCE(SUM(CASE WHEN deleted_at IS NOT NULL THEN 1 ELSE 0 END), 0)"
        if "deleted_at" in columns
        else "0"
    )
    sql = (
        "SELECT COUNT(*) AS row_count, "
        f"COUNT(DISTINCT date({coverage_time_expression})) AS distinct_day_count, "
        f"MIN({coverage_time_expression}) AS first_record_at, "
        f"MAX({coverage_time_expression}) AS last_record_at, "
        f"{source_expr} AS distinct_source_count, "
        f"{device_expr} AS distinct_device_count, "
        f"{payload_expr} AS payload_present_count, "
        f"{deleted_expr} AS deleted_row_count, "
        f"{null_exprs} FROM {spec['table']} WHERE {date_clause}"
    )
    result = await _post_query(sql)
    row = result["rows"][0] if result["rows"] else {}
    null_counts = {column: row.get(f"null_{column}", 0) for column in columns}
    coverage = {
        "row_count": row.get("row_count", 0),
        "distinct_day_count": row.get("distinct_day_count", 0),
        "first_record_at": row.get("first_record_at"),
        "last_record_at": row.get("last_record_at"),
        "distinct_source_count": row.get("distinct_source_count", 0),
        "distinct_device_count": row.get("distinct_device_count", 0),
        "payload_present_count": row.get("payload_present_count", 0),
        "deleted_row_count": row.get("deleted_row_count", 0),
        "null_counts": null_counts,
    }
    return {
        "data_type": name,
        "start_date": _parse_date(start_date).isoformat() if _parse_date(start_date) else None,
        "end_date": _parse_date(end_date).isoformat() if _parse_date(end_date) else None,
        "coverage": coverage,
    }


@mcp.tool()
async def summarize_trends(
    data_type: str,
    value_column: str | None = None,
    start_date: str | None = None,
    end_date: str | None = None,
    interval: str = "day",
    limit: int = 100,
) -> dict[str, object]:
    """Summarize a numeric collection over total/day/week/month buckets.

    Results are deterministic descriptive aggregates (count, mean, min, max,
    and sum).  The tool deliberately does not label trends as good, bad, or
    diagnostic; callers can inspect the raw rows when context is needed.
    """
    name, spec = _resolve_type(data_type)
    bounded_limit = _limit(limit)
    column = value_column or (spec["value_columns"][0] if spec["value_columns"] else None)
    if not column:
        raise ValueError(f"value_column is required for {name}; no numeric value is defined for this collection")
    if column not in spec["value_columns"]:
        raise ValueError(f"Unknown numeric value_column for {name}: {column}")
    interval_key = interval.strip().lower()
    if interval_key not in {"total", "day", "week", "month"}:
        raise ValueError("interval must be total, day, week, or month")
    date_clause = _date_filter(spec["time_column"], start_date, end_date)
    value_expr = (
        f"COUNT(*) AS row_count, COUNT({column}) AS value_count, "
        f"AVG({column}) AS average, MIN({column}) AS minimum, "
        f"MAX({column}) AS maximum, SUM({column}) AS total"
    )
    if interval_key == "total":
        sql = f"SELECT {value_expr} FROM {spec['table']} WHERE {date_clause}"
    else:
        format_value = {"day": "%Y-%m-%d", "week": "%Y-%W", "month": "%Y-%m"}[interval_key]
        sql = (
            f"SELECT strftime('{format_value}', {spec['time_column']}) AS bucket, {value_expr} "
            f"FROM {spec['table']} WHERE {date_clause} GROUP BY bucket ORDER BY bucket ASC LIMIT {bounded_limit}"
        )
    result = await _post_query(sql)
    return {
        "data_type": name,
        "value_column": column,
        "interval": interval_key,
        "start_date": _parse_date(start_date).isoformat() if _parse_date(start_date) else None,
        "end_date": _parse_date(end_date).isoformat() if _parse_date(end_date) else None,
        "limit": bounded_limit,
        **result,
    }


@mcp.tool()
async def list_health_connect_record_types(
    start_date: str | None = None,
    end_date: str | None = None,
    include_deleted: bool = False,
    limit: int = 100,
) -> dict[str, object]:
    """Catalog observed raw Android Health Connect record types.

    The catalog keeps platform type names visible while ``query_records`` on
    ``health_connect_records`` remains the lossless path for nested payload JSON.
    """
    bounded_limit = _limit(limit)
    date_clause = _date_filter(_raw_record_time_expression(), start_date, end_date)
    deleted_clause = "1 = 1" if include_deleted else "deleted_at IS NULL"
    sql = (
        "SELECT record_type, COUNT(*) AS row_count, COUNT(DISTINCT device_id) AS device_count, "
        "MIN(first_seen_at) AS first_seen_at, MAX(updated_at) AS last_updated_at, "
        "SUM(CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END) AS active_count, "
        "SUM(CASE WHEN payload_json IS NOT NULL THEN 1 ELSE 0 END) AS payload_present_count "
        f"FROM health_connect_records WHERE {date_clause} AND {deleted_clause} "
        f"GROUP BY record_type ORDER BY row_count DESC, record_type ASC LIMIT {bounded_limit}"
    )
    result = await _post_query(sql, timeout_seconds=MCP_CATALOG_TIMEOUT_SECONDS)
    return {
        "start_date": _parse_date(start_date).isoformat() if _parse_date(start_date) else None,
        "end_date": _parse_date(end_date).isoformat() if _parse_date(end_date) else None,
        "include_deleted": include_deleted,
        "limit": bounded_limit,
        **result,
    }


@mcp.tool()
async def query_sql(sql: str) -> dict[str, object]:
    """Execute a read-only SQL SELECT through HealthQuery's sqlglot guard and limits."""
    access_token = get_access_token()
    if CURRENT_MCP_CREDENTIAL.get() is not None or access_token is not None:
        if access_token is not None and MCP_SCOPE_SQL not in access_token.scopes:
            raise PermissionError(f"MCP credential lacks required scope: {MCP_SCOPE_SQL}")
        if CURRENT_MCP_CREDENTIAL.get() is not None:
            require_scope(MCP_SCOPE_SQL)
    return await _post_query(sql)


@mcp.custom_route("/oauth/consent", methods=["GET", "POST"], include_in_schema=False)
async def oauth_consent(request: Request) -> Response:
    """Owner-authenticated consent endpoint used by the SDK authorization route.

    A remote MCP client normally opens this URL in a fresh browser. Keep the
    existing signed browser-session boundary, offer the owner's password login
    inline, and redirect back to this request after issuing the session cookie.
    The authorization request is never approved in the same POST that logs in;
    the owner must explicitly click Allow on the authenticated page.
    """
    if request.method == "POST":
        await require_same_origin(request)
    form = await request.form() if request.method == "POST" else request.query_params
    state = str(form.get("state") or "")
    if not state:
        return Response("Missing OAuth state", status_code=400)

    if not await session_is_valid(request):
        if request.method == "POST" and form.get("password"):
            password = str(form.get("password") or "")
            if await verify_admin_password(password):
                response = RedirectResponse(
                    f"{request.url.path}?{urlencode({'state': state})}",
                    status_code=303,
                    headers={"cache-control": "no-store"},
                )
                await issue_session_cookie(request, response)
                await audit_browser_event(request, "mcp_oauth_owner_login", True)
                return response
            await audit_browser_event(request, "mcp_oauth_owner_login", False)
            login_error = "Invalid owner credentials."
        else:
            login_error = ""
        safe_state = html.escape(state, quote=True)
        safe_error = f"<p role=\"alert\">{html.escape(login_error)}</p>" if login_error else ""
        return HTMLResponse(
            "<!doctype html><html><body><h1>HealthQuery sign-in required</h1>"
            "<p>Sign in with the owner's password to continue this MCP authorization.</p>"
            f"{safe_error}<form method=\"post\">"
            f'<input type="hidden" name="state" value="{safe_state}">'
            '<label>Owner password <input name="password" type="password" autocomplete="current-password" maxlength="1024" required></label>'
            '<button type="submit">Sign in</button></form></body></html>',
            headers={"cache-control": "no-store"},
        )

    if request.method == "GET":
        safe_state = html.escape(state, quote=True)
        return HTMLResponse(
            "<!doctype html><html><body><h1>HealthQuery MCP access</h1>"
            "<p>Allow this MCP client to read HealthQuery data?</p>"
            f'<form method="post"><input type="hidden" name="state" value="{safe_state}">'
            '<button name="decision" value="deny">Deny</button>'
            '<button name="decision" value="approve">Allow read access</button></form>'
            "</body></html>",
            headers={"cache-control": "no-store"},
        )
    if str(form.get("decision") or "deny") != "approve":
        return Response("MCP authorization was denied", status_code=400)
    try:
        redirect = await oauth_provider.approve(state, subject="browser")
    except ValueError as exc:
        return Response(str(exc), status_code=400)
    return RedirectResponse(redirect, status_code=302, headers={"cache-control": "no-store"})


def main() -> None:
    # The official MCP SDK owns stdin/stdout and keeps logs on stderr; stdio tool calls
    # construct the legacy API client only when they execute.
    mcp.run()


if __name__ == "__main__":
    main()

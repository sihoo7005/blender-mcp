"""Localhost relay: external access must be limited by a reviewed proxy configuration."""
import asyncio
import base64
import contextlib
import hmac
import hashlib
import json
import os
import re
import secrets
import time
from typing import Literal
from pathlib import Path
from collections import deque
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route
from state import State
from capture import CaptureBuffer
import spatial

from mcp.server.mcpserver import MCPServer
from mcp_types import CallToolResult, ImageContent, TextContent
from starlette.applications import Starlette
from starlette.routing import Mount, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect

# MCP is loopback-only and additionally requires a private local bearer token.
CLIENT_TOKEN = os.environ.get("BLENDER_MCP_CLIENT_TOKEN", "")
if len(CLIENT_TOKEN) < 32 or not CLIENT_TOKEN.isascii():
    raise RuntimeError("A private MCP client token of at least 32 characters is required")
state = State(os.environ.get("BLENDER_MCP_STATE_DIR", str(Path.home() / ".local/share/blender-mcp")))
attempts = deque()

mcp = MCPServer("Blender MCP")
devices = {}  # device ID -> (websocket, bearer token), never logged
selected_device = None  # process-wide; never automatically switches to another device
pending = {}  # request ID -> (device ID, websocket, future)
captures = {}  # request ID -> bounded per-request assembly

def target_device():
    registered = state.devices()
    if selected_device is not None:
        if not any(item["id"] == selected_device for item in registered):
            raise RuntimeError("selected_device_revoked")
        target = selected_device
    elif len(registered) == 1:
        target = registered[0]["id"]
    elif not registered:
        raise RuntimeError("device_offline")
    else:
        raise RuntimeError("device_selection_required")
    session = devices.get(target)
    if session is None or state.resolve(session[1]) != target:
        raise RuntimeError("device_offline")
    return target, session[0]

def has_target():
    try:
        target_device(); return True
    except RuntimeError:
        return False

class DeviceCommandError(RuntimeError):
    def __init__(self, code, details=None):
        super().__init__(code)
        self.details = details

def job_target_id():
    registered = state.devices()
    if selected_device is not None:
        if not any(item["id"] == selected_device for item in registered):
            raise RuntimeError("selected_device_revoked")
        return selected_device
    if len(registered) == 1:
        return registered[0]["id"]
    if not registered:
        raise RuntimeError("device_offline")
    raise RuntimeError("device_selection_required")

async def invoke(command, params, reply_field="scene", *, target_id=None, request_id=None):
    if target_id is None:
        target_id, websocket = target_device()
    else:
        session = devices.get(target_id)
        if not any(item["id"] == target_id for item in state.devices()):
            raise RuntimeError("selected_device_revoked")
        if session is None or state.resolve(session[1]) != target_id:
            raise RuntimeError("device_offline")
        websocket = session[0]
    script = command == "execute_scripts"
    code_size = sum(len(x.encode("utf-8")) for x in (params.get("codes") or [params.get("code", "")])) if script else 0
    payload = json.dumps(params, ensure_ascii=False, separators=(",", ":")).encode("utf-8") if script else b""
    needs_v2 = script and (code_size > 16384 or (code_size > 8192 and len(payload) > 24576) or len(payload) > 32000 or len(params.get("target_ids", [])) > 256 or len(params.get("codes", [])) > 4 or "return_ids" in params)
    large_script = script and (code_size > 8192 or needs_v2)
    upload_max = 24576
    if large_script:
        try:
            cap = await asyncio.wait_for(invoke("script_capabilities", {}, "result", target_id=target_id), timeout=3)
        except (RuntimeError, asyncio.TimeoutError, KeyError, TypeError):
            raise RuntimeError("script_upload_unavailable") from None
        if devices.get(target_id, (None,))[0] is not websocket or not isinstance(cap, dict):
            raise RuntimeError("script_upload_unavailable")
        if cap.get("script_upload_version") == 2 and cap.get("code_bytes") == 65536 and cap.get("script_upload_max_payload_bytes") == 524288 and cap.get("large_run_version") == 1:
            upload_max = 524288
        elif needs_v2 or cap.get("script_upload_version") != 1 or cap.get("code_bytes") != 16384:
            raise RuntimeError("script_upload_unavailable")
    if len(pending) >= 16 or sum(1 for item in pending.values() if item[0] == target_id) >= 8:
        raise RuntimeError("too_many_requests")
    request_id = request_id or secrets.token_hex(16)
    future = asyncio.get_running_loop().create_future()
    pending[request_id] = (target_id, websocket, future)
    timeout_seconds = 110 if command in ("execute_scripts", "save_scripts", "run_saved") else 40
    message = {"id": request_id, "command": command, "params": params,
               "deadline_ms": int((time.time() + timeout_seconds) * 1000)}
    try:
        if large_script:
            if len(payload) > upload_max: raise RuntimeError("request_too_large")
            chunks = [payload[i:i + 8192] for i in range(0, len(payload), 8192)]
            digest = hashlib.sha256(payload).hexdigest()
            for seq, part in enumerate(chunks):
                frame = {"id": request_id, "kind": "script_upload_chunk", "seq": seq, "data": base64.b64encode(part).decode("ascii"), "deadline_ms": message["deadline_ms"]}
                await websocket.send_json(frame)
            message["params"] = {"upload_size": len(payload), "chunks": len(chunks), "sha256": digest}
        if len(json.dumps(message, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) > 32768:
            raise RuntimeError("request_too_large")
        await websocket.send_json(message)
        reply = await asyncio.wait_for(future, timeout=timeout_seconds)
        if not reply.get("ok"):
            error_value = reply.get("error", "device_error")
            if isinstance(error_value, dict) and set(error_value) == {"code", "details"} and isinstance(error_value.get("code"), str):
                details = validate_device_error_details(error_value.get("details"))
                raise DeviceCommandError(error_value["code"], details)
            raise RuntimeError(error_value if isinstance(error_value, str) else "device_error")
        return reply[reply_field]
    except asyncio.TimeoutError:
        raise RuntimeError("timeout_outcome_unknown") from None
    finally:
        pending.pop(request_id, None)

LIMIT_FIELDS = {
    "runtime_heap_mib": (64,128,16), "vertices": (100000,250000,3), "indices": (600000,1500000,3),
    "meshes": (256,512,1), "changes": (2048,4096,1), "snapshot_mib": (8,16,1), "result_mib": (32,64,1),
    "execution_seconds": (15,30,1), "code_kib": (32,64,1), "batch": (8,16,1), "targets": (2048,4096,1),
}

def validated_settings(value):
    raw=value.get("limit_settings")
    if value.get("limit_settings_version") != 1 or not isinstance(raw,dict) or set(raw)!=set(LIMIT_FIELDS): return None
    for name,(default,engine,minimum) in LIMIT_FIELDS.items():
        item=raw[name]
        if not isinstance(item,dict) or set(item)!={"configured","default","maximum","engine","effective"}: return None
        if item["default"]!=default or item["maximum"]!=default*100 or item["engine"]!=engine: return None
        configured=item["configured"]; actual=item["effective"]
        if type(configured) is not int or not minimum<=configured<=default*100: return None
        lower=0 if name in ("snapshot_mib","result_mib") else minimum
        if type(actual) not in (int,float) or not lower<=actual<=min(configured,engine): return None
        if name not in ("snapshot_mib","result_mib","runtime_heap_mib") and (type(actual) is not int or actual!=min(configured,engine)): return None
    return raw

OBSERVATION_VIEWS=("current","front","back","left","right","top","bottom","iso")

def observation_supported(value):
    return isinstance(value,dict) and value.get("observation_version")==1 and value.get("capture_max_dimension")==2048 and value.get("capture_max_bytes")==2097152

def capture_info(scripts):
    if scripts.get("capture_viewport")!="supported": return {"status":"unknown"}
    availability={"foreground_only":True,"viewport_attached":scripts.get("viewport_attached")}
    if scripts.get("observation_supported") is True:
        return {**availability,"status":"supported","format":"image/jpeg","max_dimension":2048,"default_max_dimension":640,
                "max_bytes":2097152,"max_views":4,"multi_total_bytes":4194304,
                "actions":["capture","capture_multi"],"views":list(OBSERVATION_VIEWS) + (["saved"] if scripts.get("scene_details") else []),
                "params":{"max_dimension":"128..2048","target_ids":"1..256 object IDs or group_id; includes descendants","group_id":"existing group ID","view":"named direction","views":"1..4 unique directions for capture_multi"},
                "camera":"separate offscreen view; user camera unchanged"}
    return {**availability,"status":"supported","format":"image/jpeg","max_dimension":640}

def validate_capture_params(action, params):
    allowed={"max_dimension","target_ids","group_id"}|({"view"} if action=="capture" else {"views"})
    if action not in ("capture","capture_multi") or set(params)-allowed: raise ValueError("invalid_capture_params")
    dim=params.get("max_dimension",640)
    if type(dim) is not int or not 128<=dim<=2048: raise ValueError("invalid_capture_params")
    if "target_ids" in params:
        ids=params["target_ids"]
        if "group_id" in params or not isinstance(ids,list) or not 1<=len(ids)<=256 or not all(isinstance(x,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}",x) for x in ids) or len(set(ids))!=len(ids): raise ValueError("invalid_capture_params")
    if "group_id" in params and (not isinstance(params["group_id"],str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}",params["group_id"])): raise ValueError("invalid_capture_params")
    if action=="capture":
        view=params.get("view","current")
        if view == "saved":
            if "target_ids" in params or "group_id" in params:
                raise ValueError("invalid_capture_params")
        elif view not in OBSERVATION_VIEWS:
            raise ValueError("invalid_capture_params")
        return [view]
    views=params.get("views")
    if not isinstance(views,list) or not 1<=len(views)<=4 or not all(isinstance(v,str) and v in OBSERVATION_VIEWS for v in views) or len(set(views))!=len(views): raise ValueError("invalid_capture_params")
    return views


async def invoke_capture(params=None, session=None):
    params={} if params is None else params
    target_id, websocket = session or target_device()
    session_entry=devices.get(target_id)
    if session_entry is None or session_entry[0] is not websocket or state.resolve(session_entry[1])!=target_id:
        raise RuntimeError("device_offline")
    if len(captures) >= 2 or len(pending) >= 16 or sum(1 for item in pending.values() if item[0] == target_id) >= 8:
        raise RuntimeError("too_many_requests")
    request_id = secrets.token_hex(16)
    future = asyncio.get_running_loop().create_future()
    pending[request_id] = (target_id, websocket, future)
    captures[request_id] = CaptureBuffer(params.get("max_dimension",640),2097152) if params else CaptureBuffer()
    try:
        await websocket.send_json({"id": request_id, "command": "capture_viewport", "params": params,
                                   "deadline_ms": int((time.time() + 15) * 1000)})
        return await asyncio.wait_for(future, timeout=15)
    except asyncio.TimeoutError:
        raise RuntimeError("capture_timeout") from None
    finally:
        captures.pop(request_id, None)
        pending.pop(request_id, None)


@mcp.tool()
async def get_scene() -> dict:
    try: return await invoke("get_scene", {})
    except RuntimeError as exc:
        if str(exc)=="scene_response_too_large": return {"status":"error","error":{"code":"scene_response_too_large","message":"Use query_scene summary/list with fields and pagination","outcome":"not_applied"}}
        raise

@mcp.tool()
async def create_object(primitive: Literal["CUBE", "SPHERE"]) -> dict:
    return await invoke("create_object", {"primitive": primitive})

@mcp.tool()
async def set_transform(object_id: str, position: list[float], rotation: list[float], scale: list[float]) -> dict:
    return await invoke("set_transform", {"object_id": object_id, "position": position, "rotation": rotation, "scale": scale})

@mcp.tool()
async def delete_object(object_id: str) -> dict:
    return await invoke("delete_object", {"object_id": object_id})

# Draft interface: unsupported safeguards are rejected, never silently ignored.
DEFAULT_ACTIONS = {
    "get_capabilities": "summary", "execute_scripts": "run", "query_scene": "summary",
    "query_scripts": "list", "capture_viewport": "capture", "render": "start",
    "import_asset": "import", "export_asset": "export", "manage_history": "undo",
    "manage_job": "get", "get_diagnostics": "summary",
}
TOOL_STATUS = {
    "get_capabilities": "device_gated", "query_scene": "device_gated", "get_diagnostics": "device_gated", "manage_job": "relay_only",
    "execute_scripts": "device_gated", "capture_viewport": "device_gated", "query_scripts": "device_gated",
    **{name: "unsupported" for name in DEFAULT_ACTIONS if name not in ("get_capabilities", "query_scene", "get_diagnostics", "execute_scripts", "capture_viewport", "query_scripts", "manage_job")},
}


def result(data: dict, *, error: bool = False) -> CallToolResult:
    return CallToolResult(content=[TextContent(type="text", text=json.dumps(data, ensure_ascii=False))],
                          structured_content=data, is_error=error)


def failure(code: str, message: str, *, retryable: bool = False, outcome: str = "not_applied", details: dict | None = None, operation_id: str | None = None) -> CallToolResult:
    guidance = {"device_selection_required": "Select an online device: get_capabilities request={action:list_devices}, then request={action:select_device,params:{device_id:ID}}.", "device_offline": "The target is offline. Connect it from the Android app; then list_devices and select_device.", "script_upload_unavailable": "The selected app does not support these extended script limits. Check get_capabilities and reduce code/targets/batch or update the app.", "change_limit": "Too many change commands. Check current/maximum and split only when necessary.", "mesh_count_limit": "Too many new meshes for this run.", "vertex_limit": "Total generated vertices exceed the run limit.", "index_limit": "Total generated indices exceed the run limit.", "memory_budget": "Current device memory budget is insufficient; reduce geometry or snapshot size."}
    error = {"code": code, "message": guidance.get(code, message), "retryable": retryable, "outcome": outcome}
    if details:
        error["details"] = details
    if operation_id:
        error["operation_id"] = operation_id
    return result({"status": "error", "error": error}, error=True)

def validate_device_error_details(value):
    if isinstance(value,dict) and set(value)=={"stage","current","maximum","unit"} and value.get("stage")=="request":
        ceiling={"bytes":65536,"scripts":16,"objects":4096}.get(value["unit"]) if isinstance(value["unit"],str) else None
        if ceiling is not None and type(value["maximum"]) is int and type(value["current"]) is int and 1<=value["maximum"]<=ceiling and value["maximum"]<value["current"]<=ceiling: return value
        return None
    if isinstance(value, dict) and set(value) == {"stage","limit","current","maximum","unit","function","script_index"}:
        limits = {"change_limit": ("changes", (4096,)), "mesh_count_limit": ("meshes", (16,512)), "vertex_limit": ("vertices", (250000,)), "index_limit": ("indices", (1500000,))}
        name = value.get("limit")
        if isinstance(name,str) and name in limits and value["stage"] == "runtime" and value["unit"] == limits[name][0] and type(value["maximum"]) is int and 1 <= value["maximum"] <= max(limits[name][1]) and type(value["current"]) is int and value["maximum"] < value["current"] <= 100_000_000 and type(value["script_index"]) is int and 0 <= value["script_index"] < 16 and value["function"] in ("mesh","setTransform","setMaterial","setParent","setVisible","rename","delete"):
            return value
        return None
    if isinstance(value, dict) and set(value) == {"stage", "current", "maximum", "unit"}:
        if (((value["stage"], value["unit"], value["maximum"]) == ("snapshot", "objects", 256) or (value["stage"] in ("snapshot","result","apply") and value["unit"] == "bytes" and type(value["maximum"]) is int and 0 <= value["maximum"] <= 100_000_000)) and
                type(value["current"]) is int and type(value["maximum"]) is int and
                0 <= value["current"] <= 100_000_000):
            return value
        return None
    fields = {"kind", "message", "stage", "script_index", "object_index", "vertex_index", "index_index", "line", "column", "stack_frames"}
    timing = {"execution_ms", "validation_ms", "apply_ms"}
    if not isinstance(value, dict) or not fields <= set(value) or set(value) - fields - timing:
        return None
    if value.get("stage") not in {"runtime", "validation", "apply", "unknown"}:
        return None
    if value.get("kind") not in {"SyntaxError", "TypeError", "ReferenceError", "RangeError", "Error", "InternalError", "ValidationError", "unknown", "validation"}:
        return None
    message = value.get("message")
    if not isinstance(message, str) or not 1 <= len(message) <= 240 or any(ord(c) < 32 for c in message) or re.search(r"https?://|(?:[A-Za-z]:)?/(?:[^\s/:]+/)+", message, re.I):
        return None
    bounds = {"script_index":16,"object_index":4096,"vertex_index":250000,"index_index":1500000,"line":100001,"column":100001,"stack_frames":17}
    for key, upper in bounds.items():
        item = value.get(key)
        lower = 1 if key in ("line","column") else 0
        if item is not None and (type(item) is not int or not lower <= item < upper):
            return None
    for key in timing:
        item = value.get(key)
        if item is not None and (type(item) is not int or not 0 <= item <= 110_000):
            return None
    safe_message = re.sub(r"(?i)bearer\s+[A-Za-z0-9._~-]+", "Bearer [redacted]", message)
    safe_message = re.sub(r"(?i)(token|secret|password|api[_-]?key)\s*[:=]\s*[^\s,;]+", r"\1=[redacted]", safe_message)
    safe_message = re.sub(r"(?i)\b(?:[a-f0-9]{32,}|[A-Za-z0-9_-]{48,})\b", "[redacted]", safe_message)
    return {**{key: value[key] for key in fields}, **{key: value[key] for key in timing if key in value}, "message": safe_message}


def parse_request(tool: str, request: dict | None):
    if request is None:
        request = {}
    if not isinstance(request, dict):
        return None, failure("invalid_request", "request must be an object")
    # Retain the previous local draft query form; it has never been deployed.
    legacy = tool == "query_scene" and bool(set(request) & {"offset", "primitive"}) and "action" not in request and "params" not in request
    if legacy:
        if set(request) - {"offset", "limit", "primitive"}:
            return None, failure("invalid_request", "Unknown query field")
        request = {"action": "list", "params": {k: v for k, v in request.items() if k != "limit"},
                   **({"limit": request["limit"]} if "limit" in request else {})}
    allowed = {"action", "params", "cursor", "limit", "operation_id", "expected_revision"}
    if set(request) - allowed:
        return None, failure("invalid_request", "Unknown request field; action-specific arguments belong inside request.params (e.g. select_device params.device_id).")
    action = request.get("action", DEFAULT_ACTIONS[tool])
    params = request.get("params", {})
    if not isinstance(action, str) or not re.fullmatch(r"[a-z][a-z0-9_]{0,63}", action) or not isinstance(params, dict):
        return None, failure("invalid_request", "Invalid action or params")
    for name in ("cursor", "operation_id", "expected_revision"):
        if name in request:
            value = request[name]
            if not isinstance(value, str) or not 1 <= len(value) <= 256:
                return None, failure("invalid_request", f"Invalid {name}")
            if name == "operation_id" and tool == "execute_scripts" and re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", value):
                continue
            return None, failure("unsupported", f"{name} is not implemented")
    limit = request.get("limit")
    if "limit" in request and (type(limit) is not int or not 1 <= limit <= 50):
        return None, failure("invalid_request", "limit must be an integer from 1 to 50")
    if "limit" in request and not (tool == "query_scene" and action in ("list","groups","group_members","spatial_search")):
        return None, failure("unsupported", "limit is not supported for this action")
    return (action, params, limit, request.get("operation_id")), None


async def android_script_capabilities():
    try:
        target_device()
    except RuntimeError as exc:
        return {"status": "unknown", "reason": str(exc)}
    try:
        value = await asyncio.wait_for(invoke("script_capabilities", {}, "result"), timeout=3)
        if not isinstance(value, dict) or type(value.get("enabled")) is not bool or value.get("language") != "javascript":
            return {"status": "unknown", "reason": "invalid_device_response"}
        api = {"mesh(name, vertices, indices)": "returns temporary handle"}
        if value.get("mesh_origin_center") is True:
            api["mesh(name, vertices, indices, {origin: 'center' | 'keep'})"] = "center: bounds midpoint, preserves geometry; keep/default: original local coordinates"
        if value.get("api_version") in (2, 3, 4, 5, 6, 7):
            api.update({"list()": "snapshot objects", "get(id)": "snapshot object or null",
                        "setTransform(id, {position?, rotation?, scale?})": "world vectors [x,y,z]",
                        "rename(id, name)": "name 1..60 characters", "delete(id)": "delete object",
                        "output(value)": "JSON result, maximum 8192 bytes"})
        if value.get("snapshot_fields") is True:
            api["list(fields?)"] = "Optional list of needed metadata fields; prefer concise on-device analysis"
            api["get(id, fields?)"] = "Optional metadata field projection"
        if value.get("api_version") == 7 and isinstance(value.get("hierarchy_functions"), dict):
            api["setParent(childId,parentIdOrNull)"] = "keep-world; rejects cycle, singular parent and shear"
            api["setVisible(id,boolean)"] = "sets local visibility; parent hide propagates"
        if value.get("api_version") == 7 and value.get("materials") is True:
            api["setMaterial(id, {baseColor:[r,g,b,a], metallic, roughness, emissive:[r,g,b]})"] = "PBR values: color/alpha/metallic/roughness 0..1, emissive 0..100"
        if value.get("flat_vertices") is True: api["mesh(name, vertices, indices)"]="vertices: [[x,y,z],...] or flat [x,y,z,...]; indices are triangle triples in a flat array; returns temporary handle"
        if value.get("partial_material") is True: api["setMaterial(id, patch)"]="Optional baseColor, metallic, roughness, emissive; omitted fields preserve values; at least one known field"
        if value.get("mesh_counts") is True: api["list(fields?)"]="Metadata includes vertexCount/indexCount (custom mesh only; otherwise null), groupId/meshId; no raw vertices or world bounds"
        modern = value.get("large_run_version") == 1 and value.get("script_upload_version") == 2 and value.get("code_bytes") == 65536
        expanded = (value.get("snapshot_upload_version") == 1 and value.get("snapshot_transport_bytes") == (67108864 if modern else 16777216) and value.get("snapshot_chunk_bytes") == 131072 and value.get("snapshot_bytes") == (16777216 if modern else 2097152))
        scoped = value.get("snapshot_scope") is True or value.get("script_upload_version") == 1
        snapshot_max = (16777216 if modern else 2097152) if expanded else 65536
        budget = value.get("snapshot_budget_bytes")
        if not expanded or type(budget) is not int or not 0 <= budget <= snapshot_max: budget = None
        def measured(key, ceiling):
            v = value.get(key)
            return v if modern and type(v) is int and 0 <= v <= ceiling else None
        geometry = {"vertices": 250000 if modern else 20000, "indices": 1500000 if modern else 60000,
                    "meshes": 512 if modern else 16, "saved_meshes": 16, "changes": 4096 if modern else 64}

        settings=validated_settings(value) if modern else None
        def effective(key, fallback):
            return settings[key]["effective"] if settings is not None else fallback
        if settings is not None:
            for key in ("vertices","indices","meshes","changes"): geometry[key]=int(effective(key,geometry[key]))
            geometry["saved_meshes"]=min(16,geometry["meshes"])
            snapshot_max=int(min(snapshot_max,settings["snapshot_mib"]["engine"]*1048576,settings["snapshot_mib"]["configured"]*1048576))
        version=value.get("app_version")
        version=version if isinstance(version,str) and re.fullmatch(r"[0-9]+(?:\.[0-9]+){1,3}(?:-dev)?",version) else None
        return {"status": "development_enabled" if value["enabled"] else "development_disabled",
                "timeline":{"query":"timeline","edit":"timeline_edit","operations":list(TIMELINE_OPS if value["timeline_version"]==3 else TIMELINE_OPS[:-1]),"foreground_only":value["timeline_version"]==1} if type(value.get("timeline_version")) is int and value["timeline_version"] in (1,2,3) else None,
                "app_version":version,"limit_settings":settings,"observation_supported":observation_supported(value),
                "spatial_query":{"actions":list(spatial.ACTIONS),"max_vertex_index_visits":2000000,"search_page_candidates_max":50,"bounds":"exact vertex AABB; includes touching; not mesh collision","volume":"signed estimate; watertightness not verified"} if value.get("spatial_query_version")==1 else None,
                "scene_details":{"query_actions":["mesh_detail","studio"],"edit_actions":{
                    "mesh_edit":["move_face","move_edge","extrude_face","face_material","uv","texture"],
                    "studio_edit":["lighting","camera"]},"saved_camera_view":"saved","texture_size_max":64}
                    if value.get("scene_detail_version")==1 else None,
                "vertex_edit":{"query_action":"query_scene.vertex","edit_action":"execute_scripts.move_vertex",
                               "index_base":0,"coordinate_system":"mesh local absolute"} if value.get("vertex_edit_version")==1 else None,
                "origin_pivot":{"query_actions":["origin","pivot"],"edit_action":"execute_scripts.transform_edit","operations":["reset_origin","set_pivot","transform"],"origin_modes":["mean","bounds","bottom","custom"],"pivot_modes":["median","individual","active","custom"],"scale_amount":"natural log of scale factor, -4..4","coordinate_system":"world Y-up","max_objects":256} if value.get("origin_pivot_version")==1 else None,
                "groups": {"query_actions":["groups","group_members"],"edit_action":"execute_scripts.group_edit","operations":["create","rename","move","assign","dissolve"],"max_members_per_edit":256} if value.get("group_api_version")==1 else None,
                "flat_vertices":value.get("flat_vertices") is True,"partial_material":value.get("partial_material") is True,"mesh_counts":value.get("mesh_counts") is True,
                "snapshot": {"max_objects": None if expanded else 256, "max_bytes": snapshot_max, "current_budget_bytes": budget,
                             "transport_ceiling_bytes": (67108864 if modern else 16777216) if expanded else 65536, "chunk_bytes": 131072 if expanded else None,
                             "target_ids": "supported" if scoped else "unknown", "empty_target_ids": expanded and value.get("snapshot_empty") is True,
                             "run_params": "omit target_ids for all; specify nonempty IDs for scoped read/edit; [] for creation-only if supported",
                             "target_ids_max": int(effective("targets",4096)) if modern else 256, "guidance": "Use only needed objects; whole-scene analysis stays on device. Return concise model.output summaries."},
                "language": "javascript", "api": "model.mesh", "functions": api, "code_bytes": int(effective("code_kib",64))*1024 if modern else 16384 if value.get("script_upload_version") == 1 and value.get("code_bytes") == 16384 else 8192,
                "geometry_limits": geometry, "runtime_heap_bytes": measured("runtime_heap_bytes",134217728), "runtime_heap_ceiling_bytes": 134217728 if modern else 16777216,
                "result_budget_bytes": measured("result_budget_bytes",67108864), "execution_timeout_ms": int(effective("execution_seconds",30))*1000 if modern else 5000,
                "packed_geometry": modern and value.get("packed_geometry") is True, "result_counts": modern and value.get("result_counts") is True,
                "model_output_bytes":8192, "batch_output_bytes":6144, "created_id_preview_max":16, "saved_update_targets_max":16,
                "return_ids": "optional boolean; at most 16 IDs of each type, counts are complete" if modern else None,
                "result_bytes": 67108864 if modern and value.get("result_bytes") == 67108864 else 16777216 if value.get("result_bytes") == 16777216 and value.get("result_chunk_bytes") == 131072 else 8388608 if value.get("result_bytes") == 8388608 and value.get("result_chunk_bytes") == 65536 else 65536,
                "result_chunk_bytes": 131072 if modern and value.get("result_bytes") == 67108864 else 131072 if value.get("result_bytes") == 16777216 and value.get("result_chunk_bytes") == 131072 else 65536 if value.get("result_bytes") == 8388608 and value.get("result_chunk_bytes") == 65536 else None,
                "saved_code_bytes": min(8192,int(effective("code_kib",8))*1024), "script_upload_max_payload_bytes": 524288 if modern else 24576 if value.get("script_upload_version") == 1 else None,
                "batch_scripts": "supported" if value.get("api_version") in (3, 4, 5, 6, 7) and value.get("batch_scripts") is True else "unknown",
                "batch_max_codes": int(effective("batch",16)) if modern else 4 if value.get("api_version") in (3, 4, 5, 6, 7) and value.get("batch_scripts") is True else None,
                "saved_batch_max_codes": min(4,int(effective("batch",4))), "saved_scripts": "supported" if value.get("api_version") in (4, 5, 6, 7) and value.get("saved_scripts") is True else "unknown",
                "saved_script_modes": ((["append", "update", "replace"] if value.get("api_version") in (6, 7) and value.get("replace_scripts") is True else ["append", "update"]) if value.get("api_version") in (5, 6, 7) and value.get("update_scripts") is True else ["append"]) if value.get("api_version") in (4, 5, 6, 7) and value.get("saved_scripts") is True else [],
                "saved_script_actions": {"save_run": "codes[1..4]", "query_list": "offset?", "query_get": "script_id", "update_source": "script_id, expected_version, code", "run_saved": ("script_id, mode=append | update+target_ids | replace" if value.get("api_version") in (6, 7) and value.get("replace_scripts") is True else "script_id, mode=append | mode=update, target_ids") if value.get("api_version") in (5, 6, 7) and value.get("update_scripts") is True else "script_id, mode=append"} if value.get("api_version") in (4, 5, 6, 7) and value.get("saved_scripts") is True else {},
                "delete_script_action": "execute_scripts.delete_script: script_id, expected_version" if value.get("api_version") in (6, 7) and value.get("delete_scripts") is True else None,
                "delete_scripts": "supported" if value.get("api_version") in (6, 7) and value.get("delete_scripts") is True else "unknown",
                "replace_policy": "all existing owned generated IDs; manual edits may be overwritten; IDs change" if value.get("api_version") in (6, 7) and value.get("replace_scripts") is True else "unknown",
                "viewport_attached":value.get("viewport_attached") if type(value.get("viewport_attached")) is bool else None,
                "capture_viewport": "supported" if value.get("capture_viewport") is True else "unknown",
                "diagnostics": value.get("diagnostics") if isinstance(value.get("diagnostics"), dict) else {"status": "unknown"},
                "structured_errors": value.get("structured_errors") if isinstance(value.get("structured_errors"), dict) else {"status": "unknown"},
                "local_glb_import": value.get("local_glb_import") if isinstance(value.get("local_glb_import"), dict) else {"status": "unknown"}}
    except Exception:
        return {"status": "unknown", "reason": "capability_unavailable"}


def valid_script_result(value, saved=False, replacing=False):
    if not isinstance(value, dict):
        return False
    legacy = {"created_ids","created_count"}
    if "output" in value or saved: legacy.add("output")
    if saved: legacy.add("script_ids")
    if replacing: legacy.add("replaced_ids")
    modern = {"created_ids_truncated","updated_count","deleted_count"}
    optional = {"updated_ids","updated_ids_truncated","deleted_ids","deleted_ids_truncated"}
    is_modern = modern <= set(value)
    if is_modern and "output" not in value: return False
    expected = legacy | (modern if is_modern else set())
    if set(value) not in (expected, expected | optional) or (not is_modern and set(value) != expected):
        return False
    def ids_valid(ids, maximum):
        return isinstance(ids,list) and len(ids) <= maximum and all(isinstance(x,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}",x) for x in ids) and len(set(ids)) == len(ids)
    ids,count = value["created_ids"], value["created_count"]
    if not ids_valid(ids,16) or type(count) is not int or not (0 if "output" in value else 1) <= count <= (16 if saved or not is_modern else 512):
        return False
    if is_modern:
        if len(ids) != min(count,16) or type(value["created_ids_truncated"]) is not bool or value["created_ids_truncated"] != (count > len(ids)):
            return False
        for name in ("updated","deleted"):
            total=value[name+"_count"]
            if type(total) is not int or not 0 <= total <= 4352: return False
            if name+"_ids" in value:
                preview=value[name+"_ids"]; truncated=value[name+"_ids_truncated"]
                if not ids_valid(preview,16) or len(preview)!=min(total,16) or type(truncated) is not bool or truncated!=(total>len(preview)): return False
    elif count != len(ids):
        return False
    if replacing and (count<1 or not ids_valid(value["replaced_ids"],256) or not value["replaced_ids"] or set(value["replaced_ids"]).intersection(ids)):
        return False
    if saved and (not ids_valid(value["script_ids"],4) or not value["script_ids"]):
        return False
    if "output" in value:
        try:
            encoded=json.dumps([value["output"]],ensure_ascii=False,allow_nan=False,separators=(",",":")).encode("utf-8")
            if len(encoded) > (12288 if is_modern else 8192): return False
        except (TypeError, ValueError, UnicodeError, RecursionError):
            return False
    return True

def valid_batch_result(value, codes):
    reports = value.get("output")
    if not isinstance(reports,list) or len(reports)!=len(codes): return False
    modern = "created_ids_truncated" in value
    fields = {"index","created_ids","output"} | ({"created_count"} if modern else set())
    for index,r in enumerate(reports):
        if not isinstance(r,dict) or set(r)!=fields or type(r["index"]) is not int or r["index"]!=index or not isinstance(r["created_ids"],list): return False
        if modern and (type(r["created_count"]) is not int or not len(r["created_ids"])<=r["created_count"]<=512): return False
    if [x for r in reports for x in r["created_ids"]] != value["created_ids"]: return False
    if modern:
        if sum(r["created_count"] for r in reports)!=value["created_count"]: return False
        try:
            if len(json.dumps([[r["output"] for r in reports]],ensure_ascii=False,allow_nan=False,separators=(",",":")).encode("utf-8"))>6144: return False
        except (TypeError,ValueError,UnicodeError,RecursionError): return False
    return True


def valid_script_query(data, query):
    def valid_id(value):
        return isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", value) is not None
    if not isinstance(data, dict): return False
    try:
        if len(json.dumps(data, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")) > 24576: return False
        if query["action"] == "list":
            if set(data) != {"scripts", "offset", "total"} or data["offset"] != query["offset"] or type(data["offset"]) is not int or type(data["total"]) is not int or not 0 <= data["total"] <= 32 or not isinstance(data["scripts"], list) or len(data["scripts"]) > 10: return False
            return all(isinstance(x, dict) and set(x) == {"id", "version", "runs"} and valid_id(x["id"]) and type(x["version"]) is int and 1 <= x["version"] <= 4 and type(x["runs"]) is int and 0 <= x["runs"] <= 16 for x in data["scripts"])
        if set(data) != {"script"} or not isinstance(data["script"], dict): return False
        record = data["script"]
        if set(record) != {"id", "revisions", "runs"} or record["id"] != query["script_id"] or not isinstance(record["revisions"], list) or not 1 <= len(record["revisions"]) <= 4 or not isinstance(record["runs"], list) or len(record["runs"]) > 16: return False
        for index, rev in enumerate(record["revisions"]):
            if not isinstance(rev, dict) or set(rev) != {"version", "source"} or type(rev["version"]) is not int or rev["version"] != index + 1 or not isinstance(rev["source"], str) or not 1 <= len(rev["source"].encode("utf-8")) <= 8192: return False
        for run in record["runs"]:
            if not isinstance(run, dict) or set(run) not in ({"version", "created_ids"}, {"version", "created_ids", "mode", "target_ids"}, {"version", "created_ids", "mode", "removed_ids"}) or type(run["version"]) is not int or not 1 <= run["version"] <= len(record["revisions"]) or not isinstance(run["created_ids"], list) or len(run["created_ids"]) > 16 or not all(valid_id(x) for x in run["created_ids"]) or len(set(run["created_ids"])) != len(run["created_ids"]): return False
            if "mode" in run:
                if run["mode"] == "update":
                    if set(run) != {"version", "created_ids", "mode", "target_ids"} or run["created_ids"] or not isinstance(run["target_ids"], list) or not 1 <= len(run["target_ids"]) <= 16 or not all(valid_id(x) for x in run["target_ids"]) or len(set(run["target_ids"])) != len(run["target_ids"]): return False
                elif run["mode"] == "replace":
                    if set(run) != {"version", "created_ids", "mode", "removed_ids"} or not isinstance(run["removed_ids"], list) or not 1 <= len(run["removed_ids"]) <= 256 or not all(valid_id(x) for x in run["removed_ids"]) or len(set(run["removed_ids"])) != len(run["removed_ids"]): return False
                else: return False
        return True
    except (ValueError, TypeError, UnicodeError, RecursionError):
        return False


TIMELINE_OPS = ("play","pause","seek","save","restore","reset","configure","key","delete_key","physics")
def valid_timeline(p, editing):
    import math
    def number(x):
        return type(x) in (int,float) and abs(x)<=1e30 and math.isfinite(x)
    if "object_id" in p and (not isinstance(p["object_id"],str) or not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}",p["object_id"])):
        return False
    if not editing:
        return set(p)<= {"object_id"}
    op=p.get("op")
    if op not in TIMELINE_OPS:
        return False
    fields=set(p)-{"op"}
    if "ms" in p and (type(p["ms"]) is not int or not 0<=p["ms"]<=2147483647):
        return False
    if op in ("play","pause","save","reset"):
        return not fields
    if op in ("seek","restore"):
        return fields=={"ms"}
    if op=="physics":
        extra=fields-{"object_id","enabled"}
        return ("object_id" in p and type(p.get("enabled")) is bool
                and (p["enabled"] or not extra) and extra<={"force_n","velocity_m_s"}
                and all(isinstance(p[k],list) and len(p[k])==3 and
                        all(number(v) and abs(v)<=1e6 for v in p[k]) for k in extra))
    if op=="configure":
        if ("mass_kg" in p)!=("object_id" in p): return False
        return bool(fields) and fields<={"gravity_y","hz","object_id","mass_kg"} and number(p.get("gravity_y",0)) and number(p.get("mass_kg",1)) and p.get("mass_kg",1)>=1e-9 and abs(p.get("gravity_y",0))<=1e6 and type(p.get("hz",120)) is int and p.get("hz",120) in (60,120,240,480)
    if not {"object_id","ms"}<=fields: return False
    extra=fields-{"object_id","ms"}
    if op=="delete_key": return not extra
    return extra<={"position","rotation","scale"} and all(isinstance(p[k],list) and len(p[k])==3 and all(number(v) and (k!="scale" or v>0) for v in p[k]) for k in extra)


async def generic_tool(tool: str, request: dict | None) -> CallToolResult:
    global selected_device
    parsed, error = parse_request(tool, request)
    if error is not None:
        return error
    action, params, limit, operation_id = parsed
    if tool == "get_capabilities":
        if action == "list_devices" and not params:
            listed = [{**item, "connected": item["id"] in devices, "selected": item["id"] == selected_device} for item in state.devices()]
            return result({"status": "completed", "result": {"devices": listed, "selected_device": selected_device,
                           "selection_scope": "relay_process", "automatic_single_device": True}})
        if action == "select_device" and set(params) == {"device_id"}:
            device_id = params["device_id"]
            if not isinstance(device_id, str) or not re.fullmatch(r"[0-9a-f]{32}", device_id):
                return failure("invalid_request", "Invalid device ID")
            if not any(item["id"] == device_id for item in state.devices()):
                return failure("device_not_found", "Device is not registered")
            session = devices.get(device_id)
            if session is None or state.resolve(session[1]) != device_id:
                return failure("device_offline", "Device is not connected")
            selected_device = device_id
            return result({"status": "completed", "result": {"selected_device": device_id, "selection_scope": "relay_process"}})
        if action == "summary" and not params:
            scripts = await android_script_capabilities()
            return result({"status": "completed", "result": {
                "relay": {"interface_version": "0.2-draft", "device_protocol": "0.3.1", "device_connected": has_target(),
                          "tools": TOOL_STATUS, "limits": {"websocket_message_bytes": 32768, "mcp_request_bytes": 524288,
                                                            "request_timeout_seconds": 40, "script_request_timeout_seconds": 110}},
                "android": {"execute_scripts": scripts, "capture_viewport": capture_info(scripts)},
                "device_selection": {"list": {"action":"list_devices"}, "select": {"action":"select_device","params":{"device_id":"ID from list_devices"}}, "scope":"relay_process", "requires_online":True},
                "scene_query": {"actions": ["summary", "list"] + (["timeline"] if scripts.get("timeline") else []) + (["groups","group_members"] if scripts.get("groups") else []) + (["origin","pivot"] if scripts.get("origin_pivot") else []) + (list(spatial.ACTIONS) if scripts.get("spatial_query") else []) + (["vertex"] if scripts.get("vertex_edit") else []) + (["mesh_detail","studio"] if scripts.get("scene_details") else []), "list_params": ["offset", "primitive", "fields"], "limit_max": 50, "guidance": "Start with summary, request only required fields/pages; full scene only when necessary."},
                "legacy_tools": ["get_scene", "create_object", "set_transform", "delete_object"]}})
        if action == "domain" and set(params) == {"domain"}:
            if params["domain"] == "android":
                scripts = await android_script_capabilities()
                capture = capture_info(scripts)
                return result({"status": "completed", "result": {"android": {"execute_scripts": scripts, "capture_viewport": capture}}})
            if params["domain"] == "relay":
                return result({"status": "completed", "result": {"relay": {"tools": TOOL_STATUS, "interface_version": "0.2-draft"}}})
            return failure("unsupported", "Unknown capability domain")
        if action == "function" and set(params) == {"name"}:
            name = params["name"]
            if not isinstance(name, str) or name not in TOOL_STATUS:
                return failure("unsupported", "Unknown function")
            detail = {"name": name, "status": TOOL_STATUS[name], "default_action": DEFAULT_ACTIONS[name]}
            if name in ("execute_scripts", "capture_viewport", "query_scripts", "manage_job", "get_diagnostics"):
                info = await android_script_capabilities()
                detail["android_support"] = info if name == "execute_scripts" else capture_info(info) if name == "capture_viewport" else {"status": "supported"} if name in ("manage_job", "get_diagnostics") else {"status": info.get("capture_viewport" if name == "capture_viewport" else "saved_scripts", "unknown")}
            else:
                detail["android_support"] = {"status": "unknown"}
            return result({"status": "completed", "result": detail})
        return failure("invalid_request", "Supported actions: summary, domain, function, list_devices, select_device (params.device_id).")
    if tool == "get_diagnostics":
        if action != "summary" or params:
            return failure("unsupported", "Diagnostic action or params are not implemented")
        android = {"status": "unknown", "reason": "device_unavailable", "guidance": "Use get_capabilities.list_devices; connect the app and select an online device with params.device_id."}
        try:
            android = await invoke("diagnostics", {}, "result")
            if not isinstance(android, dict) or android.get("status") != "measured":
                android = {"status": "unknown", "reason": "invalid_device_response"}
        except (RuntimeError, KeyError, TypeError):
            pass
        return result({"status": "completed", "result": {"relay": {
            "device_connected": has_target(), "pending_requests": len(pending),
            "max_pending_requests": 16, "max_pending_per_device": 8, "websocket_message_bytes": 32768,
            "job_tracking": {"retention_days": 7, "max_records_per_device": 32, "exactly_once": False}}, "android": android}})
    if tool == "manage_job":
        if action != "get" or set(params) != {"operation_id", "device_id"}:
            return failure("invalid_request", "get requires operation_id and device_id")
        operation = params["operation_id"]; device_id = params["device_id"]
        if not isinstance(operation, str) or not re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", operation) or not isinstance(device_id, str) or not re.fullmatch(r"[0-9a-f]{32}", device_id):
            return failure("invalid_request", "Invalid job identifier")
        try:
            permitted = job_target_id()
        except RuntimeError as exc:
            return failure(str(exc), "Select the registered target device first")
        if device_id != permitted:
            return failure("device_selection_required", "Job belongs to a different selected device")
        job = state.get_job(device_id, operation)
        if job is None:
            return failure("job_not_found", "No retained job matches this device and operation_id")
        response = {"operation_id": job["operation_id"], "device_id": job["device_id"], "request_id": job["request_id"],
                    "status": job["status"], "outcome": job["outcome"], "started_at": job["started"], "updated_at": job["updated"]}
        if job["result_json"]:
            try: response["result"] = json.loads(job["result_json"])
            except (ValueError, TypeError): response["result_status"] = "unknown"
        if job["error_json"]:
            try: response["error"] = json.loads(job["error_json"])
            except (ValueError, TypeError): response["error_status"] = "unknown"
        return result({"status": "completed", "result": response})
    if tool == "query_scripts":
        if action == "list" and set(params) <= {"offset"}:
            offset = params.get("offset", 0)
            if type(offset) is not int or offset < 0:
                return failure("invalid_request", "Invalid offset")
            query = {"action": "list", "offset": offset, "limit": 10}
        elif action == "get" and set(params) == {"script_id"} and isinstance(params["script_id"], str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["script_id"]):
            query = {"action": "get", "script_id": params["script_id"]}
        else:
            return failure("unsupported", "Only list and get are supported")
        try:
            data = await invoke("query_scripts", query, "result")
            if not valid_script_query(data, query):
                raise ValueError()
        except RuntimeError as exc:
            code = str(exc)
            return failure("unsupported" if code == "invalid_command" else code if code in {"device_offline", "device_selection_required", "invalid_script_query", "selected_device_revoked"} else "device_error", "Script query failed")
        except (ValueError, TypeError, UnicodeError, KeyError):
            return failure("invalid_device_response", "Invalid script query result")
        return result({"status": "completed", "result": data})
    if (tool,action) in (("query_scene","timeline"),("execute_scripts","timeline_edit")):
        if operation_id is not None or not valid_timeline(params,tool=="execute_scripts"):
            return failure("invalid_timeline_request","Invalid timeline parameters")
        try:
            data=await invoke(action,params,"result")
            if not isinstance(data,dict) or type(data.get("ms")) is not int or type(data.get("playing")) is not bool:
                return failure("invalid_device_response","Invalid timeline response",outcome="unknown")
            return result({"status":"completed","result":data})
        except RuntimeError as exc:
            code=str(exc)
            known={"device_offline","device_selection_required","selected_device_revoked","editor_unavailable","object_not_found","physics_requires_unkeyed_root","scripts_disabled","invalid_timeline_request","sandbox_busy","too_many_requests","invalid_command"}
            return failure(code if code in known else "device_error","Timeline command failed",outcome="not_applied" if code in known else "unknown")
    if (tool, action) in {("query_scene", "mesh_detail"), ("query_scene", "studio"),
                          ("execute_scripts", "mesh_edit"), ("execute_scripts", "studio_edit")}:
        editing = tool == "execute_scripts"
        if operation_id is not None:
            return failure("unsupported", "Operation tracking is not available for these edits")
        if action == "mesh_detail" and set(params) == {"object_id"}:
            params = {**params, "offset": 0, "limit": 24}
        try:
            if len(json.dumps(params, allow_nan=False, ensure_ascii=False).encode("utf-8")) > 30000:
                return failure("invalid_request", "Scene details request exceeds device frame budget")
            data = await invoke(action, params, "result")
            if not isinstance(data, dict):
                raise TypeError()
            return result({"status": "completed", "result": data})
        except RuntimeError as exc:
            code = str(exc)
            rejected = {"object_not_found", "object_hidden", "mesh_required", "face_index_out_of_range",
                        "vertex_memory_budget", "scene_mesh_limit", "vertex_render_failed", "degenerate_face",
                        "surface_budget", "invalid_scene_detail_request", "device_offline", "device_selection_required",
                        "selected_device_revoked", "scripts_disabled", "sandbox_busy", "expired", "too_many_requests"}
            if code == "invalid_command":
                return failure("unsupported", "Connected app does not support scene details")
            return failure(code if code in rejected else "scene_detail_failed", "Scene detail request failed",
                           outcome="unknown" if editing and code not in rejected else "not_applied")
        except (ValueError, TypeError, KeyError):
            return failure("invalid_scene_detail_request", "Invalid scene detail request or device response",
                           outcome="unknown" if editing else "not_applied")
    if (tool, action) in {("query_scene", "vertex"), ("execute_scripts", "move_vertex")}:
        moving = action == "move_vertex"
        fields = {"object_id", "vertex_index"}
        object_id = params.get("object_id")
        index = params.get("vertex_index")
        def valid_position(position):
            return (isinstance(position, list) and len(position) == 3
                    and all(type(value) in (int, float) and -1e6 <= value <= 1e6 for value in position))
        if (set(params) != fields | ({"position"} if moving else set())
                or not isinstance(object_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", object_id)
                or type(index) is not int or not 0 <= index < 1_000_000
                or (moving and not valid_position(params["position"]))):
            return failure("invalid_request", "Invalid vertex parameters")
        if operation_id is not None:
            return failure("unsupported", "Operation tracking is not available for vertex edits")
        try:
            data = await invoke("move_vertex" if moving else "query_vertex", params, "result")
            if (not isinstance(data, dict) or set(data) != fields | {"position", "vertex_count"}
                    or data["object_id"] != object_id or type(data["vertex_index"]) is not int
                    or data["vertex_index"] != index or type(data["vertex_count"]) is not int
                    or not index < data["vertex_count"] <= 1_000_000 or not valid_position(data["position"])):
                raise ValueError()
            return result({"status": "completed", "result": data})
        except RuntimeError as exc:
            code = str(exc)
            rejected = {"object_not_found", "object_hidden", "mesh_required", "vertex_index_out_of_range",
                        "invalid_vertex_position", "vertex_memory_budget", "scene_mesh_limit", "invalid_vertex_request",
                        "vertex_render_failed", "device_offline", "device_selection_required", "selected_device_revoked",
                        "scripts_disabled", "sandbox_busy", "expired"}
            if code == "invalid_command":
                return failure("unsupported", "Connected app does not support vertex editing")
            return failure(code if code in rejected else "vertex_request_failed", "Vertex request failed",
                           outcome="unknown" if moving and code not in rejected else "not_applied")
        except (ValueError, TypeError, KeyError):
            return failure("invalid_device_response", "Invalid vertex response", outcome="unknown" if moving else "not_applied")
    if tool == "execute_scripts":
        if action == "transform_edit":
            if operation_id is not None: return failure("unsupported","Operation tracking is not available for transform edits")
            op=params.get("action")
            fields={"reset_origin":{"action","object_id","mode","point"},"set_pivot":{"action","mode","point"},"transform":{"action","object_ids","mode","axis","amount","active_id"}}
            if not isinstance(op,str) or op not in fields or set(params)!=fields[op]: return failure("invalid_request","Invalid transform parameters")
            def vid(v): return isinstance(v,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}",v) is not None
            def num(v,b=1000000): return type(v) in (int,float) and -b<=v<=b
            def point(v): return isinstance(v,list) and len(v)==3 and all(num(n) for n in v)
            mode=params["mode"]
            if op=="reset_origin":
                if not vid(params["object_id"]) or mode not in ("mean","bounds","bottom","custom") or not (point(params["point"]) if mode=="custom" else params["point"] is None): return failure("invalid_request","Invalid origin parameters")
            elif op=="set_pivot":
                if mode not in ("median","individual","active","custom") or not point(params["point"]): return failure("invalid_request","Invalid pivot parameters")
            else:
                ids=params["object_ids"]; active=params["active_id"]
                if not isinstance(ids,list) or not 1<=len(ids)<=256 or not all(vid(x) for x in ids) or len(set(ids))!=len(ids) or (active is not None and active not in ids) or type(params["axis"]) is not int or not 0<=params["axis"]<=2 or mode not in ("move","rotate","scale") or not num(params["amount"],4 if mode=="scale" else 1000000): return failure("invalid_request","Invalid transform selection or amount")
            try:
                data=await invoke("transform_edit",params,"result")
                if not isinstance(data,dict) or set(data)!={"updated_count","pivot"} or type(data["updated_count"]) is not int or data["updated_count"]<0 or not isinstance(data["pivot"],dict) or set(data["pivot"])!={"mode","point"} or data["pivot"]["mode"] not in ("median","individual","active","custom") or not point(data["pivot"]["point"]): raise ValueError()
                return result({"status":"completed","result":data})
            except RuntimeError as exc:
                code=str(exc);known={"invalid_transform_request","object_not_found","singular_transform","origin_memory_budget","origin_out_of_range","scene_mesh_limit","transform_render_failed","object_hidden","scripts_disabled","sandbox_busy","device_offline","device_selection_required","selected_device_revoked"}
                return failure("unsupported" if code=="invalid_command" else code if code in known else "transform_edit_failed","Hidden objects cannot be transformed" if code=="object_hidden" else "Transform edit failed",outcome="not_applied" if code in known or code=="invalid_command" else "unknown")
            except (ValueError,TypeError,KeyError): return failure("invalid_device_response","Invalid transform response",outcome="unknown")
        if action == "group_edit":
            if operation_id is not None: return failure("unsupported","Operation tracking is not available for group edits")
            op=params.get("action")
            fields={"create":{"action","name","parent_id","object_ids","child_group_ids"},"rename":{"action","group_id","name"},"move":{"action","group_id","parent_id"},"assign":{"action","object_ids","group_id"},"dissolve":{"action","group_id"}}
            if not isinstance(op,str) or op not in fields or set(params)!=fields[op]: return failure("invalid_request","Invalid group edit parameters")
            def valid_id(v): return isinstance(v,str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}",v) is not None
            for key in ("group_id","parent_id"):
                if key in params and not valid_id(params[key]) and not (params[key] is None and (key=="parent_id" or op=="assign")): return failure("invalid_request","Invalid group ID")
            if "name" in params and (not isinstance(params["name"],str) or not 1<=len(params["name"].strip())<=60 or any(ord(c)<32 or 127<=ord(c)<=159 for c in params["name"])): return failure("invalid_request","Invalid group name")
            for key in ("object_ids","child_group_ids"):
                if key in params:
                    ids=params[key]
                    if not isinstance(ids,list) or len(ids)>256 or not all(valid_id(v) for v in ids) or len(set(ids))!=len(ids) or (op=="assign" and not ids): return failure("invalid_request","Invalid group members")
            try:
                data=await invoke("group_edit",params,"result")
                if not isinstance(data,dict) or set(data)!={"group_id","group_count","updated_count"} or not (data["group_id"] is None or valid_id(data["group_id"])) or not all(type(data[k]) is int and data[k]>=0 for k in ("group_count","updated_count")): return failure("invalid_device_response","Group edit response invalid",outcome="unknown")
                return result({"status":"completed","result":data})
            except RuntimeError as exc:
                code=str(exc)
                known={"invalid_group_request","group_cycle_or_depth","group_not_found","group_render_failed","scripts_disabled","sandbox_busy","device_offline","device_selection_required","selected_device_revoked"}
                return failure("unsupported" if code=="invalid_command" else code if code in known else "group_edit_failed","Group edit failed",outcome="not_applied" if code in known or code=="invalid_command" else "unknown")
            except (TypeError,ValueError,KeyError): return failure("invalid_device_response","Group edit response invalid",outcome="unknown")
        if action == "delete_script":
            if (set(params) != {"script_id", "expected_version"} or not isinstance(params["script_id"], str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["script_id"]) or type(params["expected_version"]) is not int or not 1 <= params["expected_version"] <= 4):
                return failure("invalid_request", "Invalid script deletion")
            try:
                data = await invoke("delete_script", params, "result")
                if not isinstance(data, dict) or type(data.get("deleted")) is not bool or data != {"script_id": params["script_id"], "deleted": True}: raise ValueError()
                return result({"status": "completed", "result": data})
            except RuntimeError as exc:
                code = str(exc)
                return failure("unsupported" if code == "invalid_command" else code if code in {"script_update_rejected", "device_offline", "device_selection_required"} else "device_error", "Script deletion failed", outcome="unknown" if code not in {"invalid_command", "script_update_rejected", "device_offline", "device_selection_required"} else "not_applied")
            except (ValueError, TypeError, KeyError):
                return failure("invalid_device_response", "Invalid deletion result", outcome="unknown")
        if action == "update_source":
            if (set(params) != {"script_id", "expected_version", "code"} or not isinstance(params["script_id"], str) or
                    not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["script_id"]) or type(params["expected_version"]) is not int or
                    params["expected_version"] not in range(1, 5) or not isinstance(params["code"], str) or not params["code"]):
                return failure("invalid_request", "Invalid script update")
            try:
                if len(params["code"].encode("utf-8")) > 8192: raise ValueError()
            except (ValueError, UnicodeError):
                return failure("invalid_request", "Code must not exceed 8192 UTF-8 bytes")
            try:
                data = await invoke("update_script", params, "result")
                if not isinstance(data, dict) or data != {"script_id": params["script_id"], "version": params["expected_version"] + 1}: raise ValueError()
                return result({"status": "completed", "result": data})
            except RuntimeError as exc:
                code = str(exc)
                return failure("unsupported" if code == "invalid_command" else code if code in {"script_update_rejected", "device_offline", "device_selection_required"} else "device_error", "Script update failed", outcome="unknown" if code not in {"invalid_command", "script_update_rejected", "device_offline", "device_selection_required"} else "not_applied")
            except (ValueError, UnicodeError, TypeError, KeyError):
                return failure("invalid_device_response", "Invalid update result", outcome="unknown")
        if action not in ("run", "save_run", "run_saved"):
            return failure("unsupported", "Supported actions: run, save_run, run_saved, update_source, delete_script")
        saved = action in ("save_run", "run_saved")
        scope = None
        if action == "run_saved":
            if not isinstance(params.get("script_id"), str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", params["script_id"]):
                return failure("invalid_request", "Invalid script ID")
            mode = params.get("mode")
            if mode in ("append", "replace") and set(params) == {"script_id", "mode"}:
                pass
            elif mode == "update" and set(params) == {"script_id", "mode", "target_ids"}:
                targets = params["target_ids"]
                if not isinstance(targets, list) or not 1 <= len(targets) <= 16 or not all(isinstance(x, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", x) for x in targets) or len(set(targets)) != len(targets):
                    return failure("invalid_request", "Invalid update targets")
            else:
                return failure("unsupported", "Only append and restricted update are supported; replace requires a baseline")
            codes = [None]
            batch = True
        else:
            scope = params.get("target_ids") if action == "run" else None
            if "target_ids" in params and action == "run":
                if not isinstance(scope, list) or not 0 <= len(scope) <= 4096 or not all(isinstance(x, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", x) for x in scope) or len(set(scope)) != len(scope):
                    return failure("invalid_request", "Invalid scope target IDs")
            batch = "codes" in params
            codes = params.get("codes") if batch else [params.get("code")]
            if "return_ids" in params and (action != "run" or type(params["return_ids"]) is not bool):
                return failure("invalid_request", "return_ids must be boolean for run")
            expected = ({"codes"} if batch else {"code"}) | ({"target_ids"} if scope is not None else set()) | ({"return_ids"} if "return_ids" in params else set())
            if ((action == "save_run" and not batch) or set(params) != expected or not isinstance(codes, list) or
                    not 1 <= len(codes) <= (16 if action == "run" else 4) or not all(isinstance(code, str) and code for code in codes)):
                return failure("invalid_request", "Provide code or 1 to 16 codes (saved scripts max 4)")
            try:
                size = sum(len(code.encode("utf-8")) for code in codes)
                max_code = 65536 if action == "run" else 8192
                if size > max_code:
                    return failure("code_too_large", "Total script code exceeds limit", details={"stage":"request", "current":size, "maximum":max_code, "unit":"bytes"})
            except (UnicodeError, ValueError):
                return failure("invalid_request", "Invalid UTF-8 script code")
        try:
            command = "save_scripts" if action == "save_run" else "run_saved" if action == "run_saved" else "execute_scripts"
            payload = params if action == "run_saved" else {**({"codes": codes} if batch else {"code": codes[0]}), **({"target_ids": scope} if scope is not None else {}), **({"return_ids":params["return_ids"]} if "return_ids" in params else {})}
            tracked = action in ("run", "save_run", "run_saved")
            job_device = None; job_operation = None; job_request = None; fingerprint = None
            if tracked:
                job_device = job_target_id()
                job_operation = operation_id or secrets.token_hex(16)
                job_request = secrets.token_hex(16)
                fingerprint = hashlib.sha256(json.dumps({"command": command, "params": payload}, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()
                try:
                    existing = state.begin_job(job_device, job_operation, job_request, fingerprint)
                except Exception:
                    return failure("job_tracking_unavailable", "Relay could not safely record this operation; no command was sent")
                if existing:
                    if existing["fingerprint"] != fingerprint:
                        return failure("operation_id_conflict", "operation_id was already used for a different request", operation_id=job_operation)
                    if existing["status"] == "completed" and existing["result_json"]:
                        return result({"status": "completed", "result": json.loads(existing["result_json"])})
                    if existing["status"] == "pending":
                        return failure("job_in_progress", "The original request is still pending; do not resend it", outcome="unknown", operation_id=job_operation)
                    if existing["error_json"]:
                        saved_error = json.loads(existing["error_json"])
                        return failure(saved_error.get("code", "job_outcome_unknown"), "Stored operation status", outcome=existing["outcome"], details=saved_error.get("details"), operation_id=job_operation)
                    return failure("job_outcome_unknown", "The previous outcome is unknown; the script was not rerun", outcome="unknown", operation_id=job_operation)
            try:
                value = await invoke(command, payload, "result", target_id=job_device, request_id=job_request)
            except asyncio.CancelledError:
                if job_device and job_operation:
                    with contextlib.suppress(Exception):
                        state.finish_job(job_device, job_operation, "unknown", "unknown",
                                         error_json='{"code":"caller_disconnected_outcome_unknown"}')
                raise
        except (RuntimeError, KeyError, TypeError) as exc:
            code = str(exc) if isinstance(exc, RuntimeError) else "invalid_device_response"
            allowed = {"device_offline", "too_many_requests", "timeout_outcome_unknown", "device_disconnected_outcome_unknown",
                       "device_selection_required", "selected_device_revoked", "scripts_disabled", "sandbox_busy", "sandbox_timeout", "sandbox_terminated", "sandbox_unavailable", "sandbox_failure",
                       "script_error", "invalid_result", "scene_conflict_or_invalid_result", "replace_conflict", "expired", "operation_failed", "cancelled", "request_too_large", "snapshot_too_large", "invalid_scope", "script_upload_unavailable", "invalid_upload", "change_limit", "mesh_count_limit", "vertex_limit", "index_limit", "memory_budget","code_too_large","batch_limit","target_limit"}
            if code == "invalid_command" and (batch or saved or scope is not None): code = "unsupported"
            if code not in allowed and code != "unsupported": code = "device_error"
            unknown = code in {"timeout_outcome_unknown", "device_disconnected_outcome_unknown", "device_error"}
            outcome = "unknown" if unknown else "not_applied"
            details = exc.details if isinstance(exc, DeviceCommandError) else None
            if job_device and job_operation:
                with contextlib.suppress(Exception):
                    state.finish_job(job_device, job_operation, "unknown" if unknown else "failed", outcome,
                                     error_json=json.dumps({"code":code,"details":details}, ensure_ascii=False, separators=(",", ":")))
            return failure(code, "Snapshot exceeds device budget; retry run with params.target_ids containing only needed IDs, or [] for creation-only on supported devices. Check get_capabilities. Do not delete existing objects to bypass this limit." if code == "snapshot_too_large" else {"code_too_large":"Script code exceeds configured byte limit","batch_limit":"Batch exceeds configured script count","target_limit":"Target IDs exceed configured object count"}.get(code,"Script request failed"), outcome=outcome, details=details, operation_id=job_operation)
        if not valid_script_result(value, saved, action == "run_saved" and params.get("mode") == "replace"):
            if job_device and job_operation:
                state.finish_job(job_device, job_operation, "unknown", "unknown", error_json='{"code":"invalid_device_response"}')
            return failure("invalid_device_response", "Invalid script result", outcome="unknown", operation_id=job_operation)
        if saved and (len(value["script_ids"]) != len(codes) or (action == "run_saved" and value["script_ids"] != [params["script_id"]]) or (action == "run_saved" and params["mode"] == "update" and value["created_ids"])):
            if job_device and job_operation:
                state.finish_job(job_device, job_operation, "unknown", "unknown", error_json='{"code":"invalid_device_response"}')
            return failure("invalid_device_response", "Invalid script IDs", outcome="unknown", operation_id=job_operation)
        if batch:
            reports = value.get("output")
            if not valid_batch_result(value,codes):
                if job_device and job_operation:
                    state.finish_job(job_device, job_operation, "unknown", "unknown", error_json='{"code":"invalid_device_response"}')
                return failure("invalid_device_response", "Invalid batch result", outcome="unknown", operation_id=job_operation)
        if not batch and "created_ids_truncated" in value and len(json.dumps([value["output"]],ensure_ascii=False,allow_nan=False,separators=(",",":")).encode("utf-8")) > 8192:
            if job_device and job_operation: state.finish_job(job_device,job_operation,"unknown","unknown",error_json='{"code":"invalid_device_response"}')
            return failure("invalid_device_response","Output exceeds limit",outcome="unknown",operation_id=job_operation)
        public_value = {**value, **({"operation_id":job_operation} if job_operation else {})}
        if job_device and job_operation:
            try:
                state.finish_job(job_device, job_operation, "completed", "applied",
                                 result_json=json.dumps(public_value, ensure_ascii=False, allow_nan=False, separators=(",", ":")))
            except Exception:
                return failure("job_persistence_failed", "The app replied, but the relay could not save the result; query the operation before retrying", outcome="unknown", operation_id=job_operation)
        return result({"status": "completed", "result": public_value})
    if tool == "capture_viewport":
        if action not in ("capture","capture_multi"):
            return failure("unsupported","Supported actions: capture and capture_multi")
        try: views=validate_capture_params(action,params)
        except (ValueError,TypeError): return failure("invalid_request","Use max_dimension 128..2048, named view or views (1..4), and optional target_ids or group_id")
        try:
            session=target_device()
            if params or action=="capture_multi":
                caps=await asyncio.wait_for(invoke("script_capabilities",{},"result",target_id=session[0]),timeout=3)
                if "saved" in views and (not isinstance(caps, dict) or caps.get("scene_detail_version") != 1):
                    return failure("unsupported","This app does not support saved cameras")
                if not observation_supported(caps) or devices.get(session[0],(None,))[0] is not session[1]:
                    return failure("unsupported","This app does not support extended observation; use empty params or update the app")
            images=[]; total=0
            for view in views:
                p={**{k:v for k,v in params.items() if k!="views"},"view":view} if params else {}
                data=await invoke_capture(p,session)
                total+=len(data)
                if total>4194304: return failure("capture_too_large","Combined views exceed 4 MiB; request fewer views or lower resolution")
                if action=="capture_multi": images.append(TextContent(type="text",text="View: "+view))
                images.append(ImageContent(type="image",data=base64.b64encode(data).decode("ascii"),mime_type="image/jpeg"))
            return CallToolResult(content=images)
        except (RuntimeError,ValueError,KeyError,TypeError,asyncio.TimeoutError) as exc:
            code=str(exc) if isinstance(exc,(RuntimeError,ValueError)) else "capture_failed"
            allowed={"device_offline","device_selection_required","selected_device_revoked","too_many_requests","capture_timeout","capture_unavailable","viewport_unavailable","capture_busy","capture_failed","capture_too_large","invalid_chunk","invalid_chunk_order","invalid_image","invalid_dimensions","invalid_capture_result","device_disconnected_outcome_unknown","invalid_command","capture_target_not_found","capture_target_not_visible","capture_camera_not_found","capture_memory_budget"}
            if code=="viewport_unavailable": return failure(code,"Viewport capture requires an active editor display")
            if code=="invalid_command": return failure("unsupported","Connected app does not support viewport capture")
            if code not in allowed: code="capture_failed"
            return failure(code,"Viewport capture failed")
    if tool != "query_scene":
        return failure("unsupported", f"{tool}.{action} is not implemented")
    if action in spatial.ACTIONS:
        try:
            p=spatial.request(action,params,limit)
        except (ValueError,TypeError):
            return failure("invalid_request","Invalid spatial query")
        try:
            data=await invoke("query_spatial",p,"result")
            if not spatial.response(action,p,data): raise ValueError()
            return result({"status":"completed","result":data})
        except RuntimeError as exc:
            code=str(exc)
            return failure("unsupported" if code=="invalid_command" else code if code in ("object_not_found","group_not_found","spatial_work_limit","invalid_spatial_request","spatial_busy","spatial_memory_budget","spatial_unavailable","scene_changed","expired","device_offline","device_selection_required","selected_device_revoked") else "device_error","Spatial query failed")
        except (ValueError,TypeError,KeyError):
            return failure("invalid_device_response","Invalid spatial query response")
    if action in ("origin","pivot"):
        if action=="pivot" and params or action=="origin" and (set(params)!={"object_id"} or not isinstance(params["object_id"],str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}",params["object_id"])): return failure("invalid_request","Invalid origin query")
        try:
            data=await invoke("query_origin",{"action":action,**params},"result")
            if not isinstance(data,dict) or set(data)!=({"object_id","point"} if action=="origin" else {"mode","point"}) or not isinstance(data["point"],list) or len(data["point"])!=3 or not all(type(v) in (int,float) and -3.403e38<=v<=3.403e38 for v in data["point"]): raise ValueError()
            if action=="origin" and data["object_id"]!=params["object_id"] or action=="pivot" and data["mode"] not in ("median","individual","active","custom"): raise ValueError()
            return result({"status":"completed","result":data})
        except RuntimeError as exc:
            code=str(exc)
            return failure("unsupported" if code=="invalid_command" else code if code in ("object_not_found","device_offline","device_selection_required","selected_device_revoked") else "device_error","Origin query failed")
        except (TypeError,ValueError,KeyError): return failure("invalid_device_response","Invalid origin query response")
    if action in ("groups","group_members"):
        if set(params)-({"offset"} if action=="groups" else {"offset","group_id"}): return failure("invalid_request","Unknown group query field")
        offset=params.get("offset",0)
        if type(offset) is not int or not 0<=offset<=2147483647: return failure("invalid_request","Invalid offset")
        if action=="group_members" and (not isinstance(params.get("group_id"),str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}",params["group_id"])): return failure("invalid_request","Missing or invalid group ID")
        try:
            data=await invoke("query_groups",{"action":action,"offset":offset,"limit":limit or 25,**({"group_id":params["group_id"]} if action=="group_members" else {})},"result")
            if not isinstance(data,dict) or set(data)!={"total","items","next_offset"} or type(data["total"]) is not int or data["total"]<0 or not isinstance(data["items"],list) or len(data["items"])>(limit or 25) or (data["next_offset"] is not None and (type(data["next_offset"]) is not int or data["next_offset"]<=offset)): raise ValueError()
            return result({"status":"completed","result":data})
        except RuntimeError as exc:
            code=str(exc)
            return failure("unsupported" if code=="invalid_command" else code if code in ("group_not_found","invalid_group_request","device_offline","device_selection_required","selected_device_revoked") else "device_error","Group query failed")
        except (ValueError,TypeError,KeyError): return failure("invalid_device_response","Invalid group page")
    if action not in ("summary", "list"):
        return failure("unsupported", "Scene action is not implemented")
    if action == "summary" and params:
        return failure("invalid_request", "summary accepts no params")
    if action == "list" and set(params) - {"offset", "primitive", "fields"}:
        return failure("invalid_request", "Supported list params: offset, primitive, fields")
    fields = params.get("fields")
    allowed_fields = {"id", "name", "primitive", "parentId", "visible", "groupId", "meshId", "position", "rotation", "scale", "material","vertexCount","indexCount"}
    if "fields" in params and (not isinstance(fields, list) or not 1 <= len(fields) <= len(allowed_fields) or not all(isinstance(x, str) and x in allowed_fields for x in fields) or len(set(fields)) != len(fields)):
        return failure("invalid_request", "fields must be a nonempty unique list of known object fields")
    def project(objects):
        return objects if fields is None else [{k: obj[k] for k in fields if k in obj} for obj in objects]
    offset = params.get("offset", 0)
    primitive = params.get("primitive")
    if type(offset) is not int or not 0 <= offset <= 2147483647 or (primitive is not None and primitive not in ("CUBE", "SPHERE", "MESH")):
        return failure("invalid_request", "Invalid offset or primitive")
    try:
        try:
            data = await invoke("query_scene", {"action": action, "offset": offset, "limit": limit or 25, "primitive": primitive}, "result")
        except RuntimeError as exc:
            if str(exc) != "invalid_command": raise
        else:
            if not isinstance(data, dict) or type(data.get("object_count" if action == "summary" else "total")) is not int:
                return failure("invalid_device_response", "Invalid scene query response")
            if action == "list" and (not isinstance(data.get("objects"), list) or not all(isinstance(x, dict) for x in data["objects"]) or (data.get("next_offset") is not None and (type(data["next_offset"]) is not int or data["next_offset"] <= offset))):
                return failure("invalid_device_response", "Invalid scene page")
            if action == "list": data = {**data, "objects": project(data["objects"])}
            return result({"status": "completed", "result": data, "warnings": ["Scene revision and stable cursors are not implemented."]})
        scene = await invoke("get_scene", {})
    except (KeyError, TypeError):
        return failure("invalid_device_response", "Invalid scene response")
    except RuntimeError as exc:
        code = str(exc)
        if code not in {"device_offline", "device_selection_required", "selected_device_revoked", "too_many_requests", "timeout_outcome_unknown", "device_disconnected_outcome_unknown","scene_response_too_large"}:
            code = "device_error"
        unknown = code in {"timeout_outcome_unknown", "device_disconnected_outcome_unknown"}
        return failure(code, "Use query_scene summary/list with fields and pagination" if code=="scene_response_too_large" else "Scene request failed", retryable=not unknown, outcome="unknown" if unknown else "not_applied")
    if not isinstance(scene, dict) or not isinstance(scene.get("objects"), list) or not all(isinstance(obj, dict) for obj in scene["objects"]):
        return failure("invalid_device_response", "Invalid scene")
    objects = scene["objects"]
    limitations = ["Uses the full legacy response; large scenes may exceed 32 KiB.", "Android revision and stable cursors are not implemented."]
    if action == "summary":
        return result({"status": "completed", "result": {"scene_version": scene.get("version"), "object_count": len(objects),
                       "scene_revision": None}, "warnings": limitations})
    filtered = [obj for obj in objects if primitive is None or obj.get("primitive") == primitive]
    page = filtered[offset:offset + (limit or 25)]
    next_offset = offset + len(page) if offset + len(page) < len(filtered) else None
    return result({"status": "completed", "result": {"scene_version": scene.get("version"), "total": len(filtered),
                   "objects": project(page), "next_offset": next_offset, "scene_revision": None}, "warnings": limitations})


@mcp.tool()
async def get_capabilities(request: dict | None = None) -> CallToolResult:
    """Get current relay and selected Android capabilities, including script limits and snapshot scope. Actions summary, domain, function; list_devices: request={action:list_devices}; select_device: request={action:select_device,params:{device_id:ID}}. Selection requires an online app. Consult before assuming support."""
    return await generic_tool("get_capabilities", request)

@mcp.tool()
async def execute_scripts(request: dict | None = None) -> CallToolResult:
    """Run JavaScript on the selected enabled Android device. request={action:run, params:{code, target_ids?}} or codes (up to device limit). Optional return_ids=true returns bounded ID previews and full counts on supported apps. Omit target_ids for whole scene; provide only needed existing IDs for scoped read/edit; [] for creation-only if capability supports it. Use action group_edit with params.action=create/rename/move/assign/dissolve or transform_edit with params.action=reset_origin/set_pivot/transform on supported apps. Use move_vertex for a single vertex. On supported devices use mesh_edit for face, edge, material, UV and texture operations, and studio_edit for lighting and the saved camera. Large scenes are not inherently invalid. Use model.output for concise results. Check get_capabilities for limits."""
    return await generic_tool("execute_scripts", request)

@mcp.tool()
async def query_scene(request: dict | None = None) -> CallToolResult:
    """Start with summary; list only necessary pages and fields. request={action:list, params:{offset, primitive?, fields?:[id,name,...]}, limit:1..50}. Full metadata only when necessary. The device paginates when supported. Supported apps: groups and group_members (params.group_id), paged by offset and limit; origin (params.object_id), pivot, vertex (params.object_id and vertex_index), mesh_detail (object_id and optional paired offset and limit), and studio (lighting and saved camera)."""
    return await generic_tool("query_scene", request)

@mcp.tool()
async def query_scripts(request: dict | None = None) -> CallToolResult:
    """List or retrieve saved JavaScript source versions and bounded execution history from the selected Android device."""
    return await generic_tool("query_scripts", request)

@mcp.tool()
async def capture_viewport(request: dict | None = None) -> CallToolResult:
    """Capture current viewport with empty params, or supported offscreen observation: action capture, params {max_dimension:128..2048, view:current/front/back/left/right/top/bottom/iso, target_ids?:[IDs], group_id?:ID}; action capture_multi uses views (1..4). Check get_capabilities; does not move user camera."""
    return await generic_tool("capture_viewport", request)

@mcp.tool()
async def render(request: dict | None = None) -> CallToolResult:
    """Render interface, default action start. Currently unsupported."""
    return await generic_tool("render", request)

@mcp.tool()
async def import_asset(request: dict | None = None) -> CallToolResult:
    """Asset import interface, default action import. Currently unsupported."""
    return await generic_tool("import_asset", request)

@mcp.tool()
async def export_asset(request: dict | None = None) -> CallToolResult:
    """Asset export interface, default action export. Currently unsupported."""
    return await generic_tool("export_asset", request)

@mcp.tool()
async def manage_history(request: dict | None = None) -> CallToolResult:
    """History interface, default action undo. Currently unsupported."""
    return await generic_tool("manage_history", request)

@mcp.tool()
async def manage_job(request: dict | None = None) -> CallToolResult:
    """Get a device-scoped execute_scripts operation record by operation_id and device_id; never re-runs a request."""
    return await generic_tool("manage_job", request)

@mcp.tool()
async def get_diagnostics(request: dict | None = None) -> CallToolResult:
    """Return relay state and one-shot Android memory, scene-count, recent script timing and error metrics; unavailable FPS and isolated heap remain unknown."""
    return await generic_tool("get_diagnostics", request)

async def pair(request: Request):
    now = time.monotonic()
    while attempts and now - attempts[0] > 60: attempts.popleft()
    if len(attempts) >= 10:
        return JSONResponse({"error": "rate_limited"}, status_code=429, headers={"Cache-Control": "no-store"})
    attempts.append(now)
    try:
        raw = bytearray()
        async for chunk in request.stream():
            raw.extend(chunk)
            if len(raw) > 1024: return JSONResponse({"error":"invalid_request"}, status_code=413)
        data = json.loads(raw)
        if not isinstance(data, dict) or set(data) != {"code"}: raise ValueError()
        token = state.pair(data["code"])
    except (ValueError, UnicodeError, TypeError):
        token = None
    if token is None:
        return JSONResponse({"error":"pairing_failed"}, status_code=401, headers={"Cache-Control":"no-store"})
    return JSONResponse({"token":token}, headers={"Cache-Control":"no-store"})

async def socket_endpoint(ws: WebSocket):
    auth = ws.headers.get("authorization", "")
    token = auth[7:] if auth.startswith("Bearer ") else ""
    device_id = state.resolve(token)
    if ws.headers.get("origin") or device_id is None:
        await ws.close(code=1008); return
    if device_id in devices:
        # A stale socket can survive a network handover. A 403 would disable retries.
        if "websocket.http.response" in ws.scope.get("extensions", {}) and hasattr(ws, "send_denial_response"):
            await ws.send_denial_response(JSONResponse({"error":"device_already_connected"},status_code=409))
        else:
            await ws.accept()
            await ws.close(code=1013)
        return
    devices[device_id] = (ws, token)
    async def watch_revocation():
        while True:
            await asyncio.sleep(3)
            if state.resolve(token) != device_id:
                await ws.close(code=1008); return
    watcher = None
    try:
        await ws.accept()
        watcher = asyncio.create_task(watch_revocation())
        while True:
            raw = await ws.receive_text()
            if len(raw.encode()) > 32768:
                await ws.close(code=1009); break
            try:
                reply = json.loads(raw)
                if not isinstance(reply, dict) or not isinstance(reply.get("id"), str): continue
                item = pending.get(reply["id"])
                if not item or item[0] != device_id or item[1] is not ws or item[2].done(): continue
                capture = captures.get(reply["id"])
                if capture is not None:
                    try:
                        if reply.get("kind") == "capture_chunk":
                            capture.append(reply)
                        elif reply.get("ok") is False:
                            code = reply.get("error", "capture_failed")
                            if isinstance(code,dict): code=code.get("code")
                            item[2].set_exception(RuntimeError(code if isinstance(code, str) else "capture_failed"))
                        elif reply.get("ok") is True:
                            item[2].set_result(capture.finish(reply))
                        else:
                            raise ValueError("invalid_capture_result")
                    except ValueError as exc:
                        item[2].set_exception(RuntimeError(str(exc)))
                elif isinstance(reply.get("ok"), bool):
                    item[2].set_result(reply)
            except (ValueError, TypeError): continue
    except WebSocketDisconnect:
        pass
    finally:
        if watcher:
            watcher.cancel()
            with contextlib.suppress(asyncio.CancelledError): await watcher
        if devices.get(device_id, (None,))[0] is ws:
            devices.pop(device_id, None)
        for target_id, socket, future in list(pending.values()):
            if target_id == device_id and socket is ws and not future.done():
                future.set_exception(RuntimeError("device_disconnected_outcome_unknown"))

mcp_app = mcp.streamable_http_app(stateless_http=True, json_response=True, max_request_body_size=524288)
@contextlib.asynccontextmanager
async def lifespan(app):
    async with mcp.session_manager.run():
        yield

app = Starlette(routes=[Route("/pair", pair, methods=["POST"]), WebSocketRoute("/ws", socket_endpoint), Mount("/", app=mcp_app)], lifespan=lifespan)

class LocalOnlyAuth:
    def __init__(self, inner): self.inner = inner
    async def __call__(self, scope, receive, send):
        if scope["type"] not in ("http", "websocket"):
            await self.inner(scope, receive, send); return
        # The proxy must expose only /pair and /ws; loopback does not identify callers behind it.
        if not scope.get("client") or scope["client"][0] not in ("127.0.0.1", "::1") or scope["server"][0] not in ("127.0.0.1", "::1"):
            if scope["type"] == "websocket": await send({"type": "websocket.close", "code": 1008})
            else:
                await send({"type": "http.response.start", "status": 403, "headers": []}); await send({"type": "http.response.body", "body": b"forbidden"})
            return
        # Only MCP needs the separate tunnel credential; pair and ws authenticate themselves.
        path = scope.get("path", "")
        if scope["type"] == "http" and path not in ("/pair",):
            auth = dict(scope["headers"]).get(b"x-blender-relay-auth", b"")
            if not hmac.compare_digest(auth, CLIENT_TOKEN.encode()):
                await send({"type": "http.response.start", "status": 401, "headers": []}); await send({"type": "http.response.body", "body": b"unauthorized"})
                return
        await self.inner(scope, receive, send)

app = LocalOnlyAuth(app)

if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="127.0.0.1", port=18777, workers=1, access_log=False, proxy_headers=False, ws_max_size=32768)

"""Bounded, read-only spatial query request/response validation."""
import math
import re

ACTIONS = ("bounds", "group_bounds", "distance", "mesh_stats", "spatial_search")
FIELDS = {"bounds": {"object_id"}, "group_bounds": {"group_id"}, "distance": {"object_a", "object_b"}, "mesh_stats": {"object_id"}, "spatial_search": {"min", "max", "mode", "visible_only", "offset"}}

def ident(v):
    return isinstance(v, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", v) is not None

def number(v, bound=1e300):
    return type(v) in (int, float) and -bound <= v <= bound

def point(v, bound=1e300):
    return isinstance(v, list) and len(v) == 3 and all(number(x, bound) for x in v)

def integer(v, low=0, high=2147483647):
    return type(v) is int and low <= v <= high

def request(action, params, limit):
    if action not in ACTIONS or set(params) - FIELDS[action]:
        raise ValueError("invalid_spatial_request")
    if action != "spatial_search":
        if set(params) != FIELDS[action] or not all(ident(v) for v in params.values()):
            raise ValueError("invalid_spatial_request")
        return {"action": action, **params}
    lo, hi = params.get("min"), params.get("max")
    mode, visible, offset = params.get("mode", "intersects"), params.get("visible_only", True), params.get("offset", 0)
    if not point(lo, 1e38) or not point(hi, 1e38) or any(a > b for a,b in zip(lo,hi)) or mode not in ("intersects","contained") or type(visible) is not bool or not integer(offset):
        raise ValueError("invalid_spatial_request")
    return dict(action=action,min=lo,max=hi,mode=mode,visible_only=visible,offset=offset,limit=limit or 25)

def box(b):
    return isinstance(b,dict) and set(b)=={"min","max","size"} and all(point(b[k]) for k in b) and all(a<=c and math.isclose(c-a,s,rel_tol=1e-9,abs_tol=1e-9) for a,c,s in zip(b["min"],b["max"],b["size"]))

def response(action,p,d):
    if not isinstance(d,dict): return False
    if action=="bounds":
        return set(d)=={"object_id","local","world"} and d["object_id"]==p["object_id"] and box(d["local"]) and box(d["world"])
    if action=="group_bounds":
        return set(d)=={"group_id","object_count","world"} and d["group_id"]==p["group_id"] and integer(d["object_count"]) and (d["world"] is None if d["object_count"]==0 else box(d["world"]))
    if action=="distance":
        return set(d)=={"object_a","object_b","origin_distance","bounds_distance","bounds_intersect","mesh_intersection_verified"} and all(d[k]==p[k] for k in ("object_a","object_b")) and all(number(d[k]) and d[k]>=0 for k in ("origin_distance","bounds_distance")) and type(d["bounds_intersect"]) is bool and d["bounds_intersect"]==(d["bounds_distance"]==0) and d["mesh_intersection_verified"] is False
    if action=="mesh_stats":
        return set(d)=={"object_id","vertices","triangles","surface_area","signed_volume_estimate","watertight_verified"} and d["object_id"]==p["object_id"] and integer(d["vertices"],1,1000000) and integer(d["triangles"],1,1000000) and number(d["surface_area"]) and d["surface_area"]>=0 and number(d["signed_volume_estimate"]) and d["watertight_verified"] is False
    if action=="spatial_search":
        if set(d)!={"items","scanned","candidate_count","next_offset"} or not integer(d["candidate_count"]) or not integer(d["scanned"],0,p["limit"]) or not isinstance(d["items"],list) or len(d["items"])>d["scanned"]: return False
        expected=min(p["limit"],max(0,d["candidate_count"]-p["offset"]))
        nxt=p["offset"]+expected
        return d["scanned"]==expected and d["next_offset"]==(nxt if nxt<d["candidate_count"] else None) and all(isinstance(i,dict) and set(i)=={"id","world"} and ident(i["id"]) and box(i["world"]) for i in d["items"])
    return False

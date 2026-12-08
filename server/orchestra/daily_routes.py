"""Routes requested by the device. The private agenda remains on that device."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from math import ceil
from typing import Literal
from urllib.parse import urlencode

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, ConfigDict, Field

from . import accounts, traffic
from .api import Actor, Database

router = APIRouter(prefix="/v1/daily", tags=["Daily routes"])
Mode = Literal["walking", "bicycling", "transit", "driving"]


class RouteQuery(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    origin: str = Field(min_length=1, max_length=120)
    destination: str = Field(min_length=1, max_length=120)
    city: str = Field(default="", max_length=48)
    transit_city_code: str | None = Field(default=None, pattern=r"^\d{3,6}$")
    modes: list[Mode] = Field(min_length=1, max_length=4)


def parse_path(payload, mode):
    transit = mode == "transit"
    candidates = []
    for path in (payload.get("route") or {}).get("transits" if transit else "paths", []):
        cost = path.get("cost") if isinstance(path.get("cost"), dict) else {}
        try:
            seconds = int(cost.get("duration") or path["duration"])
            meters = int(path["distance"])
        except (KeyError, ValueError, TypeError):
            continue
        if seconds > 0 and meters > 0:
            candidates.append((seconds, meters, cost))
    if not candidates:
        raise traffic.TrafficUnavailable("高德未返回该方式的有效时长和距离。")
    seconds, meters, cost = min(candidates, key=lambda row: row[:2])
    try:
        fare = float(cost["transit_fee"]) if transit else None
        fare = fare if fare is not None and 0 <= fare <= 10_000 else None
    except (KeyError, ValueError, TypeError):
        fare = None
    return ceil(seconds / 60), meters, fare


@router.post("/routes")
def daily_routes(body: RouteQuery, db: Database, actor: Actor):
    key = traffic.amap_key()
    if not key:
        raise HTTPException(503, "高德路线未连接。请由服务管理员配置地图凭据，或在地图应用中手动核对。")
    accounts.use_quota(db, actor.id, "daily-route", 12, 600)
    try:
        origin = traffic.coordinates(body.origin, body.city, key)
        destination = traffic.coordinates(body.destination, body.city, key)
    except (ValueError, OSError, TypeError) as error:
        message = str(error) if isinstance(error, traffic.TrafficUnavailable) else "高德地点匹配暂不可用。"
        raise HTTPException(422, message) from error

    def fetch(mode):
        try:
            params = {"origin": origin, "destination": destination, "show_fields": "cost"}
            if mode == "transit":
                if not body.transit_city_code:
                    raise traffic.TrafficUnavailable("请提供同城公交城市代码。")
                params.update(city1=body.transit_city_code, city2=body.transit_city_code)
            path = "transit/integrated" if mode == "transit" else mode
            data = traffic.request_amap("/v5/direction/" + path, params, key)
            minutes, meters, fare = parse_path(data, mode)
            route_mode = {"walking": "walk", "bicycling": "ride", "transit": "bus", "driving": "car"}[mode]
            navigation = "https://uri.amap.com/navigation?" + urlencode({
                "from": f"{origin},{body.origin}", "to": f"{destination},{body.destination}", "mode": route_mode, "src": "yilian-orchestra",
            })
            return {"mode": mode, "status": "available", "minutes": minutes, "distance_meters": meters,
                    "provider": "高德地图", "source": traffic.AMAP_DRIVING_SOURCE, "fetched_at": datetime.now(timezone.utc).isoformat(),
                    "navigation": navigation, "fare_cny": fare}
        except (ValueError, OSError, TypeError) as error:
            reason = str(error) if isinstance(error, traffic.TrafficUnavailable) else "交通服务暂不可用，可以稍后重新查询。"
            return {"mode": mode, "status": "unavailable", "reason": reason}

    with ThreadPoolExecutor(max_workers=4) as pool:
        return {"routes": list(pool.map(fetch, dict.fromkeys(body.modes)))}

"""Read-only traffic adapters. A navigation link and a traffic observation are different."""
from datetime import datetime, timedelta, timezone
from json import load
from math import ceil
from os import environ
from pathlib import Path
import re
from urllib.parse import urlencode
from urllib.request import urlopen
from xml.etree import ElementTree

AMAP = "https://restapi.amap.com"
AMAP_DRIVING_SOURCE = "https://lbs.amap.com/api/webservice/guide/api/newroute"
AMAP_CONNECTION_DETAIL = "高德驾车路线未连接。请由服务管理员配置 FABRIC_AMAP_KEY 或 FABRIC_AMAP_KEY_FILE。"
HK_NEWS = "https://www.td.gov.hk/sc/special_news/trafficnews.xml"
HK_SOURCE = "https://data.gov.hk/en-data/dataset/hk-td-tis_19-special-traffic-news-v2/resource/061016bc-3d38-4ca3-b0fb-9bbbc7273783"


class TrafficUnavailable(ValueError):
    pass


def amap_key():
    key = environ.get("FABRIC_AMAP_KEY")
    filename = environ.get("FABRIC_AMAP_KEY_FILE")
    if filename:
        try:
            return Path(filename).read_text(encoding="utf8").strip() or None
        except OSError:
            return None
    return key or None


def request_amap(path, params, key):
    with urlopen(AMAP + path + "?" + urlencode({"key": key, **params}), timeout=5) as response:
        data = load(response)
    if str(data.get("status")) != "1":
        raise TrafficUnavailable("高德暂未返回有效路况。请核对地点或交通服务配置。")
    return data


def coordinates(place, city, key):
    # AMap accepts longitude followed by latitude. Street names are geocoded
    # before being sent to the driving endpoint.
    found = re.fullmatch(r"\s*(-?\d{1,3}(?:\.\d+)?),\s*(-?\d{1,2}(?:\.\d+)?)\s*", place)
    if found:
        lng, lat = float(found[1]), float(found[2])
        if not -180 <= lng <= 180 or not -90 <= lat <= 90:
            raise TrafficUnavailable("坐标需按经度、纬度填写。")
        return f"{lng:.6f},{lat:.6f}"
    data = request_amap("/v3/geocode/geo", {"address": place, **({"city": city} if city else {})}, key)
    locations = list(dict.fromkeys(row.get("location") for row in data.get("geocodes", []) if row.get("location")))
    if len(locations) != 1:
        raise TrafficUnavailable(f"「{place}」缺少唯一的地图位置。请补充城市和详细地址。")
    return locations[0]


def parse_amap_route(payload, fetched_at):
    options = []
    for path in payload.get("route", {}).get("paths", []):
        try:
            seconds = int(path["cost"]["duration"])
            distance = int(path["distance"])
        except (KeyError, ValueError, TypeError):
            continue
        if seconds > 0 and distance > 0:
            options.append((seconds, distance, path))
    if not options:
        raise TrafficUnavailable("交通服务没有给出可用的驾车路线。")
    seconds, distance, selected = min(options, key=lambda row: row[:2])
    slow, coverage = 0, 0
    road_delays = {}
    for step in selected.get("steps", []):
        for segment in step.get("tmcs", []):
            status = segment.get("tmc_status")
            try:
                meters = int(segment.get("tmc_distance"))
            except (ValueError, TypeError):
                continue
            if meters <= 0 or status not in {"畅通", "缓行", "拥堵", "严重拥堵"}:
                continue
            coverage += meters
            if status != "畅通":
                slow += meters
                name = step.get("road_name")
                if isinstance(name, str) and name:
                    road_delays[name] = road_delays.get(name, 0) + meters
    return {"minutes": ceil(seconds / 60), "distance_meters": distance, "slow_meters": slow,
            "coverage_meters": coverage, "roads": sorted(road_delays, key=road_delays.get, reverse=True)[:3],
            "fetched_at": fetched_at.isoformat(), "provider": "高德地图"}


def driving(origin, destination, city=""):
    key = amap_key()
    if not key:
        raise TrafficUnavailable(AMAP_CONNECTION_DETAIL + " 也可以直接在地图中查询路线。")
    start = coordinates(origin, city, key)
    end = coordinates(destination, city, key)
    data = request_amap("/v5/direction/driving", {
        "origin": start, "destination": end, "show_fields": "cost,tmcs", "strategy": "32",
    }, key)
    route = parse_amap_route(data, datetime.now(timezone.utc))
    route["source"] = AMAP_DRIVING_SOURCE
    route["navigation"] = "https://uri.amap.com/navigation?" + urlencode({
        "from": f"{start},{origin}", "to": f"{end},{destination}", "mode": "car", "src": "yilian-orchestra",
    })
    return route


def parse_hk_news(raw, area=""):
    root = ElementTree.fromstring(raw)
    rows = []
    for entry in root.findall("message"):
        read = lambda key: (entry.findtext(key) or "").strip()
        location = read("LOCATION_CN") or read("DISTRICT_CN")
        title = read("INCIDENT_DETAIL_CN") or read("INCIDENT_HEADING_CN")
        announced = read("ANNOUNCEMENT_DATE")
        if not (location and title and announced):
            continue
        area_text = " ".join((location, read("DISTRICT_CN"), read("DIRECTION_CN"), title))
        if area and area not in area_text:
            continue
        closed = read("INCIDENT_STATUS_EN").upper() == "CLOSED"
        rows.append({"location": location, "title": title, "time": announced,
                     "direction": read("DIRECTION_CN"), "status": "已完结" if closed else read("INCIDENT_STATUS_CN") or "状态未公布",
                     "closed": closed})
    rows.sort(key=lambda item: item["time"], reverse=True)
    rows.sort(key=lambda item: item["closed"])
    return rows


def hk_news(area=""):
    with urlopen(HK_NEWS, timeout=8) as response:
        raw = response.read(512_000)
    return {"provider": "香港运输署", "source": HK_SOURCE, "rows": parse_hk_news(raw, area)[:4],
            "fetched_at": datetime.now(timezone(timedelta(hours=8))).isoformat()}


_TRAFFIC_WORDS = re.compile(r"实时交通|路况|交通通告|拥堵情况|堵不堵|堵车吗|拥堵吗")
_DRIVING_TIME = re.compile(r"(?:开车|驾车).*(?:多久|多长时间|多少分钟)")
_ROUTE_PREFIX = re.compile(r"^(?:(?:请|帮我|查一下|查查|查|看看|现在|目前|开车|驾车)\s*)+")
_ROUTE_END = re.compile(
    r"(?:的?(?:实时交通|实时路况|路况|拥堵情况)|(?:现在|目前)?(?:堵不堵|堵车吗|拥堵吗)|"
    r"(?:现在|目前)?(?:开车|驾车)?\s*(?:大概|预计)?\s*(?:需要|要)?\s*(?:多久|多长时间|多少分钟))\s*$"
)
_DIRECTIONS = re.compile(r"(?:从\s*)?([^，。；\n]{1,70}?)\s*(?:到|去|前往)\s*([^，。；\n]{1,76})")
_HK_ROADS = ("龙翔道", "红隧", "红磡海底隧道", "东隧", "西隧", "东区走廊", "屯门公路", "沙田", "九龙",
             "将军澳", "港岛", "尖沙咀", "观塘", "香港")


def traffic_intent(text):
    return bool(_TRAFFIC_WORDS.search(text) or _DRIVING_TIME.search(text))


def traffic_slots(text, data):
    result = dict(data)
    city = re.search(r"城市[：:\s]+([^，。；\n]+)", text)
    clause = re.split(r"[，。；\n]", text, 1)[0].strip(" ？?")
    clause = _ROUTE_PREFIX.sub("", clause)
    route_text = _ROUTE_END.sub("", clause).strip()
    route = _DIRECTIONS.fullmatch(route_text) if clause.startswith("从") or route_text != clause else None
    if route:
        result["origin"] = route[1].strip()
        result["destination"] = route[2].strip()
    else:
        origin = re.search(r"起点[：:\s]+([^，。；\n]+)", text)
        destination = re.search(r"终点[：:\s]+([^，。；\n]+)", text)
        if origin:
            result["origin"] = origin[1].strip()
        if destination:
            result["destination"] = destination[1].strip()
        if result.get("asked") in {"origin", "destination"} and not (origin or destination or city):
            clean = text.strip(" ，。？?")
            if clean and not re.search(r"刷新|再查", clean) and not traffic_intent(clean):
                result[result["asked"]] = clean
    if city:
        result["city"] = city[1].strip()
    if result.get("origin") and result.get("destination"):
        result.pop("asked", None)
    if not result.get("origin") and not result.get("destination"):
        if any(word in text for word in _HK_ROADS):
            result["region"] = "hk"
            region = next((road for road in _HK_ROADS if road in text and road != "香港"), "")
            result["area"] = region
    return result

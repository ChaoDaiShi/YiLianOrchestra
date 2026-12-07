"""Built-in capabilities for shared workflows."""
from datetime import datetime, timedelta
from json import loads
from re import fullmatch
from uuid import NAMESPACE_URL, uuid5

from .. import traffic
from ..assistant import submitted_offers

def offer_context(intent):
    try:
        parsed = loads(intent)
    except ValueError:
        offers = [{"name": name, "price_minor": price} for name, price, _ in submitted_offers(intent)]
        if not offers:
            raise ValueError("请填写要比较的候选名称和到手价")
        return {"intent": intent, "offers": offers}
    if not isinstance(parsed, dict) or not isinstance(parsed.get("offers", []), list):
        raise ValueError("消费候选请提供名称与金额清单")
    return {"intent": parsed.get("title", "消费比较"), "offers": parsed.get("offers", [])}


def route_location(place):
    # Fabric coordinates historically use latitude first. AMap takes longitude first.
    coordinate = fullmatch(r"\s*(-?\d+(?:\.\d+)?),\s*(-?\d+(?:\.\d+)?)\s*", place)
    if not coordinate:
        return place.strip()
    latitude, longitude = map(float, coordinate.groups())
    if not (-90 <= latitude <= 90 and -180 <= longitude <= 180):
        raise traffic.TrafficUnavailable("路线坐标需按纬度、经度填写。")
    return f"{longitude:.6f},{latitude:.6f}"


def driving_route(args):
    try:
        result = traffic.driving(route_location(args["origin"]), route_location(args["destination"]))
    except traffic.TrafficUnavailable as error:
        return {"status": "unavailable", "reason": str(error)}
    except (OSError, ValueError):
        return {"status": "unavailable", "reason": "高德地图暂未返回可用的驾车路线。"}
    return {
        "status": "available", "mode": "driving", "provider": result["provider"], "source": result["source"],
        "fetched_at": result["fetched_at"], "distance_meters": result["distance_meters"],
        "distance_km": result["distance_meters"] / 1000, "duration_min": result["minutes"],
        "basis": "高德驾车路径规划，时长为查询时估算", "navigation": result["navigation"],
    }


def receipt(run, prefix, value):
    return str(uuid5(NAMESPACE_URL, run["run_id"] + prefix + str(value)))


def normalize_offers(args, _run, _now):
    candidates = []
    for item in args["context"]["offers"]:
        name, amount = item["name"], item["price_minor"]
        if not isinstance(name, str) or not name.strip() or type(amount) is not int or amount < 0:
            raise ValueError("请提供真实候选名称及以分填写的非负到手价。")
        candidates.append({"name": name.strip(), "price_minor": amount})
    if not candidates:
        raise ValueError("请提供至少一项真实候选及到手价。")
    return {"offers": candidates}


def departure_time(args, _run, now):
    journey, buffer = args["journey_min"], args["buffer_min"]
    if journey <= 0 or buffer < 0:
        raise ValueError("路程用时需大于零，缓冲时间不能为负")
    arrival = datetime.fromisoformat(args["arrival_at"])
    departure = arrival - timedelta(minutes=journey + buffer)
    if departure <= now:
        raise ValueError("按当前条件计算的出发时间已过，请更新到达时间或用时")
    return {"depart_at": departure.isoformat()}


def compare_offers(args, _run, _now):
    if args["budget_minor"] < 0:
        raise ValueError("预算不能为负数")
    offers = args["inputs"].get("offers", {}).get("offers", [])
    ranked = sorted(offers, key=lambda offer: (offer["price_minor"], offer["name"]))
    return {"ranking": [dict(item, currency=args["currency"], within_budget=item["price_minor"] <= args["budget_minor"]) for item in ranked]}


def collaboration_candidate(args, run, _now):
    start = datetime.fromisoformat(args["window_start"])
    if not 0 < args["duration_min"] <= 1440:
        raise ValueError("活动时长须在 1 到 1440 分钟内")
    return {"candidate_ref": receipt(run, "candidate", start.isoformat()),
            "proposed_start": start.isoformat(), "proposed_end": (start + timedelta(minutes=args["duration_min"])).isoformat()}


def record_report(args, run, _now):
    report = next((signal for signal in run["signals"] if signal["kind"] == "activity.completed"
                   and signal["signal_id"] == args["report_ref"]), None)
    if report is None:
        raise ValueError("缺少已登记的人工履约报告。")
    return {"evidence_ref": report["signal_id"], "kind": "USER_REPORTED"}


def itinerary(args, _run, _now):
    if args["budget_minor"] < 0:
        raise ValueError("预算不能为负数")
    route = args["route"]
    state = "待补路线" if route.get("status") == "unavailable" else "行程草案"
    return {"itinerary": {"route": route, "budget_minor": args["budget_minor"], "state": state}}


ADAPTERS = {
    "cloud.goal.prepare@1": lambda args, run, now: {"context": offer_context(args["intent"])},
    "cloud.offer.normalize@1": normalize_offers,
    "cloud.travel.driving_route@1": lambda args, run, now: {"route": driving_route(args)},
    "cloud.mobility.departure_time@1": departure_time,
    "cloud.offer.compare@1": compare_offers,
    "cloud.collaboration.candidates@1": collaboration_candidate,
    "cloud.shared.confirm@1": lambda args, run, now: {
        "receipt_ref": receipt(run, "confirmed", args["candidate_ref"]), "kind": "INTERNAL_CONFIRMATION",
    },
    "cloud.receipt.record@1": record_report,
    "cloud.summary.record@1": lambda args, run, now: {"summary": args["note"]},
    "cloud.travel.itinerary@1": itinerary,
}


def supports(capability):
    return capability in ADAPTERS


def invoke(capability, args, run, now):
    adapter = ADAPTERS.get(capability)
    if adapter is None:
        raise ValueError("该能力没有当前版本的云端适配器")
    return adapter(args, run, now)

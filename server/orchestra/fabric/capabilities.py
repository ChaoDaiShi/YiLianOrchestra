"""Built-in capabilities use explicit input and label local estimates."""
from datetime import datetime, timedelta
from json import loads
from math import asin, cos, radians, sin, sqrt
from uuid import NAMESPACE_URL, uuid5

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


def coordinates(reference):
    lat, lon = map(float, reference.split(","))
    if not (-90 <= lat <= 90 and -180 <= lon <= 180):
        raise ValueError("地点使用有效的经纬度坐标")
    return radians(lat), radians(lon)


def route(args, now):
    a, b = coordinates(args["origin"])
    c, d = coordinates(args["destination"])
    delta = sin((c - a) / 2) ** 2 + cos(a) * cos(c) * sin((d - b) / 2) ** 2
    km = 12742 * asin(min(1, sqrt(delta)))
    estimate = max(1, round(km / 25 * 60))
    return {
        "feasible": True,
        "depart_at": (now + timedelta(minutes=1)).isoformat(),
        "route": {"distance_km": round(km, 2), "duration_min": estimate,
                  "basis": "坐标直线估算，按 25 km/h 换算"},
    }


def receipt(run, prefix, value):
    return str(uuid5(NAMESPACE_URL, run["run_id"] + prefix + str(value)))


def invoke(capability, args, run, now):
    if capability == "cloud.goal.prepare@1":
        return {"context": offer_context(args["intent"])}
    if capability == "cloud.offer.normalize@1":
        candidates = [
            {"name": str(item["name"]), "price_minor": int(item["price_minor"])}
            for item in args["context"]["offers"]
        ]
        if any(item["price_minor"] < 0 for item in candidates):
            raise ValueError("候选金额不能为负数")
        return {"offers": candidates}
    if capability == "cloud.travel.estimate@1":
        return route(args, now)
    if capability == "cloud.mobility.departure_time@1":
        journey, buffer = args["journey_min"], args["buffer_min"]
        if journey <= 0 or buffer < 0:
            raise ValueError("路程用时需大于零，缓冲时间不能为负")
        arrival = datetime.fromisoformat(args["arrival_at"])
        departure = arrival - timedelta(minutes=journey + buffer)
        if departure <= now:
            raise ValueError("按当前条件计算的出发时间已过，请更新到达时间或用时")
        return {"depart_at": departure.isoformat()}
    if capability == "cloud.offer.compare@1":
        offers = args["inputs"].get("offers", {}).get("offers", [])
        ranked = sorted(offers, key=lambda offer: (offer["price_minor"], offer["name"]))
        return {"ranking": [dict(item, currency=args["currency"], within_budget=item["price_minor"] <= args["budget_minor"]) for item in ranked]}
    if capability == "cloud.collaboration.candidates@1":
        start = datetime.fromisoformat(args["window_start"])
        if not 0 < args["duration_min"] <= 1440:
            raise ValueError("活动时长须在 1 到 1440 分钟内")
        return {"candidate_ref": receipt(run, "candidate", start.isoformat()),
                "proposed_start": start.isoformat(), "proposed_end": (start + timedelta(minutes=args["duration_min"])).isoformat()}
    if capability == "cloud.shared.confirm@1":
        return {"receipt_ref": receipt(run, "confirmed", args["candidate_ref"])}
    if capability == "cloud.receipt.record@1":
        return {"evidence_ref": receipt(run, "user-reported", args["report_ref"])}
    if capability == "cloud.summary.record@1":
        return {"summary": args["note"]}
    if capability == "cloud.travel.itinerary@1":
        return {"itinerary": {"route": args["route"], "budget_minor": args["budget_minor"], "state": "行程草案"}}
    raise ValueError("该能力没有云端适配器")

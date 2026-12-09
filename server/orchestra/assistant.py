"""Stateless assistant turns. Confirmation and personal persistence live in the clients."""
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from json import load
import re
from urllib.error import URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import urlopen
from xml.etree.ElementTree import ParseError
from uuid import UUID as RequestId
from pydantic import AwareDatetime, BaseModel, Field

from .lifeatlas import cinema_intent, current_cinema_catalog
from .holiday_calendar import calendar_lookup
from .orders import ORDER_START
from .traffic import HK_SOURCE, traffic_intent


class TurnRequest(BaseModel):
    text: str = Field(min_length=1, max_length=1200)
    draft: dict | None = None
    now: AwareDatetime
    buffer: int = Field(default=10, ge=0, le=180)
    use_model: bool = False
    plan_tools: bool = False
    request_id: RequestId | None = None


CLOCK = re.compile(r"(上午|中午|下午|晚上|早上|凌晨)?\s*(\d{1,2})(?:[:：](\d{2})|[点时](?:(半)|(\d{1,2})分?)?)")
DAY = re.compile(r"\d{4}[-/]\d{1,2}[-/]\d{1,2}|\d{1,2}月\d{1,2}[日号]|今天|明天|后天|(?:下)?(?:周|星期)[一二三四五六日天]")
DURATION = re.compile(r"(\d+(?:\.\d+)?)\s*(分钟|小时)")
AMOUNT = r"(\d+(?:\.\d{1,2})?)\s*元"
BUDGET = re.compile(r"(?:预算|上限)(?:不超过|不超|以内|约|为|是|：|:)?\s*" + AMOUNT)
OFFER = re.compile(r"(?:^|[，、,；;\n])\s*([^，、,；;\n]{1,45}?)\s*" + AMOUNT + r"(?:[（(]?\s*(\d+)分钟[）)]?)?")
UUID = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"


def chinese_number(text):
    digits = {char: str(i) for i, char in enumerate("零一二三四五六七八九")}
    digits["两"] = "2"
    def convert(match):
        raw = match.group()
        if "十" in raw:
            left, right = raw.split("十")
            return str(int(digits.get(left, "1")) * 10 + int(digits.get(right, "0")))
        return "".join(digits[char] for char in raw)
    return re.sub(r"(?<![周期])[零一二两三四五六七八九十]+(?=\s*(?:点|时|分|分钟|小时|元|月|日|号|件|份|盒|个|瓶|本|双|袋|包|套))", convert, text)


def date_token(token, today):
    if token in {"今天", "明天", "后天"}:
        return today + timedelta(days={"今天": 0, "明天": 1, "后天": 2}[token])
    if "周" in token or "星期" in token:
        idx = "一二三四五六日".index(token[-1].replace("天", "日"))
        delta = ((idx - today.weekday()) % 7) if not token.startswith("下") else 7 - today.weekday() + idx
        return today + timedelta(days=delta)
    parts = [int(x) for x in re.findall(r"\d+", token)]
    return date(*(parts if len(parts) == 3 else [today.year, *parts]))


def details(text, data, now):
    durations = list(DURATION.finditer(text))
    if durations:
        d = durations[-1]
        data["minutes"] = min(1440, int(Decimal(d[1]) * (60 if d[2] == "小时" else 1)))
    elif "半小时" in text:
        data["minutes"] = 30
    match = DAY.search(text)
    if match:
        data["day"] = date_token(match[0], now.date()).isoformat()
    clocks = [m for m in CLOCK.finditer(text) if not (m[0].endswith("小时") or text[m.end():].startswith("钟"))]
    times = []
    inherited = None
    for found in clocks[:2]:
        period = found[1] or inherited
        inherited = period
        hour = int(found[2])
        minute = 30 if found[4] else int(found[3] or found[5] or 0)
        if period in {"中午", "下午", "晚上"} and hour < (11 if period == "中午" else 12):
            hour += 12
        if period == "凌晨" and hour == 12:
            hour = 0
        if hour > 23 or minute > 59:
            raise ValueError("时间需要在 00:00 到 23:59 之间")
        times.append(f"{hour:02}:{minute:02}")
    if times:
        data["clock"] = times[0]
        data.pop("end_clock", None)
    if len(times) > 1:
        data["end_clock"] = times[1]
    return data


def at(data, now):
    if not data.get("clock"):
        return None
    day = data.get("day") or now.date().isoformat()
    return datetime.fromisoformat(day + "T" + data["clock"]).replace(tzinfo=now.tzinfo)


def title_from(text, kind):
    text = DAY.sub("", text)
    text = CLOCK.sub("", DURATION.sub("", text)).replace("半小时", "")
    text = re.sub(r"^(?:请|帮我|给我|我要|请帮我|我想|把|记一下|记下|提醒我|提醒一下|添加待办|待办|记个待办|安排|创建|组织|发起|约上|和大家|大家一起|一起|我们)+", "", text.strip("，。 、：: "))
    name = text.strip("，。 、：: 到")[:80]
    if re.fullmatch(r"(?:上午|中午|下午|晚上|早上)?的?(?:一些|一件)?(?:事情|事|安排|日程)?", name):
        name = ""
    return name or ("多人活动" if kind == "share" else "")


def result(text, kind=None, data=None, action=None, links=None):
    return {"text": text, "draft": {"kind": kind, "data": data or {}} if kind else None,
            "action": action, "links": links or []}


def calendar_answer(text, now):
    answer = calendar_lookup(text, now)
    return result(answer[0], links=answer[1]) if answer is not None else None


def asks_for_explanation(text):
    return bool(re.match(r"^\s*(?:(?:请问|请|帮我|你能|能不能|可以)\s*)*(?:解释|讲讲|说明|为什么|什么是|什么叫)", text))


def propose(text, kind, data, op, label):
    return result(text, kind, data, {"kind": op, "data": data, "label": label})


def map_link(place):
    return {"label": "在地图中查看 " + place, "url": "https://uri.amap.com/search?" + urlencode({"keyword": place, "src": "yilian-orchestra"})}


def identify(text, raw):
    if re.search(r"(查看|查询|我的|列出).*(订单|下单记录)", raw):
        return "order_list"
    if ORDER_START.match(raw.strip()) or re.search(r"下单|下个单|订单确认|帮我购买|买下", raw):
        return "order"
    if traffic_intent(raw):
        return "traffic"
    if re.search(r"以后.*提前|出发缓冲", raw):
        return "preference"
    if re.search(r"加入|接受邀请", raw):
        return "join"
    if re.search(r"(查看|查查|看看|帮我看).*(协作|活动|进度|邀请)|协作进度", raw):
        return "collaboration"
    if re.search(r"待办|任务", raw) and re.search(r"没完成|未完成|没做完|未办完|还没做", raw):
        return "pending"
    if re.search(r"完结|完成|办完", raw) and re.search(r"待办|任务", raw):
        return "done"
    if cinema_intent(raw) and not re.search(r"提醒|待办|记一下|记下", raw):
        return "cinema"
    if re.search(r"(今天|明天|后天).*(有什么|安排吗|忙不忙|有什么事)|查看.*(安排|待办|提醒)|生活节奏|回顾今天", raw):
        return "review"
    if "天气" in raw:
        return "weather"
    if re.search(r"旅行|旅游|行程|周末游|一日游|游玩", raw):
        return "travel"
    if re.search(r"出发|几点走|几点到|通勤|路上\d*|到达|(?:点|[:：]\d\d)到", text):
        return "departure"
    if re.search(r"比价|预算|划算|买哪个|到手价", raw) or (
        re.search(r"比较|对比|哪个好", raw) and re.search(AMOUNT, raw)
    ):
        return "compare"
    if re.search(r"一起|大家|聚会|组局|多人|约.*(会|饭|球)|邀请|组织.*(会|活动)", raw):
        return "share"
    if "提醒" in raw:
        return "reminder"
    if re.search(r"待办|记一下|记下", raw):
        return "task"
    if re.search(r"安排|日程|开会|会议|上课|预约|约见", raw):
        return "agenda"
    if re.search(r"以后.*提前|出发缓冲", raw):
        return "preference"
    return None


def timetable(kind, text, data, now, initial):
    details(text, data, now)
    if initial or not data.get("title"):
        name = title_from(text, kind)
        if name:
            data["title"] = name
    if not data.get("title"):
        return result("这件事叫什么？", kind, data)
    start = at(data, now)
    if kind == "task" and not start:
        payload = {"type": kind, "title": data["title"]}
        return propose("记下待办「" + data["title"] + "」。", kind, data, "save", "记下待办") | {
            "action": {"kind": "save", "label": "记下待办", "data": payload},
        }
    if start is None:
        return result("安排在什么时候？请告诉我日期和开始时间。", kind, data)
    if start <= now:
        data.pop("clock", None)
        return result("这个时间已经过去。请告诉我下一个日期和时间。", kind, data)
    start = start.replace(second=0, microsecond=0)
    payload = {"type": kind, "title": data["title"], "start_at": start.isoformat()}
    if kind in {"agenda", "share"}:
        if not data.get("end_clock") and not data.get("minutes"):
            return result("预计多长时间？请补充结束时间或持续时长。", kind, data)
        end = (datetime.fromisoformat(start.date().isoformat() + "T" + data["end_clock"]).replace(tzinfo=start.tzinfo)
               if data.get("end_clock") else start + timedelta(minutes=data["minutes"]))
        if end <= start:
            return result("结束时间需要晚于开始时间。请补充一个有效时间段。", kind, data)
        payload.update(end_at=end.isoformat(), duration_min=int((end-start).total_seconds() / 60))
    desc = f"「{payload['title']}」\n{start:%m月%d日 %H:%M}"
    if "end_at" in payload:
        desc += " 至 " + datetime.fromisoformat(payload["end_at"]).strftime("%H:%M")
    labels = {"agenda": "保存日程", "reminder": "设提醒", "task": "记下待办", "share": "创建协作邀请"}
    if kind == "share":
        desc += "\n确认后生成邀请，成员加入后再开始协调。"
    return result(desc, kind, data, {"kind": "share" if kind == "share" else "save", "label": labels[kind], "data": payload})


def submitted_offers(text):
    listing = re.sub(r"(?<=元)\s*(?:和|及)\s*", "、", BUDGET.sub("", text))
    listing = re.sub(r"^(?:帮我|想)?(?:对比|比较|比价|看下|选购|买哪个|买)(?:一下|下)?", "", listing).strip()
    offers = []
    for match in OFFER.finditer(listing):
        name = match[1].strip(" ：:（( ")
        if name and not name.isdecimal() and not re.search(r"预算|上限|最多|改成", name):
            offers.append([name, int(Decimal(match[2]) * 100), int(match[3]) if match[3] else None])
    return offers


def prices(text, data):
    amount = BUDGET.search(text)
    if amount:
        data["budget"] = int(Decimal(amount[1]) * 100)
    offers = submitted_offers(text)
    if offers:
        existing = {item[0]: item for item in data.get("offers", [])}
        data["offers"] = list((existing | {item[0]: item for item in offers}).values())[:12]
    if len(data.get("offers", [])) < 2:
        return result("请提供至少两个候选的名称和到手价，可以另加预算或预计耗时。", "compare", data)
    rank = sorted(data["offers"], key=lambda x: (x[1], x[2] if x[2] is not None else 10_000))
    budget = data.get("budget")
    within = [x for x in rank if budget is None or x[1] <= budget]
    prefix = f"按你提供的到手价，首选 {within[0][0]}。" if within else "这些选项都超过预算。"
    if budget is not None:
        prefix += f" 预算 ¥{budget/100:g}。"
    rows = [f"• {name} ¥{price/100:g}" + (f" · {time} 分钟" if time is not None else "") +
            (" · 超预算" if budget is not None and price > budget else "") for name, price, time in rank]
    return result(prefix + "\n" + "\n".join(rows), "compare", data)


def departure(text, data, now, buffer):
    details(text, data, now)
    place = re.search(r"(?:到达|到|去|前往)([^，。；,、！？：:0-9]{1,30})", text)
    if place and not place[1].strip().startswith(("达", "时", "哪里")):
        data["place"] = re.split(r"(?:路上|耗时|需要|预计|怎么|几点|要在)", place[1])[0].strip()
    early = re.search(r"(?:提前|留)\s*(\d+)\s*分钟", text)
    if early:
        data["buffer"] = min(180, int(early[1]))
        if not re.search(r"路上|用时|耗时|车程|走路", text):
            data["minutes"] = data.get("travel_minutes")
    if "minutes" in data and data["minutes"]:
        data["travel_minutes"] = data["minutes"]
    start = at(data, now)
    links = [map_link(data["place"])] if data.get("place") else []
    if not start:
        return result("你最晚需要在几点到达？请补充日期和时间。", "departure", data, links=links)
    if not data.get("travel_minutes"):
        return result("预计路上要多久？你可以先在地图里查路线，再告诉我用时。", "departure", data, links=links)
    padding = data.get("buffer", buffer)
    leave = start - timedelta(minutes=data["travel_minutes"] + padding)
    desc = f"建议 {leave:%m月%d日 %H:%M} 出发，按你提供的 {data['travel_minutes']} 分钟路程和 {padding} 分钟缓冲计算。"
    if leave <= now:
        return result(desc + " 该时间已过，请重新确认到达时间或路线。", "departure", data, links=links)
    return result(desc, "departure", data, {"kind": "departure", "label": "设置出发提醒",
        "data": {"type": "reminder", "title": "出发" + ("去" + data["place"] if data.get("place") else ""), "start_at": leave.isoformat()}}, links)


def travel(text, data, now):
    details(text, data, now)
    amount = BUDGET.search(text)
    if amount:
        data["budget"] = int(Decimal(amount[1]) * 100)
    if re.search(r"倒序|反过来", text) and data.get("places"):
        data["places"] = data["places"][::-1]
    else:
        phrase = re.search(r"(?:想去|要去|安排去|先去|先|去)(.+)", CLOCK.sub("", DAY.sub("", text)))
        places = phrase[1] if phrase else ""
        if not places and data.get("asking_places") and not (amount or DAY.search(text) or CLOCK.search(text)):
            places = text
        if places:
            places = re.split(r"[。；;]|[，,]\s*(?:预算|出发|开始|结束)|预算|一日游|旅行|行程", places, maxsplit=1)[0]
            data["places"] = [value.strip(" 去：: ") for value in re.split(r"[、，,]|然后(?:去)?|再去|再到", places)
                              if value.strip(" 去：: ")][:6]
    if not data.get("places"):
        data["asking_places"] = True
        return result("这次想去哪些地点？有先后顺序的话请一起告诉我。", "travel", data)
    data.pop("asking_places", None)
    rows = "\n".join(f"• {place}" for place in data["places"])
    links = [map_link(place) for place in data["places"]]
    if not data.get("day"):
        return result("地点已记录。准备哪天出发？\n" + rows, "travel", data, links=links)
    first = at(data, now)
    if first is None:
        return result("地点已记录。准备几点出发？\n" + rows, "travel", data, links=links)
    if first <= now:
        data.pop("clock", None)
        return result("这个出发时间已过。请更新日期或时间。", "travel", data, links=links)
    desc = f"{first:%m月%d日 %H:%M} 出发\n" + rows + "\n各站停留和交通时间待确认。"
    if data.get("budget") is not None:
        desc += f"\n预算上限 ¥{data['budget']/100:g}。"
    return result(desc, "travel", data, {"kind": "save", "label": "保存行程草案", "data": {
        "type": "trip", "title": "、".join(data["places"]), "start_at": first.isoformat(),
        "details": desc,
    }}, links)


def weather(text, data, now):
    query = re.sub(r"天气|预报|会不会|下雨|查一下|查询|帮我|请问|[？?，,的]", "", DAY.sub("", text)).strip()
    day = DAY.search(text)
    if day:
        data["day"] = date_token(day[0], now.date()).isoformat()
    if query:
        data["city"] = query[:50]
    city = data.get("city")
    if not city:
        return result("你想查哪个城市的天气？", "weather", data)
    when = data.get("day", now.date().isoformat())
    try:
        with urlopen("https://geocoding-api.open-meteo.com/v1/search?" + urlencode({"name": city, "count": 1, "language": "zh"}), timeout=5) as response:
            matches = load(response).get("results", [])
        if not matches:
            return result("没找到这个城市。请补充城市全名。", "weather", data)
        place = matches[0]
        with urlopen("https://api.open-meteo.com/v1/forecast?" + urlencode({
            "latitude": place["latitude"], "longitude": place["longitude"], "timezone": "auto",
            "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max", "start_date": when, "end_date": when,
        }), timeout=6) as response:
            daily = load(response)["daily"]
        high, low, rain = (daily[key][0] for key in ("temperature_2m_max", "temperature_2m_min", "precipitation_probability_max"))
        return result(f"{place['name']} {when} 预报：{low}–{high}℃，最高降水概率 {rain}%。来源：Open-Meteo。")
    except (URLError, TimeoutError, ValueError, IndexError, KeyError):
        return result("暂时取不到该日期的天气预报。可以稍后再查，或换一个日期。", "weather", data)



def traffic_reply(text, data, now, buffer):
    from .traffic import TrafficUnavailable, driving, hk_news, traffic_slots

    data = traffic_slots(text, data)
    trip_time = details(text, data, now)
    arrival = at(trip_time, now)
    if data.get("region") == "hk" and not data.get("origin") and not data.get("destination"):
        area = data.get("area", "")
        try:
            news = hk_news(area)
        except (URLError, OSError, ValueError, ParseError):
            return result("暂时无法读取香港运输署的交通通告。可以点击来源查看或稍后再试。",
                          "traffic", data, links=[{"label": "香港运输署交通通告", "url": HK_SOURCE}])
        heading = "香港运输署交通通告" + (f" · {area}" if area else "")
        rows = news["rows"]
        lines = [f"• {row['location']} {row['title']} · {row['status']} · 通告 {row['time'].replace('T', ' ')}"
                 for row in rows]
        detail = "\n".join(lines) or "本次公开通告未匹配到该区域。"
        query = "查香港" + area + "实时路况"
        return result(heading + "\n" + detail + "\n读取于 " + news["fetched_at"][:16].replace("T", " ")
                      + "。通告覆盖事故和交通安排。",
                      "traffic", data, {"kind": "traffic_refresh", "label": "刷新路况", "data": {"query": query}},
                      [{"label": "查看官方来源", "url": news["source"]}])
    if not data.get("origin"):
        return result("请告诉我从哪里出发，可以使用地点名称或详细地址。",
                      "traffic", {**data, "asked": "origin"})
    if not data.get("destination"):
        return result("要到哪里？发终点名称或详细地址即可。", "traffic", {**data, "asked": "destination"})
    origin, destination, city = (str(data.get(name, "")) for name in ("origin", "destination", "city"))
    try:
        route = driving(origin, destination, city)
    except TrafficUnavailable as error:
        return result(str(error), "traffic", data, links=[map_link(destination)])
    except (URLError, OSError, ValueError, KeyError):
        return result("交通服务暂未返回可用结果，可以稍后刷新或在地图中查询路线。",
                      "traffic", data, links=[map_link(destination)])
    when = datetime.fromisoformat(route["fetched_at"]).astimezone(timezone(timedelta(hours=8)))
    lines = [
        f"{origin} → {destination}",
        f"当前驾车预计 {route['minutes']} 分钟，约 {route['distance_meters']/1000:.1f} 公里。",
    ]
    if route["coverage_meters"]:
        lines.append(f"有路况信息的路段合计 {route['coverage_meters']/1000:.1f} 公里，其中缓行或拥堵 {route['slow_meters']/1000:.1f} 公里。")
        if route["roads"]:
            lines.append("主要缓行路段：" + "、".join(route["roads"]) + "。")
    else:
        lines.append("供应方本次仅返回预计用时，分段路况暂未返回。")
    lines.append(f"来源：高德地图 · 查询于 {when:%m-%d %H:%M}（北京时间）。")
    if arrival and arrival > now:
        leave = arrival - timedelta(minutes=route["minutes"] + buffer)
        if leave > now:
            lines.append(f"按本次路况和 {buffer} 分钟缓冲推算，建议 {leave:%m月%d日 %H:%M} 出发。出发前可再查一次。")
            return result("\n".join(lines), "traffic", data,
                          {"kind": "departure", "label": "设置出发提醒",
                           "data": {"type": "reminder", "title": f"出发去{destination}", "start_at": leave.isoformat()}},
                          [{"label": "打开高德导航", "url": route["navigation"]}])
        lines.append("按当前预计用时与缓冲计算，已经到了建议出发时间。")
    query = f"从{origin}到{destination}的实时路况" + (f"，城市：{city}" if city else "")
    return result("\n".join(lines), "traffic", data,
                  {"kind": "traffic_refresh", "label": "刷新路况", "data": {"query": query}},
                  [{"label": "打开高德导航", "url": route["navigation"]}])


def order_reply(text, data):
    from .orders import OrderReview, QUESTIONS, reviewed_fields

    if ORDER_START.match(text):
        data = {}
    try:
        fields = reviewed_fields(data, text, not data)
    except ValueError as error:
        return result(str(error), "order", data)
    for name, question in QUESTIONS.items():
        if fields.get(name) in (None, ""):
            return result(question, "order", {**fields, "asked": name})
    review = OrderReview(**fields,
        total_minor=fields["unit_minor"] * fields["quantity"] + fields["shipping_minor"])
    view = review.model_dump()
    lines = [f"订单复核 · {review.title}", f"商家：{review.merchant}",
             f"数量：{review.quantity}　单价：¥{review.unit_minor/100:.2f}　运费：¥{review.shipping_minor/100:.2f}",
             f"合计：¥{review.total_minor/100:.2f}（根据你填写的金额）"]
    if review.checkout_url:
        lines.append("结账域名：" + urlsplit(review.checkout_url).hostname)
    else:
        lines.append("可以补充商家的 HTTPS 结账链接，或先记录这份订单。")
    return result("\n".join(lines), "order", fields, {"kind": "order", "label": "订单", "data": view})

def turn(raw, draft, now, buffer=10, use_model=False, *, before_model=None):
    answer = calendar_answer(raw, now)
    if answer is not None:
        return answer
    text = chinese_number(raw.strip())
    if re.fullmatch(r"(取消|算了|重新开始|不要了)[。！! ]*", text):
        return result("好的，已清除这次草案。")
    explanation = asks_for_explanation(text)
    identified = None if explanation else identify(text, raw)
    if identified == "departure" and (draft or {}).get("kind") == "travel":
        remainder = CLOCK.sub("", DAY.sub("", text)).strip(" ，。！？")
        if remainder in {"出发", "开始", "出发时间", "出发时间改为"}:
            identified = "travel"
    kind = identified or (None if explanation else (draft or {}).get("kind"))
    data = dict((draft or {}).get("data", {})) if kind == (draft or {}).get("kind") else {}
    initial = not data
    try:
        if kind == "cinema":
            catalog = current_cinema_catalog()
            message = "先看影片版本和影厅配置，再判断多花的钱能换来什么。"
            if not catalog.options:
                message = "知涟的观影资料需要重新核验，暂无法提供影厅比较。"
            return result(message) | {"cinema": catalog.model_dump(mode="json")}
        if kind in {"agenda", "share", "reminder", "task"}:
            return timetable(kind, text, data, now, initial)
        if kind == "compare":
            return prices(text, data)
        if kind == "departure":
            return departure(text, data, now, buffer)
        if kind == "travel":
            return travel(text, data, now)
        if kind == "traffic":
            return traffic_reply(text, data, now, buffer)
        if kind == "order":
            return order_reply(text, data)
        if kind == "order_list":
            return result("", action={"kind": "orders", "data": {}})
        if kind == "weather":
            return weather(text, data, now)
        if kind == "review":
            day = DAY.search(text)
            target = date_token(day[0], now.date()).isoformat() if day else now.date().isoformat()
            return result("", action={"kind": "review", "data": {"day": target}})
        if kind == "pending":
            day = DAY.search(text)
            target = date_token(day[0], now.date()).isoformat() if day else None
            return result("", action={"kind": "pending", "data": {"day": target}})
        if kind == "collaboration":
            return result("", action={"kind": "collaboration", "data": {}})
        if kind == "done":
            name = re.sub(r"^(?:帮我)?(?:把|完成)?(?:待办|任务)?\s*|(?:这个)?(?:待办|任务)?(?:标记为|已|做)?完成[。！]*$", "", text).strip()
            if not name:
                return result("哪一项待办做完了？", kind, data)
            return result("", action={"kind": "done", "data": {"title": name}})
        if kind == "preference":
            offset = re.search(r"(\d+)\s*分钟", text)
            if not offset:
                return result("你希望出行默认提前多少分钟？", kind, data)
            minutes = min(180, int(offset[1]))
            return result(f"将出行默认缓冲设为 {minutes} 分钟。", kind, data, {"kind": "preference", "label": "保存偏好", "data": {"buffer": minutes}})
        if kind == "join":
            match = re.search(UUID, text)
            if match:
                data["goal_id"] = match[0]
                code = re.search(r"[A-Za-z0-9_-]{5,}", text[match.end():])
                if code:
                    data["invite_code"] = code[0]
            elif data.get("goal_id") and re.fullmatch(r"[A-Za-z0-9_-]{5,}", text):
                data["invite_code"] = text
            if {"goal_id", "invite_code"} <= set(data):
                return propose("已识别活动邀请。", kind, data, "join", "加入活动")
            return result("请粘贴发起人给你的目标 ID 和邀请码。", kind, data)
    except (ValueError, TypeError):
        return result("时间或金额格式无法识别。请补充明确的日期与时分，或带货币单位的金额。", kind, data)
    if use_model:
        from . import deepseek
        if not deepseek.key():
            return result(deepseek.CONNECTION_DETAIL) | {"availability": "unconfigured"}
        if before_model is not None:
            before_model()
        interpreted = deepseek.rewrite(raw)
        if interpreted:
            normalized = interpreted.get("normalized")
            suggested = identify(normalized, normalized) if normalized else None
            prompt = {
                "agenda": "请告诉我日程名称、日期与开始时间。",
                "reminder": "请告诉我提醒事项和时间。",
                "task": "请告诉我需要记录的待办事项。",
                "order": "请告诉我需要复核的商品、商家、数量和价格。",
                "compare": "请告诉我需要比较的候选名称与实际报价。",
                "departure": "请告诉我最晚到达时间和预计路程用时。",
                "travel": "请告诉我计划去的地点和出发日期。",
                "weather": "请告诉我想查询的城市和日期。",
            }.get(suggested)
            answer = prompt or interpreted.get("reply")
            if answer:
                return result(answer) | {"source": "deepseek"}
        return result("DeepSeek 当前未返回可用结果。可以重新描述目标，使用应用规则继续。") | {"availability": "unavailable"}
    if explanation or raw.rstrip().endswith(("?", "？")):
        return result("你想安排什么？如果你在提问，可以点下方的 DeepSeek 按钮授权本次回答。")
    return result("你想安排什么？请补充这次想达成的结果，或说明你希望我先帮你处理哪一部分。")

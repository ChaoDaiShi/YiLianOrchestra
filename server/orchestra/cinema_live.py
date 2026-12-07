"""Read-only cinema directory and schedule from the YingLeXing partner API."""

import gzip
import hashlib
import json
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from os import getenv
from typing import Annotated, Generic, Literal, TypeVar
from unicodedata import normalize
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from fastapi import APIRouter, Query
from pydantic import BaseModel

from . import accounts
from .api import Database, FeatureActor


API_URL = "https://api.yinglexing.com/openapi/"
DOCS_URL = "https://yinglexing.com/web/open/"
SHOWTIME_VALIDITY = timedelta(minutes=5)
DIRECTORY_VALIDITY = timedelta(hours=24)
CHINA_TIME = timezone(timedelta(hours=8))

router = APIRouter(prefix="/v1/cinema-live", tags=["影院场次"])


class Cinema(BaseModel):
    cinema_id: str
    provider_cinema_id: str
    name: str
    city: str
    address: str | None


class Showtime(BaseModel):
    showtime_id: str
    cinema_id: str
    provider_cinema_id: str
    film_id: str
    film: str
    starts_at: datetime
    hall_name: str
    format: str | None
    price_minor: int | None
    settlement_price_minor: int | None
    currency: Literal["CNY"] = "CNY"
    price_unit: Literal["fen"] = "fen"
    book_url: None = None


Item = TypeVar("Item", Cinema, Showtime)


class LiveResponse(BaseModel, Generic[Item]):
    status: Literal["unconfigured", "unavailable", "fresh", "no_matches"]
    provider: Literal["yinglexing"] = "yinglexing"
    provider_name: Literal["影乐星"] = "影乐星"
    source_url: str
    updated_at: datetime | None = None
    fetched_at: datetime | None = None
    valid_until: datetime | None = None
    items: list[Item]
    message: str | None = None


@dataclass
class Snapshot:
    rows: list[dict]
    updated_at: datetime
    fetched_at: datetime
    valid_until: datetime

    def metadata(self):
        return dict(updated_at=self.updated_at, fetched_at=self.fetched_at, valid_until=self.valid_until)


class SourceUnavailable(ValueError):
    pass


def now():
    return datetime.now(UTC)


def fetch(endpoint, inputs, app_id, app_secret, validity):
    params = {**inputs, "app_id": app_id, "time": int(now().timestamp())}
    signature = "&".join(f"{key}={params[key]}" for key in sorted(params)) + f"&app_secret={app_secret}"
    params["sign"] = hashlib.md5(signature.encode("utf-8"), usedforsecurity=False).hexdigest().upper()
    request = Request(API_URL + endpoint, data=urlencode(params).encode("ascii"), headers={
        "Content-Type": "application/x-www-form-urlencoded",
        "Accept": "application/json",
        "Accept-Encoding": "gzip",
    })

    try:
        with urlopen(request, timeout=8) as response:
            content = response.read()
            if response.headers.get("Content-Encoding") == "gzip":
                content = gzip.decompress(content)
        document = json.loads(content)
    except (OSError, ValueError, EOFError) as error:
        raise SourceUnavailable("暂时无法从影乐星取得数据。") from error

    if not isinstance(document, dict) or document.get("code") != 200:
        raise SourceUnavailable("影乐星未返回可用数据。")
    rows = document.get("data")
    if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
        raise SourceUnavailable("影乐星数据格式无法识别。")
    try:
        fetched_at = now()
        updated_at = datetime.fromtimestamp(int(document["time"]), UTC)
        valid_until = min(updated_at, fetched_at) + validity
    except (KeyError, TypeError, ValueError, OverflowError, OSError) as error:
        raise SourceUnavailable("影乐星未返回可识别的数据时间。") from error
    return Snapshot(rows, updated_at, fetched_at, valid_until)


def comparable(text):
    return normalize("NFKC", text).strip().casefold()


def text(value):
    return str(value).strip() if isinstance(value, (str, int)) else ""


def fen(value):
    try:
        amount = Decimal(text(value)) * 100
    except InvalidOperation:
        return None
    if amount.is_finite() and amount >= 0 and amount == amount.to_integral_value():
        return int(amount)
    return None


def select_cinemas(snapshot, city):
    match = comparable(city).removesuffix("市")
    items = []
    for row in snapshot.rows:
        name = text(row.get("region_name"))
        if match not in {comparable(name).removesuffix("市"), text(row.get("city_id"))}:
            continue
        cinema_id = text(row.get("standard_id"))
        provider_id = text(row.get("cinema_id"))
        cinema_name = text(row.get("cinema_name"))
        if not all((cinema_id, provider_id, cinema_name, name)):
            raise SourceUnavailable("影乐星影院记录缺少可用标识。")
        items.append(Cinema(cinema_id=cinema_id, provider_cinema_id=provider_id, name=cinema_name,
                            city=name, address=text(row.get("address")) or None))
    return sorted(items, key=lambda item: (item.name, item.cinema_id))


def select_showtimes(snapshot, cinema_id, film):
    match = comparable(film)
    items = []
    for row in snapshot.rows:
        film_name = text(row.get("film_name"))
        if text(row.get("standard_id")) != cinema_id or match not in comparable(film_name):
            continue
        try:
            starts_at = datetime.strptime(row["show_time"], "%Y-%m-%d %H:%M:%S").replace(tzinfo=CHINA_TIME)
        except (KeyError, TypeError, ValueError) as error:
            raise SourceUnavailable("影乐星场次缺少可识别的放映时间。") from error
        if starts_at <= snapshot.fetched_at:
            continue

        showtime_id = text(row.get("show_id"))
        provider_cinema_id = text(row.get("cinema_id"))
        film_id = text(row.get("film_id"))
        hall = text(row.get("hall_name"))
        if not all((showtime_id, provider_cinema_id, film_id, film_name, hall)):
            raise SourceUnavailable("影乐星场次缺少影片、影院或影厅信息。")
        items.append(Showtime(
            showtime_id=showtime_id, cinema_id=cinema_id, provider_cinema_id=provider_cinema_id,
            film_id=film_id, film=film_name, starts_at=starts_at, hall_name=hall,
            format=text(row.get("show_version_type") or row.get("plan_type")) or None,
            price_minor=fen(row.get("original_price")), settlement_price_minor=fen(row.get("price")),
        ))
    return sorted(items, key=lambda item: (item.starts_at, item.showtime_id))


def live_response(endpoint, inputs, validity, selector):
    source_url = DOCS_URL + endpoint + ".html"
    app_id = getenv("YINGLEXING_APP_ID", "").strip()
    app_secret = getenv("YINGLEXING_APP_SECRET", "").strip()
    if not app_id or not app_secret:
        return dict(status="unconfigured", source_url=source_url, items=[],
                    message="影乐星实时场次未连接。请由服务管理员配置 YINGLEXING_APP_ID 和 YINGLEXING_APP_SECRET。")

    metadata = {}
    try:
        snapshot = fetch(endpoint, inputs, app_id, app_secret, validity)
        metadata = snapshot.metadata()
        if snapshot.valid_until <= snapshot.fetched_at:
            raise SourceUnavailable("影乐星返回的数据已超过有效时限。")
        items = selector(snapshot)
    except SourceUnavailable as error:
        return dict(status="unavailable", source_url=source_url, items=[], message=str(error), **metadata)

    return dict(status="fresh" if items else "no_matches", source_url=source_url, items=items, **metadata)


@router.get("/cinemas", response_model=LiveResponse[Cinema])
def cinemas(city: Annotated[str, Query(min_length=1, max_length=40)], db: Database, actor: FeatureActor):
    if actor is not None:
        accounts.use_quota(db, actor.id, "cinema.live", 60, 3600)
    return live_response("getCinemaList", {}, DIRECTORY_VALIDITY, lambda snapshot: select_cinemas(snapshot, city))


@router.get("/showtimes", response_model=LiveResponse[Showtime])
def showtimes(
    cinema_id: Annotated[str, Query(pattern=r"^[0-9]{1,24}$")],
    db: Database,
    actor: FeatureActor,
    film: Annotated[str, Query(max_length=120)] = "",
):
    if actor is not None:
        accounts.use_quota(db, actor.id, "cinema.live", 60, 3600)
    result = live_response("getPlanList", {"standard_id": cinema_id}, SHOWTIME_VALIDITY,
                           lambda snapshot: select_showtimes(snapshot, cinema_id, film))
    if result["items"]:
        first_start = result["items"][0].starts_at.astimezone(UTC)
        result["valid_until"] = min(result["valid_until"], first_start)
    return result

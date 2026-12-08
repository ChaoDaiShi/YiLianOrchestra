"""Curated entry points; shared facts still resolve through the version registry."""

from typing import Literal

from pydantic import BaseModel

from .lifeatlas_models import Availability, Topic


class SituationArticle(BaseModel):
    id: str
    title: str
    availability: Availability
    revision: int


class SituationCard(BaseModel):
    id: str
    title: str
    topic: Topic
    region: Literal["CN", "global"]
    prompt: str
    articles: list[SituationArticle]
    action: Literal["compare_cinema"] | None = None


class SituationCatalog(BaseModel):
    items: list[SituationCard]


# Prompts identify the question; they are not teaching text or a parallel fact store.
SITUATIONS = (
    ("cinema.compare", "同一部电影，哪一场值得多花钱？", "cinema", "global",
     "比较每人总价，并弄清你在意的画幅或音轨是否在这场放映中得到证实。",
     ("cinema.imax.expanded-aspect-ratio", "cinema.dolby.format-labels",
      "cinema.dolby.atmos-audio", "cinema.standard.digital-projection"), "compare_cinema"),
    ("traffic.first-crossing", "第一次遇到有信号灯的人行横道", "traffic", "CN",
     "查看当地适用的规则及其审校状态。",
     ("traffic.pedestrian.signal", "traffic.pedestrian.crossing"), None),
    ("digital.share-photo", "只想发一张照片，不想打开整本相册", "digital", "global",
     "分清选中单张照片、设备权限和后续分享。",
     ("digital.permission.photo-picker", "digital.permission.camera"), None),
    ("public-service.rail-assistance", "坐火车前，怎么查需要的协助？", "public_service", "CN",
     "先找到官方入口，再按车票、车站和当次需要核实。",
     ("public-service.railway.assistance", "public-service.railway.identification"), None),
)

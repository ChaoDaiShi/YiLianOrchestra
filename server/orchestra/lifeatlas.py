"""Public knowledge used by LifeAtlas and the assistant."""

import re
from datetime import date, datetime, timezone
from pathlib import Path
from typing import Literal

from fastapi import APIRouter, HTTPException, Query
from pydantic import BaseModel, TypeAdapter

from .api import Actor, Command
from .lifeatlas_models import (
    CorrectionList, CorrectionSubmission, KnowledgeCorrection,
    KnowledgeCard, KnowledgeCatalog, KnowledgeExample, KnowledgeExercise,
    KnowledgeSeed, KnowledgeStep, KnowledgeVersion, SOURCE_CHECK_REASON, SourceRef, Topic,
)
from .lifeatlas_registry import CorrectionConflict, KnowledgeRegistry, ReviewError, library_path
from .lifeatlas_situations import SITUATIONS, SituationArticle, SituationCard, SituationCatalog


class KnowledgeClaim(BaseModel):
    id: str
    topic: str
    region: str
    risk: Literal["low"]
    version: int
    review_due: date
    summary: str
    details: str
    applies_when: str
    sources: list[SourceRef]


class CinemaOption(BaseModel):
    id: Literal["standard", "imax", "dolby_cinema", "dolby_atmos"]
    label: str
    claim: KnowledgeClaim


class CinemaCatalog(BaseModel):
    options: list[CinemaOption]
    pricing_status: Literal["unavailable"]


_CINEMA = TypeAdapter(list[CinemaOption]).validate_json(
    Path(__file__).with_name("lifeatlas_cinema.json").read_bytes()
)
_CINEMA_LESSONS = {
    "standard": (
        ["普通厅", "数字厅", "2K", "4K", "影院"],
        "购票页只写了普通数字厅，能确定使用 4K 投影吗？",
        ["能，普通厅都使用 4K", "不能，要查具体厅和片源"], 1,
        "数字电影规范涵盖多个规格，普通厅的名称无法确定设备与片源。",
    ),
    "imax": (
        ["IMAX", "画幅", "1.43", "1.90", "大银幕"],
        "看到 IMAX 标识，等于影片全程都是扩展画幅吗？",
        ["不一定，要同时核对影片版本和影院配置", "全部影片全程都是扩展画幅"], 0,
        "扩展画幅取决于影片版本、适配段落和影厅的放映能力。",
    ),
    "dolby_cinema": (
        ["Dolby Cinema", "杜比影院", "杜比视界", "杜比", "Dolby Vision"],
        "完整 Dolby Cinema 同时提供哪些技术体系？",
        ["只有空间音效", "Dolby Vision 和 Dolby Atmos"], 1,
        "Dolby Cinema 同时结合 Dolby Vision 放映和 Dolby Atmos 音效。",
    ),
    "dolby_atmos": (
        ["Atmos", "杜比全景声", "音效", "空间音效", "音轨"],
        "购票页只有 Atmos 标识，可以据此确认 Dolby Vision 放映吗？",
        ["不能，只确认查看的是声音技术标识", "可以，两个名称指同一种配置"], 0,
        "Atmos 是声音系统。想确认 Dolby Vision 放映还需核对影厅和场次。",
    ),
}


def cinema_seed(option: CinemaOption) -> KnowledgeSeed:
    claim = option.claim
    keywords, question, choices, answer, explanation = _CINEMA_LESSONS[option.id]
    return KnowledgeSeed(
        **claim.model_dump(exclude={"version"}),
        revision=claim.version,
        title=option.label,
        keywords=keywords,
        steps=[
            KnowledgeStep(title="辨认标识", description=claim.summary),
            KnowledgeStep(title="核对场次", description=claim.applies_when),
        ],
        examples=[KnowledgeExample(question=question, answer=explanation)],
        interactive_spec=KnowledgeExercise(question=question, choices=choices, answer=answer, explanation=explanation),
    )


_SEEDS = tuple(cinema_seed(option) for option in _CINEMA) + tuple(
    claim
    for file in ("lifeatlas_seeds.json", "lifeatlas_daily_seeds.json")
    for claim in TypeAdapter(list[KnowledgeSeed]).validate_json(Path(__file__).with_name(file).read_bytes())
)
_FORMAT = re.compile(r"普通厅|IMAX|杜比|Dolby|Atmos|全景声|影厅|影院|电影票", re.I)
_QUESTION = re.compile(r"比较|对比|区别|差别|差异|不同|为什么|是什么|哪个好|怎么选|选哪|值不值|值得|溢价|划算|一样吗")

router = APIRouter(prefix="/v1/lifeatlas", tags=["LifeAtlas"])


def cinema_intent(text: str) -> bool:
    return bool(_FORMAT.search(text) and _QUESTION.search(text))


def utc_today() -> date:
    return datetime.now(timezone.utc).date()


def seed_knowledge() -> tuple[KnowledgeSeed, ...]:
    return _SEEDS


def knowledge_entries() -> dict[str, tuple[KnowledgeSeed, KnowledgeVersion]]:
    current = {
        claim.id: (claim, KnowledgeVersion(
            revision=claim.revision,
            status="published" if claim.risk == "low" else "in_review",
            change_reason=SOURCE_CHECK_REASON if claim.risk == "low" else "官方来源已核验，等待相关领域人工审校",
        ))
        for claim in _SEEDS
    }
    for id, entry in KnowledgeRegistry(library_path()).current().items():
        if id not in current or entry[0].revision >= current[id][0].revision:
            current[id] = entry
    return current


def available(claim: KnowledgeSeed, version: KnowledgeVersion, today: date) -> bool:
    return (
        version.status == "published" and today <= claim.review_due
        and all(source.accessed_at <= today for source in claim.sources)
        and (claim.risk == "low" or version.reviewer is not None)
    )


def knowledge_card(claim: KnowledgeSeed, version: KnowledgeVersion, today: date) -> KnowledgeCard:
    current = available(claim, version, today)
    keys = {"id", "title", "topic", "region", "risk", "review_due", "sources"}
    if current:
        keys.update({"summary", "details", "applies_when", "steps", "examples", "interactive_spec"})
    return KnowledgeCard(
        **claim.model_dump(include=keys), version=version,
        availability="available" if current else "needs_review",
    )


def match_query(claim: KnowledgeSeed, query: str, *, teaching: bool) -> int:
    if not query:
        return 1
    query = query.casefold()
    title = claim.title.casefold()
    keywords = [word.casefold() for word in claim.keywords]
    if query in title or query in claim.id:
        return 3
    if any(query in word or word in query for word in keywords):
        return 2
    if teaching and query in (claim.summary + claim.details + claim.applies_when).casefold():
        return 1
    return 0


@router.get("/knowledge", response_model=KnowledgeCatalog)
def search_knowledge(
    query: str = Query(default="", max_length=120),
    topic: Topic | None = None,
    region: str | None = Query(default=None, max_length=30),
) -> KnowledgeCatalog:
    today = utc_today()
    region = region.strip().casefold() if region else None
    matches = []
    for claim, version in knowledge_entries().values():
        if topic is not None and topic != claim.topic:
            continue
        claim_region = claim.region.casefold()
        if region and claim_region not in {"global", region} and not region.startswith(claim_region + "-"):
            continue
        card = knowledge_card(claim, version, today)
        score = match_query(claim, query.strip(), teaching=card.availability == "available")
        if score:
            matches.append((score, card))
    matches.sort(key=lambda result: -result[0])
    return KnowledgeCatalog(items=[card for _, card in matches])


@router.get("/knowledge/{knowledge_id}", response_model=KnowledgeCard)
def get_knowledge(knowledge_id: str) -> KnowledgeCard:
    entry = knowledge_entries().get(knowledge_id)
    if entry is None:
        raise HTTPException(status_code=404, detail="未找到知涟条目。")
    return knowledge_card(*entry, today=utc_today())


@router.get("/knowledge/{knowledge_id}/corrections", response_model=CorrectionList)
def own_corrections(knowledge_id: str, actor: Actor) -> CorrectionList:
    get_knowledge(knowledge_id)
    return CorrectionList(items=KnowledgeRegistry(library_path()).corrections(knowledge_id=knowledge_id, actor_id=actor.id))


@router.post("/knowledge/{knowledge_id}/corrections", status_code=201, response_model=KnowledgeCorrection)
def report_correction(knowledge_id: str, body: CorrectionSubmission, actor: Actor, command: Command) -> KnowledgeCorrection:
    card = get_knowledge(knowledge_id)
    registry = KnowledgeRegistry(library_path())
    if body.revision != card.version.revision and not any(
        seed.id == knowledge_id and seed.revision == body.revision for seed in seed_knowledge()
    ):
        try:
            _, version = registry.inspect(knowledge_id, body.revision)
        except ReviewError as error:
            raise HTTPException(409, "找不到该条目的公开版本，请刷新后再提交。") from error
        if version.status in {"draft", "in_review"}:
            raise HTTPException(409, "找不到该条目的公开版本，请刷新后再提交。")
    try:
        return registry.report(knowledge_id, actor.id, command.key, body)
    except CorrectionConflict as error:
        raise HTTPException(409, str(error)) from error


def cinema_catalog(today: date) -> CinemaCatalog:
    current = knowledge_entries()
    options = []
    for option in _CINEMA:
        claim, version = current[option.claim.id]
        if claim.topic == "cinema" and claim.risk == "low" and available(claim, version, today):
            options.append(CinemaOption(
                id=option.id, label=claim.title,
                claim=KnowledgeClaim(**claim.model_dump(), version=version.revision),
            ))
    return CinemaCatalog(
        options=options,
        pricing_status="unavailable",
    )


@router.get("/cinema", response_model=CinemaCatalog)
def current_cinema_catalog() -> CinemaCatalog:
    return cinema_catalog(utc_today())


@router.get("/situations", response_model=SituationCatalog)
def current_situations(topic: Topic | None = None) -> SituationCatalog:
    current, today = knowledge_entries(), utc_today()
    items = []
    for key, title, subject, region, prompt, ids, action in SITUATIONS:
        if topic is not None and subject != topic:
            continue
        articles = []
        for article_id in ids:
            if article_id not in current:
                continue
            claim, version = current[article_id]
            if claim.topic != subject or claim.region not in {region, "global"}:
                continue
            articles.append(SituationArticle(
                id=article_id, title=claim.title, revision=version.revision,
                availability="available" if available(claim, version, today) else "needs_review",
            ))
        has_available = any(article.availability == "available" for article in articles)
        items.append(SituationCard(
            id=key, title=title, topic=subject, region=region, prompt=prompt,
            articles=articles, action=action if has_available else None,
        ))
    return SituationCatalog(items=items)

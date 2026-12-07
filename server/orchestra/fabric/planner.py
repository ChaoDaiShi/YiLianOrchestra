"""Turn explicitly shared text into a reviewable template draft."""
from decimal import Decimal
from json import dumps, loads
from os import environ
from re import search
from urllib.error import URLError
from urllib.request import Request, urlopen

from ..assistant import submitted_offers
from .compiler import is_literal
from .engine import FabricError

CHOICES = (
    ("travel.weekend", ("旅行", "旅游", "行程", "周末游")),
    ("spending.compare", ("比价", "报价", "购买", "价格", "选购")),
    ("mobility.departure", ("出发", "通勤", "路线", "到达")),
    ("collaboration.activity", ("活动", "约上", "一起", "组局", "聚会")),
)


def rule_choice(intent, templates):
    amount = search(r"(?:预算|上限)(?:不超|不超过|约|为|是)?\s*(\d+(?:\.\d{1,2})?)\s*元", intent)
    offers = submitted_offers(intent)
    matches = [ident for ident, words in CHOICES if ident in templates and any(word in intent for word in words)]
    if not matches and (amount or offers) and "spending.compare" in templates:
        matches = ["spending.compare"]
    if not matches:
        raise FabricError("NO_SCENARIO", "还不能为这个目标选定工作流。可补充希望完成的操作，或从可用工作流中手动选择。", 422)
    if len(matches) > 1:
        raise FabricError("AMBIGUOUS_SCENARIO", "这段描述对应多个工作流。请先选要处理的目标，再启动相应流程。", 422)
    return matches[0], explicit_inputs(matches[0], intent)


def explicit_inputs(picked, intent):
    amount = search(r"(?:预算|上限)(?:不超|不超过|约|为|是)?\s*(\d+(?:\.\d{1,2})?)\s*元", intent)
    inputs = {}
    duration = search(r"(\d{1,4})\s*分钟", intent)
    if amount:
        inputs.update(budget_minor=int(Decimal(amount[1]) * 100), currency="CNY")
    if duration and picked == "collaboration.activity":
        inputs["duration_min"] = int(duration[1])
    if picked == "mobility.departure":
        journey = search(r"(?:路上|车程|用时|耗时)(?:需要|预计|约)?\s*(\d+)\s*分钟", intent)
        buffer = search(r"(?:提前(?:留)?|预留|缓冲)\s*(\d+)\s*分钟", intent)
        if journey:
            inputs["journey_min"] = int(journey[1])
        if buffer:
            inputs["buffer_min"] = int(buffer[1])
    if picked == "spending.compare" and submitted_offers(intent):
        inputs["intent"] = intent
    return inputs


def model_choice(url, model, intent, templates):
    schema = {"type": "object", "properties": {
        "template_id": {"enum": [*templates, None]},
    }, "required": ["template_id"], "additionalProperties": False}
    fields = {ident: {"title": doc["title"], "inputs": doc["inputs"]} for ident, doc in templates.items()}
    body = {
        "model": model, "stream": False, "format": schema, "options": {"temperature": 0},
        "messages": [
            {"role": "system", "content": "按用户描述匹配一个工作流。无法匹配或含多个独立目标时用 null。仅返回 template_id。工作流：" + dumps(fields, ensure_ascii=False)},
            {"role": "user", "content": intent},
        ],
    }
    request = Request(url.rstrip("/") + "/api/chat", data=dumps(body).encode("utf8"),
                      headers={"Content-Type": "application/json"}, method="POST")
    with urlopen(request, timeout=15) as response:
        envelope = loads(response.read())
    draft = loads(envelope["message"]["content"])
    ident = draft["template_id"]
    if ident is None:
        raise FabricError("NEEDS_WORKFLOW_SELECTION", "请先说明要处理的目标，或从可用工作流中选择。", 422)
    if ident not in templates:
        raise ValueError("模型未给出有效模板")
    return ident


def suggest(intent, catalog, meter_model, *, use_model=False):
    templates = {}
    for (ident, version), document in sorted(catalog.items()):
        if document["authority"] == "shared" and ident != "travel.routes":
            templates[ident] = document
    if not templates:
        raise FabricError("NO_SCENARIO", "当前没有可启动的共享工作流。", 422)
    url, model = environ.get("FABRIC_OLLAMA_URL"), environ.get("FABRIC_OLLAMA_MODEL")
    source = "rules"
    if use_model:
        if not url or not model:
            raise FabricError("MODEL_UNAVAILABLE", "模型未连接。请由服务管理员配置 FABRIC_OLLAMA_URL 与 FABRIC_OLLAMA_MODEL。", 422)
        meter_model()
        try:
            ident = model_choice(url, model, intent, templates)
            proposed = explicit_inputs(ident, intent)
            source = "model"
        except FabricError:
            raise
        except (URLError, TimeoutError, ValueError, TypeError, KeyError):
            raise FabricError("MODEL_UNAVAILABLE", "已配置的模型没有返回可用的工作流。可关闭模型并使用规则匹配。", 422)
    else:
        ident, proposed = rule_choice(intent, templates)
    template = templates[ident]
    availability = template["availability"]
    if availability["status"] == "unavailable":
        raise FabricError("WORKFLOW_UNAVAILABLE", availability["reason"], 422)
    fitted = {name: value for name, value in proposed.items()
              if name in template["inputs"] and is_literal(value, template["inputs"][name]["type"])}
    return {"definition": {"id": ident, "version": template["definition_version"]},
            "title": template["title"], "inputs": fitted, "missing": sorted(set(template["inputs"]) - set(fitted)),
            "source": source, "availability": availability}

"""Turn explicitly shared text into a reviewable template draft."""
from decimal import Decimal
from json import dumps, loads
from os import environ
from re import search
from urllib.error import URLError
from urllib.request import Request, urlopen

from .compiler import is_literal
from .engine import FabricError

CHOICES = (
    ("travel.weekend", ("旅行", "旅游", "行程", "周末游")),
    ("spending.compare", ("预算", "比较", "购买", "价格", "选购")),
    ("mobility.departure", ("出发", "通勤", "路线", "到达")),
    ("collaboration.activity", ("活动", "约", "一起", "聚", "聚会")),
)


def rule_choice(intent, templates):
    picked = next((ident for ident, words in CHOICES
                   if ident in templates and any(word in intent for word in words)), None)
    if picked is None:
        raise FabricError("NO_SCENARIO", "请说出想安排的活动、出行、消费比较或旅行，或直接选择场景", 422)
    inputs = {}
    amount = search(r"(?:预算|上限)(?:不超|不超过|约|为|是)?\s*(\d+(?:\.\d{1,2})?)\s*元", intent)
    duration = search(r"(\d{1,4})\s*分钟", intent)
    if amount:
        inputs.update(budget_minor=int(Decimal(amount[1]) * 100), currency="CNY")
    if duration:
        inputs["duration_min"] = int(duration[1])
    return picked, inputs


def model_choice(url, model, intent, templates):
    schema = {"type": "object", "properties": {
        "template_id": {"enum": list(templates)}, "inputs": {"type": "object"},
    }, "required": ["template_id", "inputs"], "additionalProperties": False}
    fields = {ident: {"title": doc["title"], "inputs": doc["inputs"]} for ident, doc in templates.items()}
    body = {
        "model": model, "stream": False, "format": schema, "options": {"temperature": 0},
        "messages": [
            {"role": "system", "content": "选择一个可用场景。只填写用户明确给出的字段，缺少的字段直接省略。预算用最小货币单位。日期时间必须带时区偏移。可用模板：" + dumps(fields, ensure_ascii=False)},
            {"role": "user", "content": intent},
        ],
    }
    request = Request(url.rstrip("/") + "/api/chat", data=dumps(body).encode("utf8"),
                      headers={"Content-Type": "application/json"}, method="POST")
    with urlopen(request, timeout=15) as response:
        envelope = loads(response.read())
    draft = loads(envelope["message"]["content"])
    ident, inputs = draft["template_id"], draft["inputs"]
    if ident not in templates or not isinstance(inputs, dict):
        raise ValueError("模型未给出有效模板")
    return ident, inputs


def suggest(intent, catalog):
    templates = {}
    for (ident, version), document in sorted(catalog.items()):
        if document["authority"] == "shared" and ident in {item[0] for item in CHOICES}:
            templates[ident] = document
    url, model = environ.get("FABRIC_OLLAMA_URL"), environ.get("FABRIC_OLLAMA_MODEL")
    source = "rules"
    if url and model:
        try:
            ident, proposed = model_choice(url, model, intent, templates)
            source = "model"
        except (URLError, TimeoutError, ValueError, TypeError, KeyError):
            ident, proposed = rule_choice(intent, templates)
            source = "rules_fallback"
    else:
        ident, proposed = rule_choice(intent, templates)
    template = templates[ident]
    fitted = {name: value for name, value in proposed.items()
              if name in template["inputs"] and is_literal(value, template["inputs"][name]["type"])}
    return {"definition": {"id": ident, "version": template["definition_version"]},
            "title": template["title"], "inputs": fitted, "missing": sorted(set(template["inputs"]) - set(fitted)),
            "source": source}

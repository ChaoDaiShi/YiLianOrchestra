"""DeepSeek JSON completion for explicitly submitted text."""
from json import dumps, loads
from os import environ
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


CONNECTION_DETAIL = "DeepSeek 尚未连接。请由服务管理员通过 FABRIC_DEEPSEEK_KEY_FILE 配置有效密钥。"


def key():
    filename = environ.get("FABRIC_DEEPSEEK_KEY_FILE")
    if not filename:
        return None
    try:
        return Path(filename).read_text(encoding="utf8").strip() or None
    except (OSError, ValueError):
        return None


def complete_json(system, text, *, max_tokens):
    credential = key()
    if not credential:
        return None
    try:
        request = Request(
            "https://api.deepseek.com/chat/completions",
            data=dumps({
                "model": "deepseek-flash",
                "stream": False,
                "thinking": {"type": "disabled"},
                "max_tokens": max_tokens,
                "response_format": {"type": "json_object"},
                "messages": [
                    {"role": "system", "content": system},
                    {"role": "user", "content": text},
                ],
            }, ensure_ascii=False).encode("utf8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + credential}, method="POST",
        )
        with urlopen(request, timeout=12) as response:
            reply = loads(response.read())
        data = loads(reply["choices"][0]["message"]["content"])
        return data if isinstance(data, dict) else None
    except (HTTPError, URLError, OSError, ValueError, KeyError, IndexError, TypeError):
        return None


def rewrite(text):
    system = (
        '你是万象序的对话助手。直接回答用户提出的解释、比较、写作、建议或闲聊，'
        '有具体问题时给出有内容的回复，不要把普通问答归为执行任务。'
        '只返回 JSON。普通对话的 normalized 为 null，reply 为回答。'
        '用户明确要求执行日程、提醒、待办、比价、出行、天气查询、协作、交通或订单时，'
        '才在 normalized 中用自然语言重述意图，保留原有时间、地点和金额。'
        '你无法读取私人数据或查询实时资料，也没有执行权限。需要这类数据时说明缺少的依据，'
        '不得声称已查询、保存、购买、发送或预约。'
    )
    data = complete_json(system, text, max_tokens=650)
    if data is None:
        return None
    limits = {"normalized": 500, "reply": 1600}
    clean = {name: value.strip()[:limits[name]] for name, value in data.items()
             if name in limits and isinstance(value, str) and value.strip()}
    return clean or None

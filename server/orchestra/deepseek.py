"""DeepSeek JSON completion for explicitly submitted text."""
from json import dumps, loads
from os import environ
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


def complete_json(system, text, *, max_tokens):
    filename = environ.get("FABRIC_DEEPSEEK_KEY_FILE")
    if not filename:
        return None
    try:
        key = Path(filename).read_text(encoding="utf8").strip()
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
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + key}, method="POST",
        )
        with urlopen(request, timeout=12) as response:
            reply = loads(response.read())
        data = loads(reply["choices"][0]["message"]["content"])
        return data if isinstance(data, dict) else None
    except (HTTPError, URLError, OSError, ValueError, KeyError, IndexError, TypeError):
        return None


def rewrite(text):
    system = (
        '你只负责把用户的一句话归入日程、提醒、待办、价格比较、出发、旅行、天气、多人协作、交通、确认订单。'
        '输出 JSON，例如 {"normalized":"记下待办续办护照","reply":"我可以先记成待办。"}。'
        'normalized 用清楚、短的自然语言重述，保留用户给的日期、地点、金额，绝不填造。'
        '没有可执行意图时 normalized 为 null，reply 是简短自然的回复。'
        '你没有执行权限，不能宣称保存、购买、发送、预约或查到了事实。'
    )
    data = complete_json(system, text, max_tokens=260)
    if data is None:
        return None
    clean = {name: value.strip()[:500] for name, value in data.items()
             if name in {"normalized", "reply"} and isinstance(value, str) and value.strip()}
    return clean or None

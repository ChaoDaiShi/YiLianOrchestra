"""Route an explicit chat request to reviewable plans over registered executors."""

import re
from decimal import Decimal

from fastapi import HTTPException

from .assistant import BUDGET, asks_for_explanation, result, submitted_offers
from .assistant_plans import CreatePlan, ProposedStep, model_steps, persist_plan
from .storage import IdempotencyRecord, execute_once


def proposed_steps(text):
    if re.search(r"(?:渲染|生成.{0,10}(?:预览|图片))", text) and re.search(r"(?:Blender|\.blend|电脑.{0,12}工程)", text, re.I):
        match = re.search(r"([^\s，。；;:：/\\]{1,110}\.blend)\b", text, re.I)
        frame = re.search(r"第\s*(\d+)\s*帧", text)
        return [
            ProposedStep(tool="bridge.lookup", arguments={"filename": match[1]} if match else {}),
            ProposedStep.model_validate({"tool": "bridge.render", "arguments": {"frame": int(frame[1])} if frame else {},
                                         "depends_on": [0], "bindings": {"task_id": {"step": 0, "output": "task_id"}}}),
        ]
    if re.match(r"(?:帮我)?(?:查询?|比较|对比|检索|看看|解释)?\s*知涟", text):
        query = re.sub(r"^.*?知涟(?:中|里)?(?:的)?", "", text, count=1).strip(" ：:。？！?!")
        return [ProposedStep(tool="knowledge.search", arguments={"query": query[:120]} if query else {})]
    if re.fullmatch(r"(?:帮我)?(?:按问题查知识|查看生活知识情境)[。？]?", text):
        return [ProposedStep(tool="knowledge.situations")]
    if re.match(r"(?:请|帮我)?(?:对比|比较|比价)", text):
        amounts = submitted_offers(text)
        if len(amounts) >= 2:
            budget = BUDGET.search(text)
            return [ProposedStep(tool="choices.compare", arguments={
                "offers": [{"name": name, "price_minor": cents, "minutes": minutes} for name, cents, minutes in amounts[:12]],
                "budget_minor": int(Decimal(budget[1]) * 100) if budget else None,
            })]
    route = re.fullmatch(r"(?:帮我)?(?:查|查询)(?:驾车)?路线[：: ]*从\s*(.{1,100}?)\s*到\s*(.{1,100})", text)
    if route:
        return [ProposedStep(tool="route.driving", arguments={"origin": route[1], "destination": route[2]})]
    return None


def chat_plan(body, db, actor, production):
    if not body.plan_tools or actor is None:
        return None
    text = body.text.strip().rstrip("。？！")
    steps = proposed_steps(text)
    source = "CHAT_PROPOSED"
    wants_execution = re.search(r"工具|执行|工作流|调用|电脑.*(?:文件|工程)|跨设备|规划.*步骤", text)
    if steps is None and (not body.use_model or not wants_execution or asks_for_explanation(text)):
        return None
    key = "chat-plan:" + str(body.request_id) if body.request_id else None
    payload = {"text": text, "use_model": body.use_model}

    def create():
        plan = persist_plan(db, actor, text, steps, source)
        return {"plan_id": plan["id"]}

    previous = db.get(IdempotencyRecord, (actor.id, key)) if key and steps is None else None
    if steps is None and previous is None:
        try:
            steps = model_steps(CreatePlan(intent=text[:1000], model_consent=True), db, actor, production)
        except HTTPException as error:
            if error.status_code not in {422, 503}:
                raise
            return result(str(error.detail))
        source = "MODEL_PROPOSED"

    if key:
        record = execute_once(db, actor.id, key, "/v1/assistant/turn", payload, create)
    else:
        record = create()
        db.commit()
    return {**result("已把这次目标整理成可核对的步骤。补齐所需参数后，可以逐步批准。"), **record}

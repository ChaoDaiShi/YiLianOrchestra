"""Deterministic reduction of an admitted Fabric graph."""
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from json import dumps
from uuid import NAMESPACE_URL, uuid4, uuid5

from . import capabilities

TERMINAL = {"SUCCEEDED", "FAILED", "UNKNOWN", "SKIPPED", "CANCELLED"}
INACTIVE = {"FAILED", "UNKNOWN", "SKIPPED", "CANCELLED"}
LEGACY_DEPARTURE_DETAIL = "旧版出发提醒已停用。请用新版明确填写最晚到达时间、路程用时和缓冲时间。"


class FabricError(ValueError):
    def __init__(self, code, detail, status=409):
        super().__init__(detail)
        self.code, self.status = code, status


def iso(value=None):
    return (value or datetime.now(UTC)).isoformat()


def instant(value):
    return datetime.fromisoformat(value)


def digest(value):
    return sha256(dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()


def record(run, kind, **payload):
    event = {
        "event_id": str(uuid4()), "event_seq": len(run["events"]) + 1,
        "graph_revision": run["graph_revision"], "occurred_at": iso(),
        "kind": kind, "payload": payload,
    }
    run["events"].append(event)
    return event


def new_node(epoch=1):
    return {"status": "PENDING", "node_epoch": epoch}


def make_run(graph, inputs, owner, members, goal_id):
    run = {
        "run_id": str(uuid4()), "goal_id": goal_id, "owner": owner,
        "members": members, "state": "READY", "graph_revision": 1,
        "graph": graph, "inputs": inputs, "nodes": {n["id"]: new_node() for n in graph["nodes"]},
        "events": [], "signals": [], "previews": {}, "outputs": {},
    }
    record(run, "RUN_CREATED", definition=graph["id"])
    return run


def resolve(binding, run):
    if "literal" in binding:
        return binding["literal"]
    if "input" in binding:
        return run["inputs"][binding["input"]]
    ref = binding["node_output"]
    return run["nodes"][ref["node"]]["outputs"][ref["port"]]


def args_for(node, run):
    return {key: resolve(binding, run) for key, binding in node.get("args", {}).items()}


def subjects(run, node):
    if node.get("subject") == "required_members" or node.get("target") == "required_devices":
        return run["members"]
    return [run["owner"]]


def logical_key(run, node, subject, inputs):
    return digest([run["run_id"], node["id"], run["nodes"][node["id"]]["node_epoch"], subject, node["capability"], inputs])


def legacy_departure(graph):
    return graph["id"] == "mobility.departure" and graph["definition_version"] == 1


def pending(run, node, actor, device, now):
    item = run["nodes"][node["id"]]
    if run["state"] in {"PAUSED", "CANCELLED", "REPAIR_PENDING"} or item.get("expires_at", "") <= iso(now):
        return None
    if item["status"] not in {"DISPATCHED", "ACKNOWLEDGED"} or actor not in item["subjects"]:
        return None
    old = item.get("dispatches", {}).get(actor)
    if legacy_departure(run["graph"]) and not old:
        return None
    if old and old["device_id"] != device:
        return None
    if actor in item.get("answers", {}):
        return None
    attempt = item.get("attempt", 1)
    key = logical_key(run, node, actor, item["args"])
    return old or {
        "kind": "dispatch", "protocol_version": "1.0", "run_id": run["run_id"],
        "dispatch_id": str(uuid5(NAMESPACE_URL, logical_key(run, node, actor, item["args"]) + device)),
        "message_id": str(uuid5(NAMESPACE_URL, logical_key(run, node, actor, item["args"]) + device + "message")),
        "graph_revision": run["graph_revision"], "node_id": node["id"], "node_epoch": item["node_epoch"],
        "device_id": device, "issuer_subject_id": run["owner"], "participant_id": actor,
        "attempt": item.get("attempt", 1), "execution_key": key,
        "not_before": item["created_at"], "lease_expires_at": item["expires_at"],
        "scope_revision": 1, "args": item["args"], "grant_refs": [], "approval_refs": item.get("approval_refs", []),
    }


def done(run, node, outputs=None, outcome=None):
    item = run["nodes"][node["id"]]
    item.update(status="SUCCEEDED", outputs=outputs or {}, outcome=outcome)
    record(run, "NODE_RESULT_RECORDED", node_id=node["id"], status="SUCCEEDED")


def active_edge(run, edge):
    source = run["nodes"][edge["from"]]
    return source["status"] == "SUCCEEDED" and ("case" not in edge or source["outcome"] == edge["case"])


def target_effect(run, approval):
    nodes = {node["id"]: node for node in run["graph"]["nodes"]}
    return digest([
        [target, nodes[target]["capability"], args_for(nodes[target], run)]
        for target in approval["targets"]
    ])


def step(run, node, registry, definitions, now, incoming):
    ident = node["id"]
    item = run["nodes"][ident]
    status = item["status"]
    kind = node["kind"]
    if status in TERMINAL:
        return False
    if status == "PENDING":
        if any(run["nodes"][edge["from"]]["status"] not in TERMINAL for edge in incoming):
            return False
        if incoming and not any(active_edge(run, edge) for edge in incoming):
            item["status"] = "SKIPPED"
            return True
        item["status"] = "READY"
        record(run, "NODE_READY", node_id=ident)
    if legacy_departure(run["graph"]) and (ident == "wait_time" or
            ident == "remind" and status != "ACKNOWLEDGED"):
        item.update(status="FAILED", detail=LEGACY_DEPARTURE_DETAIL)
        record(run, "LEGACY_DEPARTURE_RETIRED", node_id=ident)
        return True
    if kind == "branch":
        value = resolve(node["select"], run)
        outcome = next((case["name"] for case in node["cases"] if case["equals"] == value), node["default_case"])
        done(run, node, outcome=outcome)
    elif kind == "join":
        done(run, node, {"results": {
            edge["from"]: run["nodes"][edge["from"]]["outputs"] for edge in incoming if active_edge(run, edge)
        }})
    elif kind == "wait":
        event = None
        deadline = resolve(node.get("until", node.get("expires_at")), run)
        if node["mode"] == "event":
            event = next((s for s in run["signals"] if s["kind"] == node["signal"]
                          and s["correlation"] == resolve(node["correlation"], run)
                          and instant(s["received_at"]) <= instant(deadline)), None)
        if event:
            done(run, node, {"event_ref": event["signal_id"]})
        elif now >= instant(deadline):
            if node["mode"] == "until":
                done(run, node)
            else:
                item.update(status="FAILED", detail="等待事件已到期")
        else:
            item.update(status="WAITING", expires_at=deadline)
            return False
    elif kind == "approval":
        if status != "WAITING":
            item.update(
                status="WAITING", approval_id=str(uuid4()), effect_digest=target_effect(run, node),
                votes={}, subjects=subjects(run, node), expires_at=resolve(node["expires_at"], run),
            )
        if now < instant(item["expires_at"]):
            return False
        item.update(status="FAILED", detail="审批已到期")
    elif kind == "subflow":
        ref = node["definition"]
        if "child" not in item:
            item["child"] = make_run(definitions[(ref["id"], ref["version"])], args_for(node, run), run["owner"], run["members"], run["goal_id"])
        advance(item["child"], registry, definitions, now)
        child = item["child"]
        if child["state"] == "SUCCEEDED":
            done(run, node, child["outputs"])
        elif child["state"] == "BLOCKED":
            item.update(status="FAILED", detail="子流程阻塞")
        else:
            item.update(status="WAITING", expires_at=next_wake(child))
            return False
    else:
        spec = registry[node["capability"]]
        arguments = args_for(node, run)
        if node.get("approval") and run["nodes"][node["approval"]].get("outcome") != "approved":
            raise FabricError("DENIED", "该动作缺少有效审批")
        if node.get("approval") and now >= instant(run["nodes"][node["approval"]]["expires_at"]):
            item.update(status="FAILED", detail="动作审批已到期")
            return True
        if spec["placement"] == "cloud":
            try:
                done(run, node, capabilities.invoke(node["capability"], arguments, run, now))
            except (ValueError, KeyError, TypeError) as error:
                item.update(status="FAILED", detail=str(error))
            return True
        if status not in {"DISPATCHED", "ACKNOWLEDGED"}:

            item.update(
                status="DISPATCHED", args=arguments, subjects=subjects(run, node),
                answers={}, created_at=iso(now), expires_at=iso(now + timedelta(minutes=15)),
                approval_refs=[run["nodes"][node["approval"]]["approval_id"]] if node.get("approval") else [],
            )
            record(run, "NODE_DISPATCHED", node_id=ident)
        elif now >= instant(item["expires_at"]):
            if spec["effect"] != "read" and item.get("dispatches"):
                item.update(status="UNKNOWN", detail="执行租约到期，须核验设备操作")
            else:
                item.update(status="FAILED", detail="设备租约已到期")
            return True
        return False
    return True


def advance(run, registry, definitions, now=None):
    if run["state"] in {"PAUSED", "CANCELLED", "SUCCEEDED", "REPAIR_PENDING"}:
        return
    now = now or datetime.now(UTC)
    graph = run["graph"]
    while True:
        changed = False
        for node in graph["nodes"]:
            incoming = [edge for edge in graph["edges"] if edge["to"] == node["id"]]
            changed |= step(run, node, registry, definitions, now, incoming)
        if not changed:
            break
    statuses = {item["status"] for item in run["nodes"].values()}
    previous = run["state"]
    if statuses & {"FAILED", "UNKNOWN"}:
        run["state"] = "BLOCKED"
    elif statuses <= {"SUCCEEDED", "SKIPPED"}:
        run["outputs"] = {name: resolve(port["source"], run) for name, port in graph["outputs"].items()}
        run["state"] = "SUCCEEDED"
    else:
        run["state"] = "WAITING"
    if previous != run["state"] and run["state"] in {"BLOCKED", "SUCCEEDED"}:
        record(run, "RUN_TERMINATED" if run["state"] == "SUCCEEDED" else "RUN_BLOCKED", state=run["state"])


def next_wake(run):
    if run["state"] not in {"WAITING", "BLOCKED"}:
        return None
    waits = [item["expires_at"] for item in run["nodes"].values()
             if item["status"] in {"WAITING", "DISPATCHED", "ACKNOWLEDGED"} and item.get("expires_at")]
    return min(waits, key=instant) if waits else None


def find_node(run, ident):
    node = next((node for node in run["graph"]["nodes"] if node["id"] == ident), None)
    if node is None:
        raise FabricError("NODE_NOT_FOUND", "找不到节点", 404)
    return node, run["nodes"][ident]


def vote(run, approval_id, actor, decision, effect):
    for node in run["graph"]["nodes"]:
        item = run["nodes"][node["id"]]
        if item.get("approval_id") != approval_id:
            continue
        if actor not in item["subjects"]:
            raise FabricError("DENIED", "你不在该审批范围内", 403)
        if item["status"] != "WAITING" or item["effect_digest"] != effect or instant(item["expires_at"]) <= datetime.now(UTC):
            raise FabricError("STALE_NODE", "审批已结束或内容已更新")
        item["votes"][actor] = decision
        record(run, "APPROVAL_DECIDED", node_id=node["id"], decision=decision)
        if decision == "rejected" or len(item["votes"]) == len(item["subjects"]):
            done(run, node, outcome=decision)
        return
    raise FabricError("APPROVAL_NOT_FOUND", "找不到审批", 404)


def device_answer(run, node, actor, outputs):
    item = run["nodes"][node["id"]]
    if actor not in item.get("subjects", []):
        raise FabricError("DENIED", "不是该节点的执行人", 403)
    if item["status"] not in {"DISPATCHED", "ACKNOWLEDGED"} or instant(item["expires_at"]) <= datetime.now(UTC):
        raise FabricError("STALE_NODE", "设备任务已失效")
    if actor in item["answers"]:
        raise FabricError("STATE_CONFLICT", "该参与者已经提交结果")
    item["answers"][actor] = outputs
    record(run, "DEVICE_RESULT_RECEIVED", node_id=node["id"])
    if len(item["answers"]) == len(item["subjects"]):
        summary = {"acceptable": all(value["acceptable"] for value in item["answers"].values())} if node["target"] == "required_devices" else outputs
        done(run, node, summary)

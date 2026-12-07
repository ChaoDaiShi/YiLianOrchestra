"""Deterministic reduction of an admitted Fabric graph."""
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from json import dumps
from uuid import NAMESPACE_URL, uuid4, uuid5

from . import capabilities

TERMINAL = {"SUCCEEDED", "FAILED", "UNKNOWN", "SKIPPED", "CANCELLED"}
INACTIVE = {"FAILED", "UNKNOWN", "SKIPPED", "CANCELLED"}
LEGACY_DEPARTURE_DETAIL = "旧版出发提醒已停用。请用新版明确填写最晚到达时间、路程用时和缓冲时间。"
NOTICE_CONNECTION_DETAIL = "请在 Android 的涟序引擎中开启系统通知并绑定本机提醒权限。"
DEVICE_CAPABILITIES = {"local.schedule.evaluate@1", "local.notice.remind@1"}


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
    if (legacy_departure(run["graph"]) or run.get("legacy_route_retired")) and not old:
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


def done(run, node, outputs=None, outcome=None, receipt_kind=None):
    item = run["nodes"][node["id"]]
    item.update(status="SUCCEEDED", outputs=outputs or {}, outcome=outcome)
    if receipt_kind:
        item["receipt_kind"] = receipt_kind
    record(run, "NODE_RESULT_RECORDED", node_id=node["id"], status="SUCCEEDED",
           **({"receipt_kind": receipt_kind} if receipt_kind else {}))


def unavailable_route(run, node, outputs):
    # The adapter returned an explicit missing result; later calculation nodes may still run.
    run["nodes"][node["id"]].update(status="SUCCEEDED", outputs=outputs, outcome=None,
                                  operation_status="unavailable", detail=outputs["route"]["reason"])
    record(run, "NODE_RESULT_RECORDED", node_id=node["id"], status="UNAVAILABLE")


def active_edge(run, edge):
    source = run["nodes"][edge["from"]]
    return source["status"] == "SUCCEEDED" and ("case" not in edge or source["outcome"] == edge["case"])


def target_effect(run, approval):
    nodes = {node["id"]: node for node in run["graph"]["nodes"]}
    return digest([
        [target, nodes[target]["capability"], args_for(nodes[target], run)]
        for target in approval["targets"]
    ])


def step(run, node, registry, definitions, now, incoming, grants):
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
            definition = definitions.get((ref["id"], ref["version"]))
            if definition is None:
                item.update(status="FAILED", detail="固定版本的子流程当前不可用。")
                return True
            item["child"] = make_run(definition, args_for(node, run), run["owner"], run["members"], run["goal_id"])
        advance(item["child"], registry, definitions, now, grants=grants)
        child = item["child"]
        if child["state"] == "SUCCEEDED":
            route = child["outputs"].get("route")
            if isinstance(route, dict) and route.get("status") == "unavailable":
                unavailable_route(run, node, child["outputs"])
            else:
                observed = route and any(result.get("receipt_kind") == "PROVIDER_OBSERVED"
                                         and result.get("outputs", {}).get("route") == route for result in child["nodes"].values())
                done(run, node, child["outputs"], receipt_kind="PROVIDER_OBSERVED" if observed else None)
        elif child["state"] == "BLOCKED":
            item.update(status="FAILED", detail="子流程阻塞")
        else:
            item.update(status="WAITING", expires_at=next_wake(child))
            return False
    else:
        name = node["capability"]
        spec = registry[name]
        arguments = args_for(node, run)
        if node.get("approval") and run["nodes"][node["approval"]].get("outcome") != "approved":
            raise FabricError("DENIED", "该动作缺少有效审批")
        if node.get("approval") and now >= instant(run["nodes"][node["approval"]]["expires_at"]):
            item.update(status="FAILED", detail="动作审批已到期")
            return True
        if spec["placement"] == "cloud":
            try:
                outputs = capabilities.invoke(name, arguments, run, now)
                if name == "cloud.travel.driving_route@1":
                    route = outputs["route"]
                    if route["status"] == "unavailable":
                        unavailable_route(run, node, outputs)
                    else:
                        done(run, node, outputs, receipt_kind="PROVIDER_OBSERVED")
                else:
                    receipt_kind = outputs.get("kind") if name in {"cloud.shared.confirm@1", "cloud.receipt.record@1"} else None
                    done(run, node, outputs, receipt_kind=receipt_kind)
            except (ValueError, KeyError, TypeError) as error:
                item.update(status="FAILED", detail=str(error))
            return True
        if name not in DEVICE_CAPABILITIES:
            item.update(status="FAILED", detail=f"当前版本未接入能力 {name}。")
            return True
        if name == "local.notice.remind@1" and grants is not None and status != "ACKNOWLEDGED" and (
            name not in grants.get(run["owner"], set())
        ):
            item.update(status="FAILED", detail=NOTICE_CONNECTION_DETAIL)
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


def advance(run, registry, definitions, now=None, *, grants=None):
    if run.get("legacy_route_retired") or run["state"] in {"PAUSED", "CANCELLED", "SUCCEEDED", "REPAIR_PENDING"}:
        return
    now = now or datetime.now(UTC)
    graph = run["graph"]
    while True:
        changed = False
        for node in graph["nodes"]:
            incoming = [edge for edge in graph["edges"] if edge["to"] == node["id"]]
            changed |= step(run, node, registry, definitions, now, incoming, grants)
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
    if run.get("legacy_route_retired") or run["state"] not in {"WAITING", "BLOCKED"}:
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


def device_answer(run, node, actor, outputs, receipt_kind):
    item = run["nodes"][node["id"]]
    if actor not in item.get("subjects", []):
        raise FabricError("DENIED", "不是该节点的执行人", 403)
    if item["status"] not in {"DISPATCHED", "ACKNOWLEDGED"} or instant(item["expires_at"]) <= datetime.now(UTC):
        raise FabricError("STALE_NODE", "设备任务已失效")
    if actor in item["answers"]:
        raise FabricError("STATE_CONFLICT", "该参与者已经提交结果")
    item["answers"][actor] = outputs
    item.setdefault("answer_kinds", {})[actor] = receipt_kind
    record(run, "ASSESSMENT_REPORTED" if receipt_kind == "USER_REPORTED" else "DEVICE_RESULT_RECEIVED",
           node_id=node["id"], receipt_kind=receipt_kind)
    if len(item["answers"]) == len(item["subjects"]):
        summary = {"acceptable": all(value["acceptable"] for value in item["answers"].values())} if node["target"] == "required_devices" else outputs
        kinds = set(item["answer_kinds"].values())
        done(run, node, summary, receipt_kind=next(iter(kinds)) if len(kinds) == 1 else "MIXED_ASSESSMENT")

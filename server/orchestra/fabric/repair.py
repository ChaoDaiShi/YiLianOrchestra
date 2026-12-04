from copy import deepcopy
from uuid import uuid4

from . import engine
from .storage import validate_ports


def preview(state, signal, registry):
    graph = state["graph"]
    affected = {node["id"] for node in graph["nodes"] if set(node.get("impact_keys", [])) & set(signal["impact_keys"])}
    changes = signal.get("inputs", {})
    if changes:
        validate_ports(graph["inputs"], {**state["inputs"], **changes})
        affected.update(
            node["id"] for node in graph["nodes"]
            if _input_names(node) & set(changes)
        )
    while True:
        newer = affected | {e["to"] for e in graph["edges"] if e["from"] in affected}
        if newer == affected:
            break
        affected = newer
    retained = set(state["nodes"]) - affected
    # Acknowledged or observed external writes need reconciliation before
    # the same user intent can be executed by a different graph revision.
    blocked = [
        node["id"] for node in graph["nodes"] if node["id"] in affected
        and node.get("capability")
        and registry[node["capability"]]["effect"] != "read"
        and state["nodes"][node["id"]]["status"] in {"ACKNOWLEDGED", "UNKNOWN", "SUCCEEDED"}
    ]
    approvals = [node["id"] for node in graph["nodes"] if node["id"] in affected and node["kind"] == "approval"]
    value = {
        "preview_id": str(uuid4()), "status": "blocked" if blocked else "ready",
        "base_graph_revision": state["graph_revision"], "affected": sorted(affected),
        "retained": sorted(retained), "required_approvals": approvals, "blocked_nodes": blocked,
    }
    state["previews"][value["preview_id"]] = {**value, "changes": changes}
    engine.record(state, "REPAIR_PREVIEWED", preview_id=value["preview_id"], affected=value["affected"])
    return value


def _input_names(value):
    if isinstance(value, dict):
        if "input" in value:
            return {value["input"]}
        return set().union(*(_input_names(v) for v in value.values()))
    if isinstance(value, list):
        return set().union(*(_input_names(v) for v in value))
    return set()


def apply(state, item, registry):
    if item["status"] != "ready" or item["base_graph_revision"] != state["graph_revision"]:
        raise engine.FabricError("RECOVERY_REQUIRED", "该预览无法安全提交")
    affected = set(item["affected"])
    if not affected:
        raise engine.FabricError("NO_CHANGES", "本次事件未影响活动节点")
    # Recompute the effect barrier at commit in case a device started work
    # while the user was reviewing the preview.
    for node in state["graph"]["nodes"]:
        if node["id"] in affected and node.get("capability"):
            current = state["nodes"][node["id"]]
            if registry[node["capability"]]["effect"] != "read" and (
                current["status"] in {"ACKNOWLEDGED", "UNKNOWN", "SUCCEEDED"} or current.get("dispatches")
            ):
                raise engine.FabricError("RECOVERY_REQUIRED", "受影响的外部动作需要核验")
    before = state["graph_revision"]
    state["graph_revision"] += 1
    state["inputs"].update(deepcopy(item["changes"]))
    for ident in affected:
        state["nodes"][ident] = engine.new_node(state["nodes"][ident]["node_epoch"] + 1)
    state["outputs"] = {}
    state["state"] = "RUNNING"
    item["status"] = "applied"
    engine.record(state, "GRAPH_REPAIRED", base_graph_revision=before, affected=item["affected"], retained=item["retained"])

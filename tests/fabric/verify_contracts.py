"""Static acceptance for the proposed Fabric 1.0 contracts. No runtime is started."""
from collections import Counter, defaultdict, deque
from copy import deepcopy
from datetime import datetime
from json import loads
from pathlib import Path
from re import findall

from jsonschema import Draft202012Validator, FormatChecker
from jsonschema.exceptions import ValidationError
from openapi_spec_validator import validate as validate_openapi


ROOT = Path(__file__).resolve().parents[2] / "contracts" / "fabric"
EXAMPLES = ROOT / "examples"


def load(path):
    return loads(path.read_text(encoding="utf-8"))


def validator(path):
    schema = load(path)
    Draft202012Validator.check_schema(schema)
    return Draft202012Validator(schema, format_checker=FormatChecker())


class ContractError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise ContractError(message)


def reachable(entry, edges, *, skip_node=None, skip_gate=None):
    children = defaultdict(list)
    for edge in edges:
        if (edge["from"], edge.get("case")) != skip_gate:
            children[edge["from"]].append(edge["to"])
    seen = set()
    todo = [entry]
    while todo:
        node = todo.pop()
        if node != skip_node and node not in seen:
            seen.add(node)
            todo.extend(children[node])
    return seen


def is_literal(value, expected):
    python_types = {
        "text": str, "timestamp": str, "reference": str, "integer": int,
        "boolean": bool, "object": dict, "array": list,
    }
    if type(value) is not python_types[expected]:
        return False
    if expected == "timestamp":
        try:
            return datetime.fromisoformat(value).utcoffset() is not None and "T" in value
        except ValueError:
            return False
    return expected != "reference" or bool(value.strip())


def shared(port_type):
    return {"type": port_type, "visibility": "shared"}


def validate_flow(flow, definitions, registry):
    nodes = {node["id"]: node for node in flow["nodes"]}
    entry, edges = flow["entry"], flow["edges"]
    require(len(nodes) == len(flow["nodes"]), "duplicate node id")
    require(entry in nodes, "unknown entry")
    require(all(e["from"] in nodes and e["to"] in nodes for e in edges), "unknown edge endpoint")
    incoming = Counter(edge["to"] for edge in edges)
    require(incoming[entry] == 0, "entry has an incoming edge")
    require(reachable(entry, edges) == set(nodes), "unreachable node")
    successors = defaultdict(list)
    for edge in edges:
        successors[edge["from"]].append(edge)
    remaining = incoming.copy()
    ordered = []
    queue = deque([entry])
    while queue:
        current = queue.popleft()
        ordered.append(current)
        for edge in successors[current]:
            successor = edge["to"]
            remaining[successor] -= 1
            if remaining[successor] == 0:
                queue.append(successor)
    require(len(ordered) == len(nodes), "dependency cycle")
    is_shared = flow["authority"] == "shared"
    if is_shared:
        require(all(p["visibility"] == "shared" for p in flow["inputs"].values()), "private input in shared flow")

    sinks = set(nodes) - {edge["from"] for edge in edges}
    outputs = {}
    bypass = {}

    def dominates(provider, consumer):
        if provider not in bypass:
            bypass[provider] = reachable(entry, edges, skip_node=provider)
        return consumer not in bypass[provider] and provider != consumer

    def binding_info(binding, consumer, expected=None):
        if "literal" in binding:
            value = binding["literal"]
            inferred = {str: "text", int: "integer", bool: "boolean"}.get(type(value))
            value_type = expected["type"] if expected else inferred
            require(value_type is not None and is_literal(value, value_type), f"{consumer} literal type")
            info = shared(value_type)
        elif "input" in binding:
            info = flow["inputs"].get(binding["input"])
            require(info is not None, f"{consumer} references unknown input")
        else:
            origin = binding["node_output"]
            provider = origin["node"]
            info = outputs.get(provider, {}).get(origin["port"])
            require(info is not None, f"{consumer} references unknown or future output")
            consumers = [consumer] if consumer in nodes else sinks
            require(all(dominates(provider, d) or (d == provider and consumer not in nodes) for d in consumers),
                    f"{consumer} needs output on every control path")
        if expected:
            require(info["type"] == expected["type"], f"{consumer} port type mismatch")
            require(expected["visibility"] != "shared" or info["visibility"] == "shared",
                    f"{consumer} attempts to share private data")
        return info

    def validate_args(node, expected):
        require(set(expected) == set(node["args"]), f"{node['id']} has unexpected or missing arguments")
        for key, spec in expected.items():
            binding_info(node["args"][key], node["id"], spec)

    for ident in ordered:
        node = nodes[ident]
        kind = node["kind"]
        require(incoming[ident] <= 1 or kind == "join", f"{ident} needs a join before merging paths")
        cases = [edge.get("case") for edge in successors[ident]]
        if kind == "branch":
            selected = binding_info(node["select"], ident)
            names = [case["name"] for case in node["cases"]] + [node["default_case"]]
            values = [(type(case["equals"]), case["equals"]) for case in node["cases"]]
            require(len(names) == len(set(names)) and len(values) == len(set(values)), f"{ident} duplicate case")
            require(set(cases) == set(names), f"{ident} incomplete guards")
            require(selected["type"] in {"text", "integer", "boolean"}
                    and all(is_literal(v, selected["type"]) for _, v in values), f"{ident} case type")
            require(not is_shared or selected["visibility"] == "shared", "private branch leaks through shared control flow")
        elif kind == "approval":
            require(set(cases) == {"approved", "rejected"}, f"{ident} needs both approval outcomes")
            require(all(target in nodes and nodes[target]["kind"] == "call"
                        and nodes[target].get("approval") == ident for target in node["targets"]),
                    f"{ident} has an invalid target")
            require(is_shared or node["subject"] == "owner", "local flow cannot request shared group approval")
            binding_info(node["expires_at"], ident, shared("timestamp"))
        else:
            require(all(case is None for case in cases), f"{ident} cannot generate edge guards")

        if kind == "call":
            spec = registry.get(node["capability"])
            require(spec is not None, f"{ident} capability is not registered")
            require(node["target"] in spec["targets"], f"{ident} incorrect executor")
            require(is_shared or spec["placement"] == "local", f"{ident} crosses a local authority boundary")
            require(not spec.get("personal_only") or flow["authority"] == "personal",
                    f"{ident} capability requires personal authority")
            require(node["target"] != "required_devices" or spec.get("aggregation"), f"{ident} needs an aggregation")
            validate_args(node, spec["inputs"])
            gate = node.get("approval")
            require(spec["risk"] != "L2" or gate is not None, f"{ident} requires an approval")
            if gate is not None:
                require(gate in nodes and nodes[gate]["kind"] == "approval"
                        and ident in nodes[gate]["targets"], f"{ident} approval does not authorize this node")
                require(ident not in reachable(entry, edges, skip_gate=(gate, "approved")),
                        f"{ident} bypasses its approval")
            require(spec["effect"] != "reconcile" or node.get("retry", {}).get("max_attempts", 1) == 1,
                    f"{ident} may not repeat an unknown external effect")
            require(not is_shared or all(p["visibility"] == "shared" for p in spec["outputs"].values()),
                    f"{ident} could publish private outputs")
            outputs[ident] = spec["outputs"]
        elif kind == "subflow":
            definition = node["definition"]
            child = definitions.get((definition["id"], definition["version"]))
            require(child is not None and child["authority"] == flow["authority"], f"{ident} invalid subflow")
            validate_args(node, child["inputs"])
            outputs[ident] = child["outputs"]
        elif kind == "join":
            require(incoming[ident] >= 2, f"{ident} lacks multiple incoming paths")
            outputs[ident] = {"results": {"type": "object", "visibility": "shared" if is_shared else "private"}}
        elif kind == "wait":
            if node["mode"] == "until":
                binding_info(node["until"], ident, shared("timestamp"))
            else:
                binding_info(node["correlation"], ident, shared("reference"))
                binding_info(node["expires_at"], ident, shared("timestamp"))
                outputs[ident] = {"event_ref": shared("reference")}

    for name, port in flow["outputs"].items():
        require(not is_shared or port["visibility"] == "shared", f"{name} private output in shared flow")
        binding_info(port["source"], f"flow output {name}", port)


def subflow_depth(definitions, key, ancestry=()):
    require(key not in ancestry, "recursive template")
    depth = len(ancestry) + 1
    require(depth <= 3, "subflow depth exceeds three levels with the root")
    for node in definitions[key]["nodes"]:
        if node["kind"] == "subflow":
            definition = node["definition"]
            child = (definition["id"], definition["version"])
            require(child in definitions, "missing pinned template")
            subflow_depth(definitions, child, (*ancestry, key))


def reject(name, flow, validate):
    try:
        validate(flow)
    except (ValidationError, ContractError):
        print(f"PASS rejects {name}")
    else:
        raise AssertionError(f"invalid fixture accepted: {name}")


def check_action_states():
    action_check = validator(ROOT / "action-state.schema.json")
    android_source = ROOT.parents[1] / "android/app/src/main/java/com/yilian/orchestra/PersonalFabric.kt"
    source = android_source.read_text(encoding="utf-8")

    def enum_values(name):
        body, = findall(rf"enum class {name}\s*\{{([^}}]+)\}}", source)
        return {value.strip() for value in body.split(",") if value.strip()}

    properties = action_check.schema["properties"]
    require(enum_values("FabricActionPhase") == set(properties["phase"]["enum"]), "Android action phases differ")
    require(enum_values("PersonalFabricReceiptKind") == set(properties["receipt_kind"]["enum"]) - {"DEVICE_OBSERVED"},
            "Android personal receipt types differ")
    for phase, receipt in (("ACKNOWLEDGED", "SYSTEM_ACCEPTED"), ("VERIFIED", "LOCAL_STATE_VERIFIED"),
                           ("VERIFIED", "BRIDGE_ARTIFACT_VERIFIED"), ("VERIFIED", "DEVICE_OBSERVED"),
                           ("REVERTED", "LOCAL_STATE_VERIFIED"), ("PLAN_CHANGED", "LOCAL_STATE_VERIFIED")):
        action_check.validate({"phase": phase, "receipt_kind": receipt})
    reject("system acceptance marked verified", {"phase": "VERIFIED", "receipt_kind": "SYSTEM_ACCEPTED"}, action_check.validate)
    reject("bridge artifact claimed while scheduled", {"phase": "SCHEDULED", "receipt_kind": "BRIDGE_ARTIFACT_VERIFIED"},
           action_check.validate)
    print("PASS shared action states and receipts")


def main():
    api_path = ROOT / "api-draft.openapi.json"
    api = load(api_path)
    validate_openapi(api, base_uri=api_path.as_uri())
    sdd = (ROOT.parents[1] / "docs" / "SDD-v1.0.md").read_text(encoding="utf-8")
    documented = set(findall(r"`(GET|POST) (/v1/[^`]+)`", sdd))
    declared = {(method.upper(), path) for path, methods in api["paths"].items() for method in methods}
    require(documented == declared and len(declared) == 17, "SDD and OpenAPI operation lists differ")
    print(f"PASS OpenAPI with {len(declared)} documented operations")
    check_action_states()

    workflow_check = validator(ROOT / "workflow.schema.json")
    wire_check = validator(ROOT / "node-message.schema.json")
    registry = load(ROOT / "capabilities.v1.json")["capabilities"]
    shared_examples = sorted(EXAMPLES.glob("0*-*.json"))
    personal_examples = sorted((ROOT / "personal").glob("*.json"))
    flows = [load(path) for path in [*shared_examples, *personal_examples]]
    definitions = {(flow["id"], flow["definition_version"]): flow for flow in flows}
    require(len(shared_examples) == 10 and len(personal_examples) == 3 and len(definitions) == len(flows),
            "expected ten existing and three distinct personal definitions")
    for path in personal_examples:
        flow = load(path)
        require(flow["authority"] == "personal" and flow["entry"] == "approve", "personal effect must start on approval")
        for node in flow["nodes"]:
            if node["kind"] == "call":
                require(registry[node["capability"]].get("personal_only") and node.get("approval") == "approve",
                        "expected a private device effect behind approval")
    route_ports = registry["cloud.travel.driving_route@1"]["outputs"]
    require(set(route_ports) == {"route"}, "road lookup may not provide action timing")
    for key in (("spending.compare", 2), ("travel.routes", 2)):
        require(any(node.get("capability") == "cloud.travel.driving_route@1" for node in definitions[key]["nodes"]),
                f"{key} must query road data")
    require(definitions[("travel.weekend", 2)]["nodes"][0]["definition"] == {"id": "travel.routes", "version": 2},
            "travel itinerary must use the road lookup subflow")
    def check(flow):
        workflow_check.validate(flow)
        validate_flow(flow, definitions, registry)

    for flow in flows:
        check(flow)
        subflow_depth(definitions, (flow["id"], flow["definition_version"]))
        print(f"PASS workflow {flow['id']}@{flow['definition_version']}")

    messages = load(EXAMPLES / "node-messages.json")
    for message in messages:
        wire_check.validate(message)
        require(message["execution_key"] == messages[0]["execution_key"], "wire example key changed")
    print(f"PASS {len(messages)} node messages")

    invalid = deepcopy(flows[3])
    invalid["edges"].append({"from": "done", "to": "check"})
    reject("cycle", invalid, check)

    invalid = deepcopy(flows[3])
    next(node for node in invalid["nodes"] if node["id"] == "share").pop("approval")
    reject("missing L2 approval", invalid, check)

    invalid = deepcopy(flows[3])
    invalid["nodes"].append({"id": "bypass", "kind": "join", "policy": "all_active"})
    next(e for e in invalid["edges"] if e["from"] == "approve" and e.get("case") == "approved")["to"] = "bypass"
    invalid["edges"].extend([{"from": "check", "to": "bypass", "case": "workable"}, {"from": "bypass", "to": "share"}])
    reject("approval bypass", invalid, check)

    invalid = deepcopy(flows[3])
    invalid["inputs"]["activity_ref"]["visibility"] = "private"
    reject("private value in shared definition", invalid, check)

    invalid = deepcopy(flows[1])
    invalid["nodes"][-1]["args"]["budget_minor"] = {"literal": "one"}
    reject("incorrect input type", invalid, check)

    invalid = deepcopy(flows[4])
    invalid["nodes"][0]["definition"]["version"] = 99
    reject("unpublished subflow version", invalid, check)

    invalid = deepcopy(flows[4])
    invalid["nodes"][0]["definition"]["id"] = invalid["id"]
    recursive = {**definitions, (invalid["id"], 1): invalid}
    try:
        subflow_depth(recursive, (invalid["id"], 1))
    except ContractError:
        print("PASS rejects recursive subflow")
    else:
        raise AssertionError("recursive subflow accepted")

    payload = deepcopy(messages[0])
    payload["unexpected"] = "reject"
    try:
        wire_check.validate(payload)
    except ValidationError:
        print("PASS rejects unknown wire field")
    else:
        raise AssertionError("unknown wire field accepted")


if __name__ == "__main__":
    main()

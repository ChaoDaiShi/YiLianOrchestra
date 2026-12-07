"""Check checked-in API operations and JSON schemas in CI."""

import json
import re
from pathlib import Path

from jsonschema.validators import validator_for
from openapi_spec_validator import validate

from orchestra.api import create_app


CONTRACTS = Path(__file__).resolve().parents[2] / "contracts"
HTTP_METHODS = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def operations(spec):
    return {
        (method.upper(), re.sub(r"\{[^}]+\}", "{}", path))
        for path, path_item in spec["paths"].items()
        for method in path_item.keys() & HTTP_METHODS
    }


def main():
    runtime = create_app().openapi()
    validate(runtime)
    runtime_operations = operations(runtime)
    for path in sorted(CONTRACTS.rglob("*openapi.json")):
        spec = load_json(path)
        validate(spec, base_uri=path.as_uri())
        missing = operations(spec) - runtime_operations
        if missing:
            methods_and_paths = ", ".join(f"{method} {route}" for method, route in sorted(missing))
            raise ValueError(f"{path.relative_to(CONTRACTS)}: missing server operations: {methods_and_paths}")
        print(f"PASS OpenAPI {path.relative_to(CONTRACTS)}")

    for path in sorted(CONTRACTS.rglob("*.schema.json")):
        schema = load_json(path)
        validator_for(schema, default=None).check_schema(schema)
        print(f"PASS JSON Schema {path.relative_to(CONTRACTS)}")


if __name__ == "__main__":
    main()

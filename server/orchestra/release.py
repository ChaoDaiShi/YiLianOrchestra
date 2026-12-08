"""Build metadata shared by the deployed API and its clients."""

from json import loads
from os import environ
from pathlib import Path


MANIFEST = Path(environ.get("ORCHESTRA_RELEASE_MANIFEST", Path(__file__).resolve().parents[2] / "contracts/product-release.json"))
RELEASE = loads(MANIFEST.read_text(encoding="utf-8"))
VERSION = RELEASE["version"]
PROTOCOL = RELEASE["protocol"]
PROTOCOL_HEADER = "X-Orchestra-Protocol"
SUPPORTED_PROTOCOLS = {str(version) for version in range(PROTOCOL["min"], PROTOCOL["max"] + 1)}

"""Checks every schema is valid JSON Schema 2020-12, and every example against the schema its "$schema" names.

Run: python3 scripts/check.py (needs the jsonschema package, 4.18 or later).
"""
import json
import pathlib
import sys

from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource

ROOT = pathlib.Path(__file__).resolve().parent.parent
BASE = "https://github.com/jacobtabak/couchdog-source-protocol/schemas/v1/"

schemas = {p.name: json.loads(p.read_text(encoding="utf-8")) for p in sorted((ROOT / "schemas").glob("*.json"))}
registry = Registry().with_resources((BASE + name, Resource.from_contents(doc)) for name, doc in schemas.items())

failures = 0
for name, doc in schemas.items():
    Draft202012Validator.check_schema(doc)
    print(f"schema ok: {name}")

for path in sorted((ROOT / "examples").glob("*.json")):
    example = json.loads(path.read_text(encoding="utf-8"))
    target = example.pop("$schema")
    file, _, pointer = target.partition("#")
    schema = {"$ref": BASE + file + ("#" + pointer if pointer else "")}
    validator = Draft202012Validator(schema, registry=registry, format_checker=FormatChecker())
    errors = sorted(validator.iter_errors(example), key=lambda e: list(e.path))
    for error in errors:
        print(f"FAIL {path.name} at {'/'.join(map(str, error.path)) or '(root)'}: {error.message}")
    failures += len(errors)
    if not errors:
        print(f"example ok: {path.name} ({target})")

sys.exit(1 if failures else 0)

"""Checks the schemas and examples.

- every schema is valid JSON Schema 2020-12;
- every file in examples/ is valid against the schema its "$schema" names;
- every file in examples/invalid/ is refused by it (what the spec forbids stays forbidden).

Formats (date-time, date, uri) are checked, and the run fails if the packages that check them are missing.
Run: pip install "jsonschema[format-nongpl]>=4.18", then python3 scripts/check.py.
"""
import json
import pathlib
import sys

from jsonschema import Draft202012Validator
from referencing import Registry, Resource

ROOT = pathlib.Path(__file__).resolve().parent.parent
BASE = "https://github.com/couchdog-tv/couchdog-source-protocol/schemas/v1/"
FORMATS = Draft202012Validator.FORMAT_CHECKER

# Without rfc3339-validator and friends, jsonschema silently skips formats: refuse to run blind.
for kind, wrong in (("date-time", "yesterday"), ("date", "13/12/2026"), ("uri", "not a uri")):
    if FORMATS.conforms(wrong, kind):
        sys.exit(f"format '{kind}' isn't being checked: pip install \"jsonschema[format-nongpl]>=4.18\"")

schemas = {p.name: json.loads(p.read_text(encoding="utf-8")) for p in sorted((ROOT / "schemas").glob("*.json"))}
registry = Registry().with_resources((BASE + name, Resource.from_contents(doc)) for name, doc in schemas.items())
for name, doc in schemas.items():
    Draft202012Validator.check_schema(doc)
    print(f"schema ok: {name}")


def errors_for(path):
    example = json.loads(path.read_text(encoding="utf-8"))
    target = example.pop("$schema")
    file, _, pointer = target.partition("#")
    schema = {"$ref": BASE + file + ("#" + pointer if pointer else "")}
    validator = Draft202012Validator(schema, registry=registry, format_checker=FORMATS)
    return target, sorted(validator.iter_errors(example), key=lambda e: list(e.path))


failures = 0
for path in sorted((ROOT / "examples").glob("*.json")):
    target, errors = errors_for(path)
    for error in errors:
        print(f"FAIL {path.name} at {'/'.join(map(str, error.path)) or '(root)'}: {error.message}")
    failures += len(errors)
    if not errors:
        print(f"valid as it should be: {path.name} ({target})")

for path in sorted((ROOT / "examples" / "invalid").glob("*.json")):
    target, errors = errors_for(path)
    if errors:
        print(f"refused as it should be: invalid/{path.name}")
    else:
        print(f"FAIL invalid/{path.name} was accepted by {target}")
        failures += 1

sys.exit(1 if failures else 0)

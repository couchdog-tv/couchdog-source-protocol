# Couchdog source protocol

How Couchdog talks to **connectors**. A connector is a program at its own address that gives Couchdog one or more
**sources**: anything that can bring a title to a household, such as one that brings files into the library or a
service that already has the title. Couchdog knows sources only through this protocol, and never asks which program is
behind one: it goes by what the source says it can do.

This repository holds:
- `SPEC.md`: the protocol, version 1.
- `schemas/`: JSON Schemas for everything sent either way.
- `examples/`: example messages, checked against the schemas by `scripts/check.py` (CI runs it on every pull
  request: `pip install "jsonschema>=4.18"`, then `python3 scripts/check.py`).
- later, the **conformance kit**: tests any source can run against itself, with a stand-in Couchdog to take its
  events.

It's MIT licensed, so a source can be under any licence, closed ones included.

The design and why it's shaped this way: `docs/sources.md`, section 5, in Couchdog's repository.

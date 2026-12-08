#!/usr/bin/env python3
"""Build feat/base initial effective constraint registry from OpenSpec, CONTRIBUTING, and stand-dev merge-pipeline."""
import json
import os
import pathlib
import re
import sys


def parse_spec_ids(spec_path: pathlib.Path):
    reqs = {}
    if not spec_path.is_file():
        return reqs
    current_req = None
    for line in spec_path.read_text(encoding="utf-8", errors="replace").splitlines():
        m_req = re.match(r"^###\s+Requirement:\s+\[([^\]]+)\]\s*(.*)$", line.strip())
        if m_req:
            current_req = m_req.group(1).strip()
            reqs[current_req] = {"title": m_req.group(2).strip(), "scenarios": {}}
            continue
        m_scn = re.match(r"^####\s+Scenario:\s+\[([^\]]+)\]\s*(.*)$", line.strip())
        if m_scn and current_req:
            scn_id = m_scn.group(1).strip()
            reqs[current_req]["scenarios"][scn_id] = m_scn.group(2).strip()
    return reqs


def collect_constraints(repo_root: pathlib.Path):
    constraints = []
    seen_keys = set()

    def add_entry(entry):
        key = (entry["id"], entry["openSpecSource"])
        if key in seen_keys:
            return
        seen_keys.add(key)
        constraints.append(entry)

    # 1. Core OpenSpec specs (openspec/specs/*/spec.md)
    specs_dir = repo_root / "openspec" / "specs"
    spec_index = {}
    if specs_dir.is_dir():
        for spec_file in sorted(specs_dir.glob("*/spec.md")):
            rel = spec_file.relative_to(repo_root).as_posix()
            parsed = parse_spec_ids(spec_file)
            spec_index[rel] = parsed

    # 2. Active OpenSpec changes trace.json (excluding archive/)
    changes_dir = repo_root / "openspec" / "changes"
    if changes_dir.is_dir():
        for trace_file in sorted(changes_dir.rglob("trace.json")):
            if "archive" in trace_file.parts:
                continue
            change_name = trace_file.parent.name
            try:
                data = json.loads(trace_file.read_text(encoding="utf-8"))
            except Exception as exc:
                print(f"WARN: failed to parse {trace_file}: {exc}", file=sys.stderr)
                continue
            spec_files = sorted((trace_file.parent / "specs").rglob("spec.md")) if (trace_file.parent / "specs").is_dir() else []
            spec_rel = spec_files[0].relative_to(repo_root).as_posix() if spec_files else trace_file.relative_to(repo_root).as_posix()
            for idx, m in enumerate(data.get("mappings", [])):
                req_id = str(m.get("requirement") or f"{change_name}-REQ-{idx+1}").strip()
                scn_id = str(m.get("scenario") or f"{req_id}-SCN").strip()
                cid = scn_id if scn_id != req_id else req_id
                if any(c["id"] == cid for c in constraints):
                    cid = f"{change_name}:{cid}"
                tests = m.get("tests") or []
                selectors = [
                    {"path": str(t.get("path", "")).strip(), "name": str(t.get("name", "")).strip()}
                    for t in tests
                    if isinstance(t, dict) and str(t.get("path", "")).strip()
                ]
                has_exec = len(selectors) > 0
                add_entry({
                    "id": cid,
                    "requirementId": req_id,
                    "scenarioId": scn_id,
                    "change": change_name,
                    "openSpecSource": spec_rel,
                    "traceSource": trace_file.relative_to(repo_root).as_posix(),
                    "testSelectors": selectors,
                    "verificationMode": "automated" if has_exec else "manual_acceptance",
                    "verifiable": has_exec,
                    "status": "registered" if has_exec else "manual_review_required",
                    "required": has_exec,
                    "retiredBySpec": None,
                })

    # 3. Ensure openspec/specs/ scenarios not yet in active trace.json are registered
    for spec_rel, reqs in sorted(spec_index.items()):
        for req_id, info in sorted(reqs.items()):
            for scn_id, scn_title in sorted(info["scenarios"].items()):
                if not any(c["scenarioId"] == scn_id or c["id"] == scn_id for c in constraints):
                    add_entry({
                        "id": scn_id,
                        "requirementId": req_id,
                        "scenarioId": scn_id,
                        "change": pathlib.Path(spec_rel).parent.name,
                        "openSpecSource": spec_rel,
                        "traceSource": None,
                        "testSelectors": [],
                        "verificationMode": "manual_acceptance",
                        "verifiable": False,
                        "status": "manual_review_required",
                        "required": False,
                        "retiredBySpec": None,
                    })

    # 4. Authoritative repo & plugin governance constraints (CONTRIBUTING.zh-CN.md & stand-dev merge-pipeline.md)
    contrib_file = repo_root / "CONTRIBUTING.zh-CN.md"
    if contrib_file.is_file():
        add_entry({
            "id": "CONTRIB-WT-LIFECYCLE-01",
            "requirementId": "CONTRIB-WT-LIFECYCLE",
            "scenarioId": "CONTRIB-WT-LIFECYCLE-01",
            "change": "contributing-zh-cn",
            "openSpecSource": "CONTRIBUTING.zh-CN.md#工作树生命周期",
            "traceSource": None,
            "testSelectors": [
                {"path": "scripts/tests/test_stand_wt.py", "name": "test_lifecycle_and_delivery"},
                {"path": "scripts/tests/check-worktree-cleanup.test.mjs", "name": "merge-sink reclaims the tree without --force, checks three preconditions and keeps the branch"},
            ],
            "verificationMode": "automated",
            "verifiable": True,
            "status": "registered",
            "required": True,
            "retiredBySpec": None,
        })
        add_entry({
            "id": "CONTRIB-TIERED-FULLGATE-01",
            "requirementId": "CONTRIB-TIERED-GATES",
            "scenarioId": "CONTRIB-TIERED-FULLGATE-01",
            "change": "contributing-zh-cn",
            "openSpecSource": "CONTRIBUTING.zh-CN.md#分级测试门槛",
            "traceSource": None,
            "testSelectors": [],
            "verificationMode": "manual_acceptance",
            "verifiable": False,
            "status": "manual_review_required",
            "required": False,
            "retiredBySpec": None,
        })

    stand_data_candidates = [
        pathlib.Path(os.environ.get("STAND_DATA_ROOT", "")),
        pathlib.Path.home() / ".stand",
        pathlib.Path("D:/stand-data"),
    ]
    merge_pipeline_path = None
    for root in stand_data_candidates:
        if not str(root):
            continue
        p = root / "plugins" / "stand-dev" / "skills" / "stand-dev" / "references" / "engine" / "merge-pipeline.md"
        if p.is_file():
            merge_pipeline_path = p
            break
    add_entry({
        "id": "STAND-DEV-MERGE-GATE-01",
        "requirementId": "STAND-DEV-MERGE-PIPELINE",
        "scenarioId": "STAND-DEV-MERGE-GATE-01",
        "change": "stand-dev-merge-pipeline",
        "openSpecSource": str(merge_pipeline_path) if merge_pipeline_path else "plugins/stand-dev/skills/stand-dev/references/engine/merge-pipeline.md",
        "traceSource": None,
        "testSelectors": [
            {"path": "src/test/scala/nebflow/core/project/DeliveryMergeCoordinatorSpec.scala", "name": "strict gate blocks candidate failure and halts on baseline red incident without silent exemption"},
        ],
        "verificationMode": "automated",
        "verifiable": True,
        "status": "registered",
        "required": True,
        "retiredBySpec": None,
    })

    automated = [c for c in constraints if c["verifiable"]]
    manual = [c for c in constraints if not c["verifiable"]]
    return {
        "version": 1,
        "baselineRef": "refs/heads/feat/base",
        "summary": {
            "totalConstraints": len(constraints),
            "automatedCount": len(automated),
            "manualAcceptanceCount": len(manual),
        },
        "constraints": constraints,
    }


def main():
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    out_path = repo_root / "openspec" / "constraint-registry.json"
    registry = collect_constraints(repo_root)
    out_path.write_text(json.dumps(registry, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    s = registry["summary"]
    print(f"Wrote {out_path}: total={s['totalConstraints']} automated={s['automatedCount']} manual_acceptance={s['manualAcceptanceCount']}")


if __name__ == "__main__":
    main()

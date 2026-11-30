#!/usr/bin/env python3
"""
Phase 0: Flash Studio Desktop G-Code Analyzer for FlashForge Creator 5
Extracts metadata headers, thumbnails, Start G-code, End G-code, and T0-T3 toolchange sequences
so we can build accurate, safe CuraEngine definitions for the Creator 5.

Usage:
  python3 gcode_analyzer.py /path/to/creator5_sample.gcode [--out report.json]
"""

import argparse
import json
import os
import re
import sys
from typing import Dict, List


TOOL_RE = re.compile(r"^\s*(T[0-3])\b")
THUMB_BEGIN_RE = re.compile(r"^;\s*thumbnail(?:_JPG|_QOI)?\s+begin\s+(.*)", re.IGNORECASE)
THUMB_END_RE = re.compile(r"^;\s*thumbnail(?:_JPG|_QOI)?\s+end", re.IGNORECASE)
LAYER_CHANGE_RE = re.compile(r"^;\s*(?:LAYER_CHANGE|LAYER:0|BEFORE_LAYER_CHANGE)\b", re.IGNORECASE)
END_MARKER_RE = re.compile(r"^;\s*(?:EXECUTABLE_BLOCK_END|END_GCODE|MACHINE_END_GCODE|end of print)", re.IGNORECASE)


def analyze_gcode(filepath: str, context_lines: int = 12) -> Dict:
    with open(filepath, "r", encoding="utf-8", errors="replace") as f:
        lines = [line.rstrip("\r\n") for line in f]

    header_comments: List[str] = []
    thumbnails: List[Dict] = []
    in_thumb = False
    current_thumb = None

    first_layer_idx = None
    end_start_idx = None
    toolchanges: List[Dict] = []
    seen_tools = set()

    for idx, line in enumerate(lines):
        m_tb = THUMB_BEGIN_RE.match(line)
        if m_tb:
            in_thumb = True
            current_thumb = {"spec": m_tb.group(1).strip(), "start_line": idx + 1, "encoded_lines": 0}
            continue
        if in_thumb:
            if THUMB_END_RE.match(line):
                in_thumb = False
                current_thumb["end_line"] = idx + 1
                thumbnails.append(current_thumb)
                current_thumb = None
            else:
                current_thumb["encoded_lines"] += 1
            continue

        if first_layer_idx is None:
            if line.startswith(";"):
                if len(header_comments) < 120:
                    header_comments.append(line)
            if LAYER_CHANGE_RE.match(line):
                first_layer_idx = idx

        if END_MARKER_RE.match(line):
            end_start_idx = idx

        m_tool = TOOL_RE.match(line)
        if m_tool:
            tool = m_tool.group(1)
            seen_tools.add(tool)
            if len(toolchanges) < 12:
                start = max(0, idx - context_lines)
                end = min(len(lines), idx + context_lines + 1)
                toolchanges.append({
                    "tool": tool,
                    "line": idx + 1,
                    "context": lines[start:end],
                })

    # Fallback heuristics if standard markers aren't present
    if first_layer_idx is None:
        for idx, line in enumerate(lines):
            if re.match(r"^\s*G1\s+.*E[0-9]", line):
                first_layer_idx = idx
                break

    start_gcode = []
    if first_layer_idx is not None:
        # Strip thumbnail blocks from start_gcode preview
        skip = False
        for line in lines[:first_layer_idx]:
            if THUMB_BEGIN_RE.match(line):
                skip = True
                continue
            if skip:
                if THUMB_END_RE.match(line):
                    skip = False
                continue
            if line.strip() and not line.strip().startswith(";"):
                start_gcode.append(line)
            elif any(k in line.upper() for k in ("START", "TOOL", "TEMP", "LEVEL", "BED", "NOZZLE")):
                start_gcode.append(line)

    if end_start_idx is None:
        end_start_idx = max(0, len(lines) - 120)
    end_gcode = [l for l in lines[end_start_idx:] if l.strip() and not l.strip().startswith(";")]

    # Collect trailing slicer config comments (Orca/Flash Studio puts config at EOF)
    trailing_config = []
    for line in lines[-250:]:
        if line.startswith(";") and "=" in line:
            trailing_config.append(line)

    return {
        "file": os.path.basename(filepath),
        "total_lines": len(lines),
        "size_bytes": os.path.getsize(filepath),
        "tools_used": sorted(seen_tools),
        "thumbnails": thumbnails,
        "header_comments_sample": header_comments[:40],
        "start_gcode_lines": start_gcode[:120],
        "toolchange_samples": toolchanges,
        "end_gcode_lines": end_gcode[:120],
        "trailing_config_sample": trailing_config[:60],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Analyze Flash Studio Desktop G-code for Creator 5")
    parser.add_argument("gcode_file", help="Path to reference .gcode file")
    parser.add_argument("--out", help="Optional JSON output path")
    args = parser.parse_args()

    if not os.path.isfile(args.gcode_file):
        print(f"Error: file not found: {args.gcode_file}", file=sys.stderr)
        return 1

    report = analyze_gcode(args.gcode_file)

    print(f"=== Creator 5 G-Code Analysis: {report['file']} ===")
    print(f"Size       : {report['size_bytes']:,} bytes ({report['total_lines']:,} lines)")
    print(f"Tools used : {', '.join(report['tools_used']) or 'none detected'}")
    print(f"Thumbnails : {len(report['thumbnails'])}")
    for t in report["thumbnails"]:
        print(f"  - {t['spec']} (lines {t['start_line']}..{t['end_line']})")

    print(f"\nStart G-code ({len(report['start_gcode_lines'])} lines extracted):")
    for line in report["start_gcode_lines"][:30]:
        print(f"  {line}")
    if len(report["start_gcode_lines"]) > 30:
        print("  ... (truncated, see --out JSON for full list)")

    print(f"\nToolchange samples captured: {len(report['toolchange_samples'])}")
    for tc in report["toolchange_samples"][:3]:
        print(f"  [{tc['tool']} @ line {tc['line']}]")
        for ctx in tc["context"]:
            print(f"    {ctx}")

    print(f"\nEnd G-code ({len(report['end_gcode_lines'])} lines extracted):")
    for line in report["end_gcode_lines"][:25]:
        print(f"  {line}")

    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            json.dump(report, f, indent=2)
        print(f"\nSaved full report to {args.out}")

    return 0


if __name__ == "__main__":
    sys.exit(main())


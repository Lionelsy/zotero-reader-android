#!/usr/bin/env python3
"""Strict release version consistency checks (no third-party dependencies).

The release workflow and its fixture tests use two fail-closed checks:

  tag       the tag name, with its one leading "v" removed, must equal the unique
            versionName in version.properties;
  artifact  every element in app/build/outputs/apk/release/output-metadata.json must
            carry the same versionName and versionCode as version.properties.

version.properties is parsed as Java properties (comments, key/value separators and escapes)
instead of the old ``sed | head -n 1`` pipeline. Duplicate versionName or versionCode keys are
rejected: Gradle's java.util.Properties keeps the last duplicate while a first-line reader keeps
the first, so duplicates must never reach a release build. Empty or invalid values fail closed.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

MAX_VERSION_CODE = 2_147_483_647
VERSION_NAME_PATTERN = re.compile(
    r"^\d{1,6}\.\d{1,6}\.\d{1,6}(?:-(?:alpha|beta|rc)\.\d{1,9})?$"
)
VERSION_CODE_PATTERN = re.compile(r"^[1-9]\d*$")
REQUIRED_KEYS = ("versionName", "versionCode")


class VersionCheckError(Exception):
    """A value or input that must make the release gate fail closed."""


def _logical_lines(text: str) -> list[tuple[int, str]]:
    """Java-properties logical lines: skip blank/comment lines and join odd-backslash continuations."""
    physical = text.splitlines()
    logical: list[tuple[int, str]] = []
    index = 0
    while index < len(physical):
        start_line = index + 1
        stripped = physical[index].lstrip(" \t\f")
        index += 1
        if stripped == "" or stripped[0] in "#!":
            continue
        line = stripped
        while True:
            trailing_backslashes = 0
            for char in reversed(line):
                if char == "\\":
                    trailing_backslashes += 1
                else:
                    break
            if trailing_backslashes % 2 == 0 or index >= len(physical):
                break
            line = line[:-1] + physical[index].lstrip(" \t\f")
            index += 1
        logical.append((start_line, line))
    return logical


def _unescape(text: str) -> str:
    out: list[str] = []
    index = 0
    while index < len(text):
        char = text[index]
        if char != "\\":
            out.append(char)
            index += 1
            continue
        index += 1
        if index >= len(text):
            raise VersionCheckError("dangling backslash escape in version.properties")
        char = text[index]
        index += 1
        if char == "t":
            out.append("\t")
        elif char == "n":
            out.append("\n")
        elif char == "r":
            out.append("\r")
        elif char == "f":
            out.append("\f")
        elif char == "u":
            digits = text[index:index + 4]
            if len(digits) != 4 or any(d not in "0123456789abcdefABCDEF" for d in digits):
                raise VersionCheckError("invalid \\u escape in version.properties")
            out.append(chr(int(digits, 16)))
            index += 4
        else:
            out.append(char)
    return "".join(out)


def _split_property(line: str) -> tuple[str, str]:
    """Split one logical line at the first unescaped separator, following Properties rules."""
    index = 0
    length = len(line)
    while index < length:
        char = line[index]
        if char == "\\":
            index += 2
            continue
        if char in "=: \t\f":
            break
        index += 1
    raw_key = line[:index]
    cursor = index
    while cursor < length and line[cursor] in " \t\f":
        cursor += 1
    if cursor < length and line[cursor] in "=:":
        cursor += 1
    while cursor < length and line[cursor] in " \t\f":
        cursor += 1
    raw_value = line[cursor:]
    return _unescape(raw_key), _unescape(raw_value)


def parse_version_properties(path: Path) -> tuple[str, int]:
    """Return the unique (versionName, versionCode) or raise VersionCheckError."""
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise VersionCheckError(f"Cannot read {path}: {exc}") from exc

    occurrences: dict[str, list[tuple[int, str]]] = {key: [] for key in REQUIRED_KEYS}
    for line_number, logical in _logical_lines(text):
        key, value = _split_property(logical)
        if key in occurrences:
            occurrences[key].append((line_number, value))

    for key in REQUIRED_KEYS:
        rows = occurrences[key]
        if not rows:
            raise VersionCheckError(f"{path}: missing required {key} key")
        if len(rows) > 1:
            lines = ", ".join(str(line) for line, _ in rows)
            raise VersionCheckError(
                f"{path}: duplicate {key} key (lines {lines}); duplicate keys are not allowed"
            )

    version_name = occurrences["versionName"][0][1].strip()
    version_code_text = occurrences["versionCode"][0][1].strip()
    if version_name == "":
        raise VersionCheckError(f"{path}: versionName is empty")
    if not VERSION_NAME_PATTERN.fullmatch(version_name):
        raise VersionCheckError(
            f"{path}: invalid versionName '{version_name}'; expected MAJOR.MINOR.PATCH "
            "with an optional -alpha.N, -beta.N or -rc.N suffix"
        )
    if version_code_text == "":
        raise VersionCheckError(f"{path}: versionCode is empty")
    if not VERSION_CODE_PATTERN.fullmatch(version_code_text):
        raise VersionCheckError(
            f"{path}: invalid versionCode '{version_code_text}'; expected a positive decimal integer"
        )
    version_code = int(version_code_text)
    if version_code > MAX_VERSION_CODE:
        raise VersionCheckError(
            f"{path}: versionCode {version_code} exceeds the Android maximum {MAX_VERSION_CODE}"
        )
    return version_name, version_code


def check_tag(version_name: str, ref_name: str) -> str:
    if not ref_name.startswith("v"):
        raise VersionCheckError(
            f"Tag '{ref_name}' is invalid: release tags must start with 'v' "
            f"(expected v{version_name})."
        )
    tag_version = ref_name[1:]
    if tag_version != version_name:
        raise VersionCheckError(
            f"Tag {ref_name} does not match versionName {version_name} in version.properties."
        )
    return f"Tag {ref_name} matches versionName {version_name}."


def check_artifact(version_name: str, version_code: int, metadata_path: Path) -> str:
    try:
        raw = metadata_path.read_text(encoding="utf-8")
    except OSError as exc:
        raise VersionCheckError(f"Cannot read {metadata_path}: {exc}") from exc
    try:
        metadata = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise VersionCheckError(f"{metadata_path}: invalid JSON: {exc}") from exc
    if not isinstance(metadata, dict):
        raise VersionCheckError(f"{metadata_path}: expected a JSON object")
    elements = metadata.get("elements")
    if not isinstance(elements, list) or not elements:
        raise VersionCheckError(f"{metadata_path}: missing non-empty elements array")
    for index, element in enumerate(elements):
        if not isinstance(element, dict):
            raise VersionCheckError(f"{metadata_path}: elements[{index}] is not an object")
        if "versionName" not in element:
            raise VersionCheckError(f"{metadata_path}: elements[{index}] has no versionName")
        if "versionCode" not in element:
            raise VersionCheckError(f"{metadata_path}: elements[{index}] has no versionCode")
        artifact_name = element["versionName"]
        artifact_code = element["versionCode"]
        if artifact_name != version_name:
            raise VersionCheckError(
                f"{metadata_path}: elements[{index}].versionName '{artifact_name}' "
                f"does not match versionName '{version_name}' in version.properties"
            )
        if isinstance(artifact_code, bool) or not isinstance(artifact_code, int):
            raise VersionCheckError(
                f"{metadata_path}: elements[{index}].versionCode is not an integer: "
                f"{artifact_code!r}"
            )
        if artifact_code != version_code:
            raise VersionCheckError(
                f"{metadata_path}: elements[{index}].versionCode {artifact_code} "
                f"does not match versionCode {version_code} in version.properties"
            )
    return (
        f"Artifact metadata matches versionName {version_name} and versionCode {version_code}."
    )


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Strict version.properties / release tag / artifact metadata checks."
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    tag = subparsers.add_parser("tag", help="verify a release tag name against version.properties")
    tag.add_argument("--version-properties", required=True, type=Path)
    tag.add_argument("--ref-name", required=True, help="tag name without refs/tags/")

    artifact = subparsers.add_parser(
        "artifact", help="verify release output-metadata.json against version.properties"
    )
    artifact.add_argument("--version-properties", required=True, type=Path)
    artifact.add_argument("--output-metadata", required=True, type=Path)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)
    try:
        version_name, version_code = parse_version_properties(args.version_properties)
        if args.command == "tag":
            print(check_tag(version_name, args.ref_name))
        else:
            print(check_artifact(version_name, version_code, args.output_metadata))
    except VersionCheckError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

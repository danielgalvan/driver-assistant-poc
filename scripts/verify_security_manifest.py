#!/usr/bin/env python3
"""Fail closed when a merged app manifest expands the reviewed Android surface."""

from __future__ import annotations

import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
ANDROID = "{http://schemas.android.com/apk/res/android}"
COMPONENT_TAGS = {"activity", "activity-alias", "service", "receiver", "provider"}
EXPECTED_USES_PERMISSIONS = {"com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
EXPECTED_CUSTOM_PERMISSIONS = {
    "com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION": "signature",
}
EXPECTED_EXPORTED = {
    ("activity", "com.driverassistant.ui.MainActivity", None),
    ("service", "com.driverassistant.service.UberAccessibilityService",
     "android.permission.BIND_ACCESSIBILITY_SERVICE"),
}
EXPECTED_ACCESSIBILITY_FLAGS = {"flagReportViewIds", "flagRetrieveInteractiveWindows"}


class ManifestVerificationError(ValueError):
    """A manifest violates the reviewed security contract."""


def value(element: ET.Element | None, attribute: str) -> str | None:
    return None if element is None else element.get(ANDROID + attribute)


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise ManifestVerificationError(message)


def _single_manifest(variant: str) -> Path:
    merged_root = ROOT / "app" / "build" / "intermediates" / "merged_manifest" / variant
    candidates = list(merged_root.rglob("AndroidManifest.xml"))
    _require(len(candidates) == 1,
             f"expected one merged {variant} manifest under {merged_root}, found {len(candidates)}")
    return candidates[0]


def verify_accessibility_resources(res_root: Path) -> None:
    base_path = res_root / "xml" / "accessibility_service_config.xml"
    api34_path = res_root / "xml-v34" / "accessibility_service_config.xml"
    base = ET.parse(base_path).getroot()
    api34 = ET.parse(api34_path).getroot()
    for label, resource in (("base", base), ("API 34+", api34)):
        _require(value(resource, "packageNames") == "com.ubercab.driver",
                 f"{label} accessibility events are not restricted to Uber Driver")
        _require(value(resource, "canRetrieveWindowContent") == "true",
                 f"{label} resource must retain window-content capability")
        _require(value(resource, "canPerformGestures") != "true",
                 f"{label} resource must not request gesture injection")
        flags = set((value(resource, "accessibilityFlags") or "").split("|"))
        _require(flags == EXPECTED_ACCESSIBILITY_FLAGS,
                 f"{label} accessibility flags changed: {sorted(flags)}")
    _require(value(base, "canTakeScreenshot") in (None, "false"),
             "screenshot capability must not be requested below API 34")
    _require(value(api34, "canTakeScreenshot") == "true",
             "API 34+ must request capability for window-specific screenshot capture")


def verify_manifest(manifest_path: Path, variant: str, res_root: Path | None = None) -> dict[str, object]:
    manifest = ET.parse(manifest_path).getroot()
    uses_permissions = {
        value(node, "name")
        for node in manifest
        if node.tag.startswith("uses-permission")
    }
    uses_permissions.discard(None)
    _require(uses_permissions == EXPECTED_USES_PERMISSIONS,
             "unexpected uses-permission inventory: " + repr(sorted(uses_permissions)))

    custom_permissions = {
        value(node, "name"): value(node, "protectionLevel")
        for node in manifest.findall("permission")
    }
    custom_permissions = {name: level for name, level in custom_permissions.items() if name is not None}
    _require(custom_permissions == EXPECTED_CUSTOM_PERMISSIONS,
             "unexpected custom permission declarations: " + repr(custom_permissions))

    uses_sdk = manifest.find("uses-sdk")
    _require(value(uses_sdk, "minSdkVersion") == "29", "minSdk must remain 29")
    _require(value(uses_sdk, "targetSdkVersion") == "36", "targetSdk must remain 36")

    application = manifest.find("application")
    _require(application is not None, "application element is missing")
    _require(value(application, "allowBackup") == "false", "application backup must be disabled")
    _require(value(application, "usesCleartextTraffic") == "false",
             "cleartext traffic must be disabled")
    debuggable = value(application, "debuggable")
    if variant == "debug":
        _require(debuggable == "true", "debug variant must remain debuggable")
    else:
        _require(debuggable != "true", f"{variant} variant must not be debuggable")

    components = [node for node in application if node.tag in COMPONENT_TAGS]
    for component in components:
        _require(value(component, "exported") in ("true", "false"),
                 f"component must declare android:exported: {component.tag} {value(component, 'name')}")
    exported = {
        (node.tag, value(node, "name"), value(node, "permission"))
        for node in components
        if value(node, "exported") == "true"
    }
    _require(exported == EXPECTED_EXPORTED,
             "unexpected exported component inventory: " + repr(sorted(exported, key=repr)))

    by_name = {value(node, "name"): node for node in components}
    main = by_name.get("com.driverassistant.ui.MainActivity")
    settings = by_name.get("com.driverassistant.ui.SettingsActivity")
    service = by_name.get("com.driverassistant.service.UberAccessibilityService")
    _require(main is not None and main.tag == "activity", "launcher activity is missing")
    _require(settings is not None and value(settings, "exported") == "false",
             "settings activity must remain private")
    _require(service is not None and service.tag == "service"
             and value(service, "exported") == "true"
             and value(service, "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE",
             "accessibility service must remain protected by BIND_ACCESSIBILITY_SERVICE")
    metadata = next((node for node in service if node.tag == "meta-data"), None)
    _require(value(metadata, "resource") == "@xml/accessibility_service_config",
             "accessibility service metadata resource changed unexpectedly")
    launcher_filters = [
        intent for intent in main.findall("intent-filter")
        if any(value(node, "name") == "android.intent.action.MAIN" for node in intent.findall("action"))
        and any(value(node, "name") == "android.intent.category.LAUNCHER" for node in intent.findall("category"))
    ]
    _require(launcher_filters, "launcher activity must retain MAIN/LAUNCHER intent filter")

    if res_root is not None:
        verify_accessibility_resources(res_root)
    return {"permissions": sorted(uses_permissions), "exported": sorted(exported, key=repr)}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--require-release", action="store_true",
                        help="require the release merged manifest to exist and verify it")
    args = parser.parse_args()

    results: dict[str, dict[str, object]] = {}
    variants = ["debug"]
    release_manifest_root = ROOT / "app" / "build" / "intermediates" / "merged_manifest" / "release"
    if args.require_release or release_manifest_root.exists():
        variants.append("release")
    for variant in variants:
        manifest_path = _single_manifest(variant)
        results[variant] = verify_manifest(manifest_path, variant)
    verify_accessibility_resources(ROOT / "app" / "src" / "main" / "res")

    for variant, result in results.items():
        print(f"Merged {variant} manifest verified.")
        permissions = result["permissions"]
        exported = result["exported"]
        print("Declared permissions: " + (", ".join(permissions) if permissions else "none"))
        print("Exported components: " + ", ".join(component[1] for component in exported))
    print("Accessibility package filter, capabilities, and flags verified.")


if __name__ == "__main__":
    try:
        main()
    except (ET.ParseError, OSError, ManifestVerificationError) as error:
        print(f"security manifest check failed: {error}", file=sys.stderr)
        raise SystemExit(1) from error

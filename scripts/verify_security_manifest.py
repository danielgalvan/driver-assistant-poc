#!/usr/bin/env python3
"""Checks the merged debug manifest and accessibility capability resources."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
ANDROID = "{http://schemas.android.com/apk/res/android}"


def fail(message: str) -> None:
    raise SystemExit(f"security manifest check failed: {message}")


def value(element: ET.Element | None, attribute: str) -> str | None:
    return None if element is None else element.get(ANDROID + attribute)


def main() -> None:
    merged_root = ROOT / "app" / "build" / "intermediates" / "merged_manifest" / "debug"
    candidates = list(merged_root.rglob("AndroidManifest.xml"))
    if len(candidates) != 1:
        fail(f"expected one merged debug manifest under {merged_root}, found {len(candidates)}")

    manifest = ET.parse(candidates[0]).getroot()
    forbidden_permissions = {
        "android.permission.INTERNET",
        "android.permission.ACCESS_NETWORK_STATE",
        "android.permission.CHANGE_NETWORK_STATE",
        "android.permission.ACCESS_WIFI_STATE",
        "android.permission.CHANGE_WIFI_STATE",
        "android.permission.SYSTEM_ALERT_WINDOW",
        "android.permission.WRITE_EXTERNAL_STORAGE",
        "android.permission.READ_EXTERNAL_STORAGE",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.QUERY_ALL_PACKAGES",
    }
    permissions = {value(node, "name") for node in manifest.findall("uses-permission")}
    leaked = sorted(permissions & forbidden_permissions)
    if leaked:
        fail("forbidden permissions in merged manifest: " + ", ".join(leaked))

    application = manifest.find("application")
    if value(application, "allowBackup") != "false":
        fail("application backup must be disabled")
    if value(application, "usesCleartextTraffic") != "false":
        fail("cleartext traffic must be disabled")

    components = [] if application is None else list(application)
    activities = {value(node, "name"): node for node in components if node.tag == "activity"}
    services = {value(node, "name"): node for node in components if node.tag == "service"}
    main = activities.get("com.driverassistant.ui.MainActivity")
    settings = activities.get("com.driverassistant.ui.SettingsActivity")
    service = services.get("com.driverassistant.service.UberAccessibilityService")
    if value(main, "exported") != "true":
        fail("launcher activity must remain exported")
    if value(settings, "exported") != "false":
        fail("settings activity must remain private")
    if value(service, "exported") != "true" or value(service, "permission") != "android.permission.BIND_ACCESSIBILITY_SERVICE":
        fail("accessibility service must remain protected by BIND_ACCESSIBILITY_SERVICE")
    metadata = service.find("meta-data") if service is not None else None
    if value(metadata, "resource") != "@xml/accessibility_service_config":
        fail("accessibility service metadata resource changed unexpectedly")

    base = ET.parse(ROOT / "app/src/main/res/xml/accessibility_service_config.xml").getroot()
    api34 = ET.parse(ROOT / "app/src/main/res/xml-v34/accessibility_service_config.xml").getroot()
    for label, resource in (("base", base), ("API 34+", api34)):
        if value(resource, "packageNames") != "com.ubercab.driver":
            fail(f"{label} accessibility events are not restricted to Uber Driver")
        if value(resource, "canRetrieveWindowContent") != "true":
            fail(f"{label} resource must retain the capability required to read Uber's tree")
        if value(resource, "canPerformGestures") == "true":
            fail(f"{label} resource must not request gesture injection")
        if "flagIncludeNotImportantViews" in (value(resource, "accessibilityFlags") or ""):
            fail(f"{label} resource requests nonessential unimportant views")
    if value(base, "canTakeScreenshot") not in (None, "false"):
        fail("screenshot capability must not be requested below API 34")
    if value(api34, "canTakeScreenshot") != "true":
        fail("API 34+ must request screenshot capability for window-specific OCR")

    exported = []
    for node in components:
        if value(node, "exported") == "true":
            exported.append((node.tag, value(node, "name"), value(node, "permission")))
    expected = {
        ("activity", "com.driverassistant.ui.MainActivity", None),
        ("service", "com.driverassistant.service.UberAccessibilityService", "android.permission.BIND_ACCESSIBILITY_SERVICE"),
    }
    if set(exported) != expected:
        fail("unexpected exported component inventory: " + repr(sorted(exported)))

    print("Merged debug manifest verified.")
    print("Declared permissions: " + (", ".join(sorted(permissions)) if permissions else "none"))
    print("Exported components: " + ", ".join(name for _, name, _ in sorted(exported)))
    print("Accessibility events are Uber-only; screenshot capability is limited to API 34+.")


if __name__ == "__main__":
    try:
        main()
    except (ET.ParseError, OSError) as error:
        print(f"security manifest check failed: {error}", file=sys.stderr)
        raise SystemExit(1) from error

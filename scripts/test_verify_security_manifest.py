import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

import verify_security_manifest as verifier


ANDROID = verifier.ANDROID


def valid_manifest() -> ET.Element:
    root = ET.Element("manifest", {"package": "com.driverassistant"})
    ET.SubElement(root, "uses-sdk", {
        ANDROID + "minSdkVersion": "29", ANDROID + "targetSdkVersion": "36",
    })
    ET.SubElement(root, "permission", {
        ANDROID + "name": "com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        ANDROID + "protectionLevel": "signature",
    })
    ET.SubElement(root, "uses-permission", {
        ANDROID + "name": "com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
    })
    app = ET.SubElement(root, "application", {
        ANDROID + "allowBackup": "false",
        ANDROID + "usesCleartextTraffic": "false",
        ANDROID + "debuggable": "true",
    })
    main = ET.SubElement(app, "activity", {
        ANDROID + "name": "com.driverassistant.ui.MainActivity",
        ANDROID + "exported": "true",
    })
    intent = ET.SubElement(main, "intent-filter")
    ET.SubElement(intent, "action", {ANDROID + "name": "android.intent.action.MAIN"})
    ET.SubElement(intent, "category", {ANDROID + "name": "android.intent.category.LAUNCHER"})
    ET.SubElement(app, "activity", {
        ANDROID + "name": "com.driverassistant.ui.SettingsActivity",
        ANDROID + "exported": "false",
    })
    service = ET.SubElement(app, "service", {
        ANDROID + "name": "com.driverassistant.service.UberAccessibilityService",
        ANDROID + "exported": "true",
        ANDROID + "permission": "android.permission.BIND_ACCESSIBILITY_SERVICE",
    })
    ET.SubElement(service, "meta-data", {
        ANDROID + "name": "android.accessibilityservice",
        ANDROID + "resource": "@xml/accessibility_service_config",
    })
    return root


class SecurityManifestVerifierTests(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "AndroidManifest.xml"

    def verify(self, root: ET.Element | None = None) -> dict[str, object]:
        manifest = valid_manifest() if root is None else root
        ET.ElementTree(manifest).write(self.path, encoding="utf-8")
        return verifier.verify_manifest(self.path, "debug")

    def test_accepts_reviewed_manifest_inventory(self) -> None:
        result = self.verify()
        self.assertEqual(result["permissions"], [
            "com.driverassistant.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        ])

    def test_rejects_unexpected_permission_in_sdk_variant(self) -> None:
        root = valid_manifest()
        ET.SubElement(root, "uses-permission-sdk-23", {
            ANDROID + "name": "android.permission.INTERNET",
        })
        with self.assertRaisesRegex(verifier.ManifestVerificationError, "uses-permission inventory"):
            self.verify(root)

    def test_rejects_unexpected_exported_component(self) -> None:
        root = valid_manifest()
        app = root.find("application")
        ET.SubElement(app, "receiver", {
            ANDROID + "name": "com.example.ExportedReceiver",
            ANDROID + "exported": "true",
        })
        with self.assertRaisesRegex(verifier.ManifestVerificationError, "exported component inventory"):
            self.verify(root)

    def test_rejects_component_without_explicit_exported_value(self) -> None:
        root = valid_manifest()
        app = root.find("application")
        ET.SubElement(app, "provider", {ANDROID + "name": "com.example.PrivateProvider"})
        with self.assertRaisesRegex(verifier.ManifestVerificationError, "declare android:exported"):
            self.verify(root)

    def test_rejects_unexpected_custom_permission(self) -> None:
        root = valid_manifest()
        ET.SubElement(root, "permission", {
            ANDROID + "name": "com.example.EXTRA_PERMISSION",
            ANDROID + "protectionLevel": "normal",
        })
        with self.assertRaisesRegex(verifier.ManifestVerificationError, "custom permission declarations"):
            self.verify(root)

    def test_release_must_not_be_debuggable(self) -> None:
        root = valid_manifest()
        app = root.find("application")
        app.set(ANDROID + "debuggable", "true")
        ET.ElementTree(root).write(self.path, encoding="utf-8")
        with self.assertRaisesRegex(verifier.ManifestVerificationError, "must not be debuggable"):
            verifier.verify_manifest(self.path, "release")


if __name__ == "__main__":
    unittest.main()

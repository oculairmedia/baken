"""Regression tests for the package-rename matcher (letta-mobile-j7trt track C)."""
import importlib.util
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("rename_packages", Path(__file__).with_name("rename-packages.py"))
rename = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rename)

RENAMED = {
    "package com.letta.mobile.data": "package ca.oculair.baken.data",
    "import com.letta.mobile.ui.theme.customColors": "import ca.oculair.baken.ui.theme.customColors",
    "src/main/java/com/letta/mobile/MainActivity.kt": "src/main/java/ca/oculair/baken/MainActivity.kt",
    "Lcom/letta/mobile/Foo;->bar()V": "Lca/oculair/baken/Foo;->bar()V",
    "Java_com_letta_mobile_mermaid_Renderer_render": "Java_ca_oculair_baken_mermaid_Renderer_render",
    "com_letta_mobile_sharedui_resources_Res_font": "ca_oculair_baken_sharedui_resources_Res_font",
    'Regex("import com\\\\.letta\\\\.mobile\\\\.ui")': 'Regex("import ca\\\\.oculair\\\\.baken\\\\.ui")',
    "com.letta.mobile.debug.X": "ca.oculair.baken.debug.X",
    "com.letta.mobile.android.library.gradle.kts": "ca.oculair.baken.android.library.gradle.kts",
    "META-INF/native-image/com.letta.mobile/desktop": "META-INF/native-image/ca.oculair.baken/desktop",
    'os.path.join(root, "com", "letta", "mobile", "ui")': 'os.path.join(root, "ca", "oculair", "baken", "ui")',
}
KEPT = (
    "com.letta.mobile.dev",
    "com.letta.mobile.dev.test/androidx.test.runner.AndroidJUnitRunner",
    '"com.letta.mobile:schedule/v1"',
    '@SerialName("com.letta.mobile.data.canvas.CanvasAcl")',
    '@SerialName("com.letta.mobile.data.swarm.ConversationTarget.Existing")',
    '    @SerialName("com.letta.mobile.data.memory.MemoryParityItem.Channel")',
    '@SerialName( "com.letta.mobile.data.transport.appserver.AppServerInboundFrame.DecodeFailure")',
    "/data/user/0/com.letta.mobile/files/models",
    "/data/data/com.letta.mobile/shared_prefs/x.xml",
    "adb uninstall com.letta.mobile",
    '{app="com.letta.mobile"} | json',
    "xcom.letta.mobile",
    "com.letta.mobilex",
    "com.letta.desktop",
)


class RenameTest(unittest.TestCase):
    def test_package_references_are_renamed(self):
        for old, new in RENAMED.items():
            with self.subTest(old=old):
                self.assertEqual(new, rename.rename_text(old)[0])

    def test_application_ids_data_paths_and_wire_ids_are_kept(self):
        for text in KEPT:
            with self.subTest(text=text):
                self.assertEqual(text, rename.rename_text(text)[0])
                self.assertEqual([], rename.remaining(text))

    def test_component_name_keeps_the_app_id_and_renames_the_class(self):
        self.assertEqual("com.letta.mobile.dev/ca.oculair.baken.MainActivity",
                         rename.rename_text("com.letta.mobile.dev/com.letta.mobile.MainActivity")[0])

    def test_rename_is_idempotent(self):
        for text in [*RENAMED, *KEPT]:
            once = rename.rename_text(text)[0]
            self.assertEqual((once, 0), rename.rename_text(once))


if __name__ == "__main__":
    unittest.main()

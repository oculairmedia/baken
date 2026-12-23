import unittest

from iroh_ratchet import CARRIER, CATALOG, NATIVE, WASM, check, kotlin_entry


class IrohRatchetTest(unittest.TestCase):
    def setUp(self):
        self.files = {
            "core/Cargo.toml": "[workspace.dependencies]\niroh = { version = '=1.5.0', default-features = false }\niroh-mdns-peer-lookup = '=0.1.2'\niroh-relay = { version = '=1.5.0', default-features = false }",
            CARRIER: "[dependencies]\niroh = { workspace = true, features = ['tls-ring', 'metrics'] }\n"
                + self.native("dependencies", "iroh-mdns-peer-lookup.workspace = true")
                + self.native("dev-dependencies", "iroh-relay = { workspace = true, features = ['server', 'tls-ring'] }"),
            WASM + "Cargo.toml": "[dependencies]\niroh = { version = '1.0.0', default-features = false, features = ['tls-ring'] }",
            "core/Cargo.lock": self.package("1.5.0"),
            WASM + "Cargo.lock": self.package("1.0.3"),
            CATALOG: "[versions]\niroh = '1.2.0'\n[libraries]\n" + "\n".join(
                f"{alias} = {{ module = 'computer.iroh:{alias}', version.ref = 'iroh' }}"
                for alias in ("iroh", "iroh-android")
            ),
            "android-compose/example/src/main/kotlin/Existing.kt": "import computer.iroh.Endpoint",
        }
        for module in ("sharedLogic", "cli", "desktop", "iroh-wrapper-cli"):
            self.files[f"android-compose/{module}/build.gradle.kts"] = "implementation(libs.iroh)"
        self.files["android-compose/sharedLogic/build.gradle.kts"] += "\nimplementation(libs.iroh.android)"
        self.baseline = {kotlin_entry(path): True for path in self.files if path.endswith(".kt")}

    @staticmethod
    def package(version):
        return f"[[package]]\nname = 'iroh'\nversion = '{version}'\n"

    @staticmethod
    def native(section, line):
        cfg = NATIVE.removeprefix("target.")
        return f"[target.'{cfg}'.{section}]\n{line}\n"

    def errors(self):
        return "\n".join(check(self.files, self.files.__getitem__, self.baseline)[2])

    def test_current_inventory_and_comments(self):
        self.files["outside/src/other/K.kt"] = "/* outer /* nested */ computer.iroh.A */ // computer.iroh.B"
        self.assertEqual(self.errors(), "")

    def test_new_kotlin_import_in_nonstandard_production_source_set(self):
        self.files["outside/src/newTarget/K.kt"] = "import computer /* comment */ . iroh.Endpoint as E"
        self.assertIn("new entry ('production', 'outside/src/newTarget/K.kt')", self.errors())

    def test_fully_qualified_reference_in_test(self):
        self.files["outside/src/wasmJsTest/K.kt"] = "val e = `computer`.`iroh`.Endpoint()"
        self.assertIn("new entry ('test', 'outside/src/wasmJsTest/K.kt')", self.errors())

    def test_removal_requires_lowering_baseline(self):
        self.files[next(path for _, path in self.baseline)] = "val e = 1"
        self.assertIn("lower the baseline", self.errors())
        self.baseline.clear()
        self.assertEqual(self.errors(), "")

    def test_new_gradle_module_cannot_use_catalog_alias_or_literal(self):
        for declaration in (
            "implementation(libs.iroh.android)",
            'implementation("computer.iroh:iroh:1.3.0")',
            "implementation group: 'computer.iroh', name: 'iroh'",
            'implementation(libs.findLibrary("iroh").get())',
        ):
            with self.subTest(declaration=declaration):
                self.files["outside/build.gradle"] = declaration
                self.assertIn("Gradle dependency: new entry", self.errors())

    def test_renamed_target_specific_rust_dependency(self):
        self.files["core/crates/other/Cargo.toml"] = "[target.'cfg(unix)'.dev-dependencies]\ntransport = { package = 'iroh', version = '1.5.0' }"
        self.assertIn("Rust dependency: new entry", self.errors())

    def test_relay_stays_a_test_dependency_of_the_carrier(self):
        self.files[CARRIER] += self.native("build-dependencies", "iroh-relay.workspace = true")
        self.assertIn("Rust dependency: new entry", self.errors())

    def test_discovery_cannot_return_to_every_target(self):
        self.files[CARRIER] = self.files[CARRIER].replace(
            "[dependencies]", "[dependencies]\niroh-mdns-peer-lookup.workspace = true")
        self.assertIn("Rust dependency: new entry", self.errors())

    def test_new_independent_gradle_version(self):
        self.files[CATALOG] += "\nother-iroh = { group = 'computer.iroh', name = 'iroh', version = '1.3.0' }"
        self.assertIn("Gradle catalog: new entry", self.errors())

    def test_new_independent_rust_resolution(self):
        self.files["outside/Cargo.lock"] = self.package("1.3.0")
        self.assertIn("Cargo resolution: new entry", self.errors())

    def test_second_core_resolution(self):
        self.files["core/Cargo.lock"] += self.package("1.3.0")
        self.assertIn("found ['1.3.0', '1.5.0']", self.errors())

    def test_zero_files_fail_even_with_empty_baseline(self):
        self.files.clear()
        self.baseline.clear()
        self.assertEqual(self.errors().count("scanned zero files"), 5)

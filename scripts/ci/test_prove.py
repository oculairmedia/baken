import unittest
import affected_tests
import prove
import prove_plan
from nightly_search import search


class TestProof(unittest.TestCase):
    def test_closure(self):
        self.assertEqual(
            prove_plan.closure({"app": {"lib"}, "lib": {"base"}, "unused": set()}, {"base"}),
            {"app", "lib", "base"},
        )

    def test_verify(self):
        proof = dict(
            commit="1" * 40, base="2" * 40, green=True, tasks=prove_plan.ALWAYS, tests=2
        )
        self.assertTrue(prove.valid(proof, proof["commit"]))
        self.assertFalse(prove.valid(proof, proof["base"]))
        self.assertFalse(prove.valid(dict(proof, green=False), proof["commit"]))

    def test_affected_tests_follow_references_within_the_budget(self):
        root = "android-compose/lib/src/"
        parse = affected_tests.parse
        files = {
            root + "commonMain/a/Alpha.kt": parse("package a\nclass Alpha"),
            root + "commonMain/b/Beta.kt": parse("package b\nimport a.Alpha\nclass Beta(val one: Alpha)"),
            root + "commonMain/c/Gamma.kt": parse("package c\nclass Gamma { val note = Alpha }"),
            root + "jvmTest/a/AlphaTest.kt": parse("package a\nclass AlphaTest { val one = Alpha() }"),
            root + "jvmTest/b/BetaTest.kt": parse("package b\nclass BetaTest { val two: Beta? = null }"),
            root + "jvmTest/c/GammaTest.kt": parse("package c\nclass GammaTest { val three = Gamma() }"),
        }
        changed = [root + "commonMain/a/Alpha.kt"]
        self.assertEqual(affected_tests.select(files, changed, 150)[0], {"lib": ["AlphaTest", "BetaTest"]})
        self.assertEqual(affected_tests.select(files, changed, 1)[0], {"lib": ["AlphaTest"]})

    def test_changed_modules(self):
        modules = [":sharedLogic", ":core:data", ":desktop", ":sharedUI"]
        changed = lambda *paths: prove_plan.changed_modules(paths, modules)
        self.assertEqual(changed("android-compose/core/data/src/A.kt"), {":core:data"})
        self.assertEqual(changed("docs/README.md", "android-compose/TESTING.md"), set())
        self.assertEqual(changed("android-compose/gradle/libs.versions.toml"), set(modules))
        self.assertEqual(changed("android-compose/slow-tests.txt"), {":desktop", ":sharedUI"})

    def test_module_tasks(self):
        shared = 'id("org.jetbrains.kotlin.multiplatform") id("com.android.kotlin.multiplatform.library") jvm { }'
        self.assertEqual(
            prove_plan.module_tasks(":sharedLogic", shared, ["ATest"]),
            [":sharedLogic:compileKotlinJvm", ":sharedLogic:compileAndroidMain", ":sharedLogic:jvmTest", "--tests", "*.ATest"],
        )
        self.assertEqual(prove_plan.module_tasks(":architecture-tests", 'id("org.jetbrains.kotlin.jvm")', ["ATest"]), [])
        self.assertEqual(prove_plan.module_tasks(":docs", "", ["ATest"]), [])

    def test_search(self):
        for start in range(1, 33):
            self.assertEqual(search(range(1, 33), lambda i: int(i >= start), 5), start)
        with self.assertRaises(SystemExit):
            search(range(40), lambda _: 1, 2)


if __name__ == "__main__":
    unittest.main()

import unittest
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

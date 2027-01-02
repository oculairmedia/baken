import unittest
import prove
from nightly_search import search


class TestProof(unittest.TestCase):
    def test_closure(self):
        self.assertEqual(
            prove.closure({"app": {"lib"}, "lib": {"base"}, "unused": set()}, {"base"}),
            {"app", "lib", "base"},
        )

    def test_verify(self):
        proof = dict(
            commit="1" * 40, base="2" * 40, green=True, tasks=prove.ALWAYS, tests=2
        )
        self.assertTrue(prove.valid(proof, proof["commit"]))
        self.assertFalse(prove.valid(proof, proof["base"]))
        self.assertFalse(prove.valid(dict(proof, green=False), proof["commit"]))

    def test_search(self):
        for start in range(1, 33):
            self.assertEqual(search(range(1, 33), lambda i: int(i >= start), 5), start)
        with self.assertRaises(SystemExit):
            search(range(40), lambda _: 1, 2)


if __name__ == "__main__":
    unittest.main()

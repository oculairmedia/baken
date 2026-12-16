"""Executable examples for the lane/view contract; no production transport is simulated."""
import copy
import json
import unittest
from pathlib import Path

FIXTURE = Path(__file__).with_name("view-switch-v1.json")


def check_fixture(fixture):
    """Validate only the closed-world references in this illustrative fixture."""
    if fixture["version"] != 1:
        raise ValueError("unsupported version")
    domain = fixture["domain"]
    conversations = domain["conversations"]
    anchor = domain["anchor"]
    if anchor["agent"] not in domain["agents"] or anchor["conversation"] not in conversations:
        raise ValueError("unknown anchor")
    if conversations[anchor["conversation"]]["agent"] != anchor["agent"]:
        raise ValueError("anchor owner mismatch")
    if conversations[anchor["conversation"]]["purpose"] != "home":
        raise ValueError("anchor must name the example home conversation")
    for conversation_id, conversation in conversations.items():
        if conversation["agent"] not in domain["agents"]:
            raise ValueError("unknown conversation owner")
        if conversation["purpose"] not in ("home", "inbox", "work"):
            raise ValueError("unknown purpose")
        read_through = conversation["activity"]["read_through"]
        if read_through is not None and read_through not in domain["messages"].get(conversation_id, []):
            raise ValueError("invalid read marker")
        for kind, ids in conversation["relationships"].items():
            if kind not in ("beads", "runs", "documents") or not set(ids) <= set(domain[kind]):
                raise ValueError("unknown relationship")
    if domain["correlation"]["bead"] not in domain["beads"] or domain["correlation"]["run"] not in domain["runs"]:
        raise ValueError("unknown correlation reference")
    for entry in domain["routing"]:
        target = conversations.get(entry["conversation"])
        if target is None or target["agent"] != entry["agent"]:
            raise ValueError("invalid routing reference")
        if target["purpose"] == "work" and entry["decision"] != "target_is_work_lane":
            raise ValueError("work route must be refused")
    for view in fixture["views"].values():
        conversation = conversations.get(view["conversation"])
        if conversation is None or conversation["agent"] != view["agent"]:
            raise ValueError("invalid view reference")
        if view["agent"] not in domain["agents"] or not view["readable"]:
            raise ValueError("unreadable view reference")
    for event in fixture["selections"]:
        if event is not None and event not in fixture["views"]:
            raise ValueError("unknown view")


def select_views(fixture):
    """A view is a borrowed reference; selecting or closing it does not write domain facts."""
    check_fixture(fixture)
    snapshots = []
    for name in fixture["selections"]:
        selected = None if name is None else fixture["views"][name]["conversation"]
        snapshots.append((selected, copy.deepcopy(fixture["domain"])))
    return snapshots


class LaneViewContractTest(unittest.TestCase):
    def setUp(self):
        self.fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))

    def test_switch_close_reopen_keeps_all_domain_facts_and_anchor(self):
        snapshots = select_views(self.fixture)
        self.assertEqual(["conv-work", "conv-work", None, "conv-inbox", "conv-work"],
                         [selected for selected, _ in snapshots])
        for _, domain in snapshots:
            self.assertEqual(self.fixture["domain"], domain)
            self.assertEqual({"agent": "agent-main", "conversation": "conv-home"}, domain["anchor"])
            self.assertEqual({"unread": 2, "read_through": "msg-1"}, domain["conversations"]["conv-inbox"]["activity"])
            self.assertEqual({"beads": ["bead-1"], "runs": ["run-1"], "documents": ["doc-1"]},
                             domain["conversations"]["conv-work"]["relationships"])
            self.assertEqual("deliver", domain["routing"][0]["decision"])
            self.assertEqual("home", domain["routing"][0]["lane"])
            self.assertEqual("conv-inbox", domain["routing"][0]["conversation"])
            self.assertEqual("target_is_work_lane", domain["routing"][1]["decision"])
            self.assertEqual({"bead": "bead-1", "run": "run-1"}, domain["correlation"])
            self.assertEqual("unknown", domain["forward_provenance"])

    def test_invalid_references_are_rejected(self):
        cases = [
            lambda x: x["views"]["canvas"].update(conversation="missing"),
            lambda x: x["views"]["canvas"].update(agent="agent-other"),
            lambda x: x["views"]["canvas"].update(readable=False),
            lambda x: x["domain"]["conversations"]["conv-work"]["relationships"].update(documents=["missing"]),
            lambda x: x["domain"]["correlation"].update(run="missing"),
            lambda x: x["domain"]["conversations"]["conv-inbox"]["activity"].update(read_through="home-msg-1"),
            lambda x: x["domain"]["routing"][1].update(conversation="missing"),
            lambda x: x["domain"]["routing"][1].update(agent="agent-other"),
            lambda x: x["domain"]["routing"][1].update(decision="deliver"),
            lambda x: x["domain"]["anchor"].update(conversation="conv-work"),
            lambda x: x["selections"].append("missing"),
        ]
        for mutate in cases:
            with self.subTest(mutation=mutate):
                candidate = copy.deepcopy(self.fixture)
                mutate(candidate)
                with self.assertRaises(ValueError):
                    select_views(candidate)


if __name__ == "__main__":
    unittest.main()

"""The review tools' own tests: `python -m unittest test_tools`.

test_rig.py holds down the document (regenerate parity, ids, references). This file holds down
the tools that read it - rig/chart.py, xsheet.py and timeline.py --chart - because a chart that
misreads a curve is worse than no chart: it makes a floating beat look eased.

  halving      the halving principle produces the fractions an assistant would measure
  classify     a slow-in reads as ease-in and an even curve as linear, on synthetic samples
  pop          one frame carrying the whole move is caught (the snap detector)
  round trip   what Chart.keys() lays down, Chart.of() reads back as the same spacing
  xsheet       IdleBounce renders with extremes, levels and charts; the blink fires in the
               driver column of Enter_idle_listening
  timeline     --chart still prints, and without it the CLI output is what it always was

Standard library only, no pytest. Read-only: nothing here writes into the working tree.
"""
import io
import os
import subprocess
import sys
import unittest
from contextlib import chdir, redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

from gen_scene import scene_output                 # noqa: E402
import pull_editor                                 # noqa: E402
from pull_editor import main as pull_editor_main, project_scene  # noqa: E402
import timeline                                    # noqa: E402
import xsheet                                      # noqa: E402
from rig.chart import Chart, classify, profile     # noqa: E402

SCENE = os.path.join(HERE, "scene.rml")


def run(module_main, argv):
    buf = io.StringIO()
    with redirect_stdout(buf):
        code = module_main(argv)
    return code, buf.getvalue()


def ramp(n, curve):
    """n+1 samples of a 0..1 curve, one per frame."""
    return [curve(i / float(n)) for i in range(n + 1)]


class SceneOutput(unittest.TestCase):
    def test_shipping_default_and_explicit_debug_output_remain_available(self):
        with TemporaryDirectory() as directory:
            shipping = Path(directory) / "scene.rml"
            preview = Path(directory) / "debug preview.rml"
            self.assertEqual(scene_output(None, shipping), shipping)
            self.assertEqual(scene_output(preview, shipping, debug=True), preview)
            with self.assertRaisesRegex(SystemExit, "pass its output path"):
                scene_output(None, shipping, debug=True)
            with self.assertRaisesRegex(SystemExit, "cannot overwrite the shipping scene"):
                scene_output(shipping, shipping, debug=True)


class EditorProject(unittest.TestCase):
    def test_project_scene_is_confined_to_its_selected_directory(self):
        with TemporaryDirectory() as directory:
            project = Path(directory) / "project"
            project.mkdir()
            scene = project / "scene.rml"
            scene.write_text("<Artboard />", encoding="utf-8")
            self.assertEqual(project_scene(project), scene.resolve())
            outside = Path(directory) / "unrelated.rml"
            scene.replace(outside)
            try:
                scene.symlink_to(outside)
            except (OSError, NotImplementedError) as error:
                self.skipTest(f"symlinks unavailable: {error}")
            with self.assertRaisesRegex(ValueError, "within"):
                project_scene(project)


class EditorConversion(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.enterContext(patch("pull_editor.tempfile.tempdir", str(self.root)))
        self.enterContext(patch("pull_editor.rive_bin", return_value="fake-rive"))
        self.enterContext(chdir(self.root))
        source = self.root / "editor export.rev"
        source.write_bytes(b"original revision")
        self.source = str(source)
        self.project = None

    def create_project(self, command, *, check, shell):
        self.assertTrue(check)
        self.assertFalse(shell)
        self.assertEqual(command[:2], ["fake-rive", "create"])
        self.assertEqual(command[3:], [f"--from-rev={Path(self.source).resolve()}"])
        self.project = Path(command[2])
        self.assertEqual(self.project.parent.parent.resolve(), self.root)
        self.assertTrue(self.project.parent.is_dir())
        self.assertFalse(self.project.exists())
        self.project.mkdir()
        (self.project / "scene.rml").write_text('<Artboard name="From editor" />', encoding="utf-8")

    def test_report_uses_an_absent_child_and_cleans_up_the_parent(self):
        destination = self.root / "editor report.md"
        args = ["pull_editor.py", str(self.source), "--write-report", str(destination)]
        with patch("pull_editor.subprocess.run", side_effect=self.create_project) as rive:
            code, output = run(pull_editor_main, args)
        rive.assert_called_once()
        self.assertEqual(code, 0)
        expected = "- ADDED   Artboard:From editor"
        self.assertIn(expected, output.splitlines())
        self.assertIn(expected, destination.read_text(encoding="utf-8").splitlines())
        self.assertFalse(self.project.parent.exists())

    def test_failed_import_cleans_up_a_partial_project(self):
        def failed_import(command, *, check, shell):
            self.create_project(command, check=check, shell=shell)
            raise subprocess.CalledProcessError(5, command)

        with patch("pull_editor.subprocess.run", side_effect=failed_import):
            with self.assertRaises(subprocess.CalledProcessError):
                pull_editor_main(["pull_editor.py", str(self.source)])
        self.assertFalse(self.project.parent.exists())

    def test_report_cannot_overwrite_the_revision_export(self):
        args = ["pull_editor.py", self.source, "--write-report", self.source]
        with patch("pull_editor.subprocess.run", side_effect=self.create_project), redirect_stderr(io.StringIO()) as error:
            code, _ = run(pull_editor_main, args)
        self.assertEqual(code, 2)
        self.assertIn("would overwrite an input", error.getvalue())
        self.assertEqual(Path(self.source).read_bytes(), b"original revision")
        self.assertFalse(self.project.parent.exists())

    def test_relative_revision_is_resolved_before_import(self):
        with patch("pull_editor.subprocess.run", side_effect=self.create_project) as rive:
            code, _ = run(pull_editor_main, ["pull_editor.py", "editor export.rev"])
        self.assertEqual(code, 0)
        rive.assert_called_once()

    def test_revision_must_be_an_existing_rev_file_inside_an_allowed_root(self):
        with TemporaryDirectory(dir=self.root.parent) as elsewhere:
            outside = Path(elsewhere) / "outside.rev"
            outside.write_bytes(b"revision")
            wrong_suffix = self.root / "export.txt.rev.bak"
            wrong_suffix.write_bytes(b"revision")
            folder = self.root / "folder.rev"
            folder.mkdir()
            cases = {
                str(outside): "inside the working directory",
                str(self.root / "missing.rev"): "",
                str(folder): "Expected a revision file",
            }
            with patch("pull_editor.subprocess.run") as rive:
                for source, message in cases.items():
                    with self.subTest(source=source), redirect_stderr(io.StringIO()) as error:
                        code, _ = run(pull_editor_main, ["pull_editor.py", source])
                        self.assertEqual(code, 2)
                        self.assertIn(message, error.getvalue())
                with self.assertRaisesRegex(ValueError, "Expected a .rev export"):
                    pull_editor.revision_file(wrong_suffix)
            rive.assert_not_called()

    def test_report_outside_the_allowed_roots_is_refused(self):
        with TemporaryDirectory(dir=self.root.parent) as elsewhere:
            destination = Path(elsewhere) / "report.md"
            args = ["pull_editor.py", self.source, "--write-report", str(destination)]
            with patch("pull_editor.subprocess.run", side_effect=self.create_project), \
                    redirect_stderr(io.StringIO()) as error:
                code, _ = run(pull_editor_main, args)
            self.assertEqual(code, 2)
            self.assertIn("inside the working directory", error.getvalue())
            self.assertFalse(destination.exists())

    def test_option_like_and_nul_arguments_are_refused(self):
        for value in ("", "--from-rev=x.rev", "export" + chr(0) + ".rev"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                pull_editor.checked_argument(value)

    def test_supplied_project_stays_in_place(self):
        selected = self.root / "existing"
        selected.mkdir()
        scene = selected / "scene.rml"
        scene.write_text('<Artboard name="Existing project" />', encoding="utf-8")
        with patch("pull_editor.subprocess.run") as rive:
            code, output = run(pull_editor_main, ["pull_editor.py", str(selected)])
        self.assertEqual(code, 0)
        rive.assert_not_called()
        self.assertIn("- ADDED   Artboard:Existing project", output.splitlines())
        self.assertTrue(scene.is_file())


class EditorReport(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.enterContext(patch("pull_editor.HERE", directory.name))
        self.shipping_scene = self.root / "scene.rml"
        self.shipping_scene.write_text('<Artboard name="Shipped" />', encoding="utf-8")
        self.selected = self.root / "project"
        self.selected.mkdir()
        self.inspected_scene = self.selected / "scene.rml"
        self.inspected_scene.write_text('<Artboard name="Inspected" />', encoding="utf-8")
        self.destination = self.root / "report.md"

    def run_report(self, destination):
        args = ["pull_editor.py", str(self.selected), "--write-report", str(destination)]
        with redirect_stderr(io.StringIO()) as stderr:
            code, _ = run(pull_editor_main, args)
        return code, stderr.getvalue()

    def test_report_can_replace_its_own_previous_output(self):
        self.assertEqual(self.run_report(self.destination), (0, ""))
        original = self.destination.read_text(encoding="utf-8")
        self.inspected_scene.write_text('<Artboard name="Updated" />', encoding="utf-8")
        self.assertEqual(self.run_report(self.destination), (0, ""))
        self.assertIn("Artboard:Inspected", original)
        report = self.destination.read_text(encoding="utf-8")
        self.assertIn("Artboard:Updated", report)
        self.assertNotIn("Artboard:Inspected", report)

    def test_report_rejects_either_input_and_hardlink_aliases(self):
        for scene in (self.shipping_scene, self.inspected_scene):
            with self.subTest(scene=scene):
                original = scene.read_bytes()
                self.destination.hardlink_to(scene)
                for destination in (scene, self.destination):
                    code, error = self.run_report(destination)
                    self.assertEqual(code, 2)
                    self.assertIn("would overwrite an input", error)
                    self.assertEqual(scene.read_bytes(), original)
                self.destination.unlink()

    def test_report_replaces_unrelated_hardlink_without_changing_target(self):
        other = self.root / "other.txt"
        other.write_text("keep", encoding="utf-8")
        self.destination.hardlink_to(other)
        self.assertEqual(self.run_report(self.destination), (0, ""))
        self.assertEqual(other.read_text(encoding="utf-8"), "keep")
        self.assertIn("Editor pull report", self.destination.read_text(encoding="utf-8"))

    def test_report_replaces_unrelated_symlink_without_changing_target(self):
        other = self.root / "other.txt"
        other.write_text("keep", encoding="utf-8")
        try:
            self.destination.symlink_to(other)
        except (OSError, NotImplementedError) as error:
            self.skipTest(f"symlinks unavailable: {error}")
        self.assertEqual(self.run_report(self.destination), (0, ""))
        self.assertEqual(other.read_text(encoding="utf-8"), "keep")
        self.assertFalse(self.destination.is_symlink())

    def test_failed_replacement_keeps_existing_report_and_removes_temporary_file(self):
        self.destination.write_text("prior report", encoding="utf-8")
        before = set(self.root.iterdir())
        with patch("pull_editor.Path.replace", side_effect=OSError("replacement failed")):
            code, error = self.run_report(self.destination)
        self.assertEqual(code, 2)
        self.assertIn("replacement failed", error)
        self.assertEqual(self.destination.read_text(encoding="utf-8"), "prior report")
        self.assertEqual(set(self.root.iterdir()), before)


class CubicEase(unittest.TestCase):
    def test_boundary_and_interior_progress(self):
        ease = timeline.Ease("cubic", (0.25, 0.1, 0.25, 1.0))
        self.assertEqual(ease.at(0.0), 0.0)
        self.assertEqual(ease.at(1.0), 1.0)
        self.assertTrue(0.0 < ease.at(0.5) < 1.0)


class Halving(unittest.TestCase):
    def test_toward_the_end(self):
        self.assertEqual(Chart.halving(3, toward="end"), [0.5, 0.75, 0.875])
        self.assertEqual(Chart.halving(1), [0.5])
        self.assertEqual(Chart.halving(4, "end"), [0.5, 0.75, 0.875, 0.9375])

    def test_toward_the_start_is_the_mirror(self):
        self.assertEqual(Chart.halving(3, toward="start"), [0.125, 0.25, 0.5])

    def test_named_patterns_use_it(self):
        self.assertEqual(Chart.pattern("ease-in", 3), Chart.halving(3, "end"))
        self.assertEqual(Chart.pattern("ease-out", 3), Chart.halving(3, "start"))
        self.assertEqual(Chart.pattern("linear", 3), [0.25, 0.5, 0.75])
        self.assertEqual(len(Chart.pattern("s", 5)), 5)

    def test_fractions_must_be_interior(self):
        with self.assertRaises(ValueError):
            Chart(extremes=[(0, 0), (10, 1)], spacing=[0.0, 0.5])
        with self.assertRaises(ValueError):
            Chart(extremes=[(0, 0), (10, 1)], spacing=[0.5, 1.0])


class Classification(unittest.TestCase):
    def test_ease_in_versus_linear(self):
        # slow-IN: most of the distance is covered early, then it crawls to the target.
        ease_in = ramp(24, lambda u: 1 - (1 - u) ** 3)
        linear = ramp(24, lambda u: u)
        self.assertEqual(classify(ease_in), "ease-in")
        self.assertEqual(classify(linear), "linear")

    def test_ease_out_and_s(self):
        self.assertEqual(classify(ramp(24, lambda u: u ** 3)), "ease-out")
        self.assertEqual(classify(ramp(24, lambda u: u * u * (3 - 2 * u))), "s")

    def test_hold(self):
        self.assertEqual(classify([7.0] * 30), "hold")
        self.assertEqual(classify([7.0]), "hold")

    def test_pop_is_detected(self):
        popped = [0.0] * 10 + [1.0] * 10          # nothing, nothing, snap
        self.assertEqual(classify(popped), "pop")
        _total, share, _dev = profile(popped)
        self.assertGreater(max(share), 0.45)

    def test_a_real_ease_is_not_called_a_pop(self):
        # The halving ticks themselves put 50 % of the travel in the first step; that is an
        # ease, not a pop, because the step after it is half as big and not a hundredth.
        self.assertEqual(classify([0.0, 0.5, 0.75, 0.875, 1.0]), "ease-in")


class Authoring(unittest.TestCase):
    def test_keys_are_extremes_breakdown_and_one_key_per_tick(self):
        c = Chart(extremes=[(0, 0), (24, 100)], spacing="ease-in")
        keys = c.keys()
        self.assertEqual([(f, v) for f, v, *_ in keys],
                         [(0, 0), (6, 50), (12, 75), (18, 87.5), (24, 100)])
        self.assertTrue(all(len(k) == 3 for k in keys[:-1]), "every key but the last leaves eased")
        self.assertEqual(len(keys[-1]), 2, "the last key's bezier is ignored by Rive")
        self.assertTrue(all(k[2] == c.smooth for k in keys[:-1]))

    def test_a_breakdown_is_an_anchor(self):
        c = Chart(extremes=[(0, 0), (22, -48)], breakdown=(8, -40), spacing="ease-in")
        frames = [k[0] for k in c.keys()]
        self.assertIn(8, frames)
        self.assertEqual(frames[0], 0)
        self.assertEqual(frames[-1], 22)
        self.assertEqual(sorted(frames), frames)
        self.assertEqual(len(frames), len(set(frames)), "no two keys on one frame")

    def test_keys_round_trip_through_of_to_the_same_class(self):
        for name in ("ease-in", "ease-out", "s", "linear"):
            with self.subTest(name):
                c = Chart(extremes=[(0, 0), (36, -48)], spacing=name)
                self.assertEqual(Chart.of(c.keys()).spacing, name)

    def test_explicit_fractions_classify_themselves(self):
        c = Chart(extremes=[(0, 1.0), (14, 0.93)], spacing=[0.5, 0.75, 0.875])
        self.assertEqual(c.spacing, "ease-in")


class ChartText(unittest.TestCase):
    def test_extremes_and_breakdown_are_bracketed(self):
        c = Chart(extremes=[(0, 0), (22, -48)], breakdown=(8, -40), spacing="ease-in")
        text = c.text()
        self.assertTrue(text.startswith("[0]"), text)
        self.assertIn("(8)", text)
        self.assertIn("[22]", text)
        self.assertTrue(text.endswith("ease-in"), text)

    def test_uniform_ticks_read_as_uniform(self):
        text = Chart(extremes=[(0, 0), (40, 100)], spacing="linear").text(width=48)
        line = text.split("  ")[0]
        gaps = [len(g) for g in line.split("|")[1:-1]]    # the runs between the in-betweens
        self.assertEqual(len(gaps), 2)
        self.assertLessEqual(max(gaps) - min(gaps), 1, f"linear must read even: {line!r}")

    def test_an_ease_in_crowds_at_the_end(self):
        line = Chart(extremes=[(0, 0), (40, 100)], spacing="ease-in").text(width=48).split("  ")[0]
        gaps = [len(g) for g in line.split("|")[:-1]]
        self.assertGreater(gaps[0], gaps[-1], f"ease-in must crowd at the end: {line!r}")

    def test_of_samples_reads_telemetry(self):
        c = Chart.of_samples(ramp(24, lambda u: 1 - (1 - u) ** 3))
        self.assertEqual(c.spacing, "ease-in")
        self.assertIn("[24]", c.text())

    def test_a_hold_is_drawn_as_a_hold(self):
        c = Chart.of_samples([3.0] * 12)
        self.assertEqual(c.spacing, "hold")
        self.assertIn("=", c.text())


class XSheet(unittest.TestCase):
    def test_idle_bounce_renders(self):
        code, out = run(xsheet.main, ["--animation", "IdleBounce"])
        self.assertEqual(code, 0)
        self.assertIn("[K]", out)
        self.assertIn("Body y", out)
        self.assertIn("frame", out)
        self.assertIn("spacing", out)
        self.assertIn("footer: spacing class per level", out)

    def test_rows_fit_a_120_column_terminal(self):
        _code, out = run(xsheet.main, ["--animation", "SuccessFlash"])
        for line in out.splitlines():
            self.assertLessEqual(len(line), 120, line)

    def test_marks_are_extremes_and_breakdowns(self):
        # SuccessFlash's bone scales pass through interior keys the curve does not turn at.
        _code, out = run(xsheet.main, ["--animation", "SuccessFlash", "--wide"])
        self.assertIn("[K]", out)
        self.assertIn("(B)", out)

    def test_a_key_the_curve_turns_at_is_an_extreme(self):
        keys = [timeline.Key(f, v, timeline.HOLD, "double")
                for f, v in [(0, 0), (5, 3), (10, -14), (15, 0)]]
        level = xsheet.Level("Body", 14, keys, "Synthetic")
        self.assertEqual([level.mark(f) for f in (0, 5, 10, 15)], ["[K]", "[K]", "[K]", "[K]"])
        self.assertEqual(level.mark(7), "", "an in-between carries no mark")
        rising = [timeline.Key(f, v, timeline.HOLD, "double")
                  for f, v in [(0, 0), (5, 3), (10, 9), (15, 12)]]
        level = xsheet.Level("Body", 14, rising, "Synthetic")
        self.assertEqual([level.mark(f) for f in (0, 5, 10, 15)], ["[K]", "(B)", "(B)", "[K]"])

    def test_driver_column_shows_the_blink_callback(self):
        _code, out = run(xsheet.main, ["--animation", "Enter_idle_listening"])
        self.assertIn("blink fire", out)
        self.assertIn("expr=", out, "the plate expression flip belongs in the driver column")

    def test_several_animations_share_their_levels(self):
        _code, out = run(xsheet.main, ["--animations", "Enter_idle_listening,StateListening",
                                       "--wide", "--range", "0:4"])
        self.assertIn("also keyed by StateListening", out)
        self.assertIn("levels 1/", out)

    def test_wide_shows_every_level(self):
        _c, narrow = run(xsheet.main, ["--animation", "SuccessFlash", "--range", "0:2"])
        _c, wide = run(xsheet.main, ["--animation", "SuccessFlash", "--range", "0:2", "--wide"])
        self.assertIn("rerun with --wide", narrow)
        self.assertNotIn("rerun with --wide", wide)
        self.assertGreater(wide.count("levels "), narrow.count("levels "))

    def test_scenario_is_refused_until_telemetry_is_wired(self):
        with redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as exit_:
            run(xsheet.main, ["--scenario", "enter-listening"])
        self.assertEqual(exit_.exception.code, 2)
        self.assertIn("probe.py enter-listening", err.getvalue())

    def test_the_header_names_the_selected_animations_artboard(self):
        _code, out = run(xsheet.main, ["--animation", "Blink", "--range", "0:1"])
        self.assertIn("[Plate]", out.splitlines()[0])

    def test_an_unknown_animation_is_a_clean_miss(self):
        code, out = run(xsheet.main, ["--animation", "NoSuchBeat"])
        self.assertEqual(code, 1)
        self.assertIn("no animation matching", out)


class TimelineChart(unittest.TestCase):
    def test_chart_prints_under_each_property(self):
        code, out = run(timeline.main, ["IdleBounce", "--chart"])
        self.assertEqual(code, 0)
        self.assertIn("[0]", out)
        self.assertIn("[59]", out)
        self.assertIn("ease-in", out)

    def test_marks_crowding_one_end_still_draw(self):
        # ErrorFlash's y holds for most of its span, so every interior mark crowds the far end and
        # the laid-out line runs past the requested width; that used to raise an IndexError.
        code, out = run(timeline.main, ["ErrorFlash", "--chart"])
        self.assertEqual(code, 0)
        self.assertIn("[36]  ease-in", out)
        self.assertTrue(Chart(extremes=[(0, 0), (40, 1)], spacing=[0.97, 0.98, 0.99]).text(width=12))

    def test_the_default_output_is_unchanged(self):
        _code, plain = run(timeline.main, ["IdleBounce"])
        _code, charted = run(timeline.main, ["IdleBounce", "--chart"])
        self.assertNotIn("[59]  ", plain)
        for line in plain.splitlines():
            self.assertIn(line, charted.splitlines())


class SharedInterpolators(unittest.TestCase):
    """rml.share_interpolators: one interpolator per curve per artboard, the rest by reference, and
    timeline reads a referencing key's curve exactly as it read the nested copy."""

    DOC = """<Rive>
<Artboard name="A" id="0:1">
  <LinearAnimation fps="60" duration="10" name="X" id="3:1"><KeyedObject objectId="0:2"><KeyedProperty propertyKey="13">
    <KeyFrameDouble value="0" frame="0" interpolationType="cubic"><CubicEaseInterpolator x1="0.37" y1="0" x2="0.63" y2="1"/></KeyFrameDouble>
    <KeyFrameDouble value="5" frame="5" interpolationType="cubic"><CubicEaseInterpolator x1="0.37" y1="0" x2="0.63" y2="1"/></KeyFrameDouble>
    <KeyFrameDouble value="9" frame="10"/>
  </KeyedProperty></KeyedObject></LinearAnimation>
</Artboard>
<Artboard name="B" id="7:2">
  <LinearAnimation fps="60" duration="10" name="Y" id="7:9"><KeyedObject objectId="7:3"><KeyedProperty propertyKey="13">
    <KeyFrameDouble value="0" frame="0" interpolationType="cubic"><CubicEaseInterpolator x1="0.37" y1="0" x2="0.63" y2="1"/></KeyFrameDouble>
    <KeyFrameDouble value="9" frame="10"/>
  </KeyedProperty></KeyedObject></LinearAnimation>
</Artboard>
</Rive>"""

    def test_one_definition_per_curve_per_artboard(self):
        import xml.etree.ElementTree as ET
        from rml import share_interpolators
        ids = iter(["3:100", "7:100"])
        out = share_interpolators(self.DOC, lambda board, curve: next(ids))
        self.assertEqual(out.count("<CubicEaseInterpolator"), 2, "one per artboard")
        self.assertEqual(out.count('interpolatorId="3:100"'), 1)
        root = timeline.register_interpolators(ET.fromstring(out))
        before = timeline.register_interpolators(ET.fromstring(self.DOC))
        for kp_new, kp_old in zip(root.iter("KeyedProperty"), before.iter("KeyedProperty")):
            self.assertEqual([k.ease for k in timeline.read_keys(kp_new)], [k.ease for k in timeline.read_keys(kp_old)])

    def test_the_shipped_document_shares_its_curves(self):
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "scene.rml"), encoding="utf-8") as f:
            doc = f.read()
        self.assertLess(doc.count("<CubicEaseInterpolator"), 60, "the generator stopped sharing interpolators")


if __name__ == "__main__":
    unittest.main()

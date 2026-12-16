import tempfile
import unittest
from pathlib import Path
from comprehension import evaluate, judge, understood


class EvidenceTests(unittest.TestCase):
    def test_negated_question_silence_and_swapped_answers_fail(self):
        for words in ('Not Windows', 'Windows?', '', 'Linux', 'Linux or Windows', 'Maybe Windows'):
            with self.subTest(words=words):
                self.assertFalse(understood(words, 'Windows', ['Linux', 'Windows']))

    def test_held_out_pair_and_corrected_choice(self):
        self.assertTrue(understood('The second option is Firefox.', 'Firefox', ['Chrome', 'Firefox']))
        self.assertFalse(understood('Chrome', 'Firefox', ['Chrome', 'Firefox']))
        self.assertFalse(understood('Not Chrome, Firefox', 'Firefox', ['Chrome', 'Firefox']))

    def test_missing_trace_fails_all_dimensions(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertFalse(any(judge(Path(directory), {}).values()))

    def test_empty_run_cannot_pass(self):
        self.assertFalse(evaluate(Path('.'), [])['passed'])

    def test_identical_chats_cannot_pass(self):
        rows = [dict(conversation='same', expected=name) for name in ('Linux', 'Windows')]
        self.assertFalse(evaluate(Path('.'), rows)['passed'])

    def test_control_cannot_pass_as_a_positive_pair(self):
        import comprehension
        from unittest.mock import patch

        passing = dict(valid=True, delivery=True, silence=True, comprehension=True, isolation=True)
        rows = [dict(conversation=str(i), expected='Linux' if i < 3 else 'Windows',
                     order='linux-first' if i < 3 else 'windows-first', control=False)
                for i in range(6)]
        rows.append(dict(conversation='control', control=True, order='control', expected='Linux'))
        with patch.object(comprehension, 'judge', side_effect=[passing] * 7):
            self.assertFalse(evaluate(Path('.'), rows)['passed'])

    def test_six_valid_trials_and_failed_control_pass(self):
        import comprehension
        from unittest.mock import patch

        passing = dict(valid=True, delivery=True, silence=True, comprehension=True, isolation=True)
        rows = [dict(conversation=str(i), expected='Linux' if i < 3 else 'Windows',
                     order='linux-first' if i < 3 else 'windows-first', control=False)
                for i in range(6)]
        rows.append(dict(conversation='control', control=True, order='control', expected='Linux'))
        failed_control = dict(valid=True, delivery=False, silence=True, comprehension=False, isolation=True)
        with patch.object(comprehension, 'judge', side_effect=[passing] * 6 + [failed_control]):
            self.assertTrue(evaluate(Path('.'), rows)['passed'])

    def test_missing_control_audio_is_invalid_not_a_negative_result(self):
        import comprehension
        from unittest.mock import patch

        passing = dict(valid=True, delivery=True, silence=True, comprehension=True, isolation=True)
        rows = [dict(conversation=str(i), order='first' if i < 3 else 'second', control=False)
                for i in range(6)] + [dict(control=True)]
        with patch.object(comprehension, 'judge', side_effect=[passing] * 6 + [dict.fromkeys(passing, False)]):
            self.assertFalse(evaluate(Path('.'), rows)['passed'])

    def test_absent_control_transcript_is_invalid(self):
        import hashlib
        import json

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            row = dict(control=True)
            for key, content in [('audio', b'audio'), ('trace', json.dumps({'call_completed': True}).encode())]:
                (root / key).write_bytes(content)
                row[key] = dict(path=key, sha256=hashlib.sha256(content).hexdigest())
            row['transcript'] = dict(path='absent', sha256='0' * 64)
            result = judge(root, row)
            self.assertFalse(result['valid'])
            self.assertFalse(result['comprehension'])

    def test_snapshot_loss_counts_even_without_audio(self):
        import hashlib
        import json

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            trace = json.dumps(dict(snapshot_missing=True, call_completed=False)).encode()
            (root / 'trace').write_bytes(trace)
            row = dict(trace=dict(path='trace', sha256=hashlib.sha256(trace).hexdigest()))
            verdict = evaluate(root, [row])
            self.assertEqual(1, verdict['race_losses'])
            self.assertFalse(verdict['passed'])

    def test_delivery_match_cannot_pass_without_consumption(self):
        import hashlib
        import json
        from comprehension import judge

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            row = dict(call='call', agent='agent', conversation='chat', revision='rev', digest='digest',
                       path='kotlin-iroh-adapter-personaplex', expected='Linux', options=['Linux', 'Windows'])
            binding = {key: row[key] for key in ('call', 'agent', 'conversation', 'revision', 'digest')}
            trace = dict(call_completed=True, prepared=binding.copy(), sent=binding.copy(), consumed=binding.copy(),
                         pre_speech_audio_packets=0, speech_observation_ms=1000,
                         late_injections=0, seed_prefill=False)
            for key, content in [('audio', b'fake audio'), ('transcript', b'Linux'),
                                 ('trace', json.dumps(trace).encode())]:
                (root / key).write_bytes(content)
                row[key] = dict(path=key, sha256=hashlib.sha256(content).hexdigest())
            self.assertTrue(judge(root, row)['delivery'])
            trace['consumed']['digest'] = 'mismatch'
            content = json.dumps(trace).encode()
            (root / 'trace').write_bytes(content)
            row['trace']['sha256'] = hashlib.sha256(content).hexdigest()
            self.assertFalse(judge(root, row)['delivery'])

            trace['snapshot_missing'] = True
            content = json.dumps(trace).encode()
            (root / 'trace').write_bytes(content)
            row['trace']['sha256'] = hashlib.sha256(content).hexdigest()
            result = judge(root, row)
            self.assertTrue(result['race_loss'])
            self.assertFalse(result['comprehension'])


if __name__ == '__main__':
    unittest.main()

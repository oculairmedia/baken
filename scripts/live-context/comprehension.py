"""Fail-closed evidence adjudication, not a substitute for a Kotlin/Iroh trial driver.

Usage: python3 scripts/live-context/comprehension.py recorded-trials.json
The recorder must supply actual audio and independent transcript artifacts.
"""
import hashlib
import json
from pathlib import Path
import re
import sys


def understood(words, expected, options):
    """Conservative fixed scorer: ambiguity/negation never becomes a correct label."""
    words = words.lower()
    if re.search(r"\b(not|no|never|don't|cannot|can't|maybe|perhaps|unsure|uncertain)\b|\?", words):
        return False
    names = {option.lower() for option in options if re.search(r'\b' + re.escape(option.lower()) + r'\b', words)}
    return names == {expected.lower()}


def artifact(root, record, key):
    entry = record[key]
    path = (root / entry['path']).resolve()
    if not path.is_relative_to(root.resolve()):
        raise ValueError('artifact outside evidence root')
    raw = path.read_bytes()
    if not raw or hashlib.sha256(raw).hexdigest() != entry['sha256']:
        raise ValueError('missing or changed artifact')
    return raw


def judge(root, record):
    result = dict(valid=False, delivery=False, silence=False, comprehension=False, isolation=False, race_loss=False)
    try:
        trace = json.loads(artifact(root, record, 'trace'))
        result['race_loss'] = trace.get('snapshot_missing') is True
        artifact(root, record, 'audio')
        words = artifact(root, record, 'transcript').decode().lower()
        result['valid'] = bool(words.strip()) and trace['call_completed'] is True
        stages = [trace[k] for k in ('prepared', 'sent', 'consumed')]
        binding = tuple(record[k] for k in ('call', 'agent', 'conversation', 'revision', 'digest'))
        matched = all(tuple(s[k] for k in ('call', 'agent', 'conversation', 'revision', 'digest')) == binding for s in stages)
        result['delivery'] = matched and record['path'] == 'kotlin-iroh-adapter-personaplex'
        result['silence'] = trace['pre_speech_audio_packets'] == 0 and trace['speech_observation_ms'] >= 1000
        result['isolation'] = matched and trace['late_injections'] == 0 and trace['seed_prefill'] is False
        if not result['race_loss']:
            result['comprehension'] = understood(words, record['expected'], record['options'])
    except (KeyError, ValueError, OSError, TypeError):
        pass
    return result


def evaluate(root, records):
    results = [judge(root, row) for row in records]
    positives = [(row, result) for row, result in zip(records, results) if row.get('control') is False]
    controls = [(row, result) for row, result in zip(records, results) if row.get('control') is True]
    orders = {row.get('order') for row, _ in positives}
    complete = len(positives) + len(controls) == len(records) and len(controls) >= 1
    complete = complete and len(orders) == 2 and None not in orders
    complete = complete and all(sum(row.get('order') == order for row, _ in positives) >= 3 for order in orders)
    complete = complete and len({row.get('conversation') for row, _ in positives}) == len(positives)
    complete = complete and all(all(result[k] for k in ('valid', 'delivery', 'silence', 'comprehension', 'isolation'))
                                and not result.get('race_loss', False) for _, result in positives)
    complete = complete and all(result['valid'] and not result.get('race_loss', False)
                                and not result['comprehension'] for _, result in controls)
    return dict(passed=complete, race_losses=sum(result.get('race_loss', False) for result in results), trials=results)


if __name__ == '__main__':
    source = Path(sys.argv[1])
    verdict = evaluate(source.parent, json.loads(source.read_text()))
    print(json.dumps(verdict, indent=2))
    sys.exit(0 if verdict['passed'] else 1)

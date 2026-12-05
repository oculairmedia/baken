#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
python3 - <<'PY'
import json
from pathlib import Path

p = Path('docs/reference/contracts/fixtures/proactive-voice-reply/v1.json')
d = json.loads(p.read_text())
r, g = d['result'], d['grant']
assert r['version'] == 1
assert all(isinstance(r[k], str) and r[k] for k in (
    'result_id', 'task_id', 'conversation_id', 'producer_agent_id', 'completed_at'))
assert g['task_id'] == r['task_id'] and g['device_id'] and g['headset_id']
assert g['status'] == 'available' and d['speaker_outcome'] == 'UNCERTAIN'
assert d['synthetic_evidence']
for row in d['synthetic_evidence']:
    assert row['metric'] in {'owner_rejection', 'household_false_accept', 'replay_accept'}
    assert row['reply_length'] and row['mic_route'] and row['population'] == 'synthetic'
    assert 0 <= row['events'] <= row['trials'] and row['trials'] > 0
    b = row['confidence_bound']
    assert b['method'] and 0 < b['level'] < 1
    assert 0 <= b['lower'] <= row['events'] / row['trials'] <= b['upper'] <= 1
print('PASS: proactive voice v1 fixture')
PY

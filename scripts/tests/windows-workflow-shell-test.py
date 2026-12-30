"""Windows defaults to PowerShell; require multiline scripts to name a shell."""
from pathlib import Path

import yaml


workflows = Path(__file__).resolve().parents[2] / '.github/workflows'
missing = []
for path in sorted(workflows.glob('*.y*ml')):
    for name, job in yaml.safe_load(path.read_text(encoding='utf-8'))['jobs'].items():
        if 'windows' not in str(job.get('runs-on')).lower():
            continue
        for index, step in enumerate(job.get('steps', []), 1):
            if '\n' in step.get('run', '').strip() and not step.get('shell'):
                missing.append(f"{path.name}: {name}: {step.get('name', index)}")
if missing:
    raise SystemExit('Explicit shell required:\n' + '\n'.join(missing))

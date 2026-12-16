"""Reject a wrapper distribution missing the active-turn relay before cutover."""

import argparse
from pathlib import Path
from zipfile import ZipFile


def verify(distribution: Path) -> None:
    root = 'com/letta/mobile/data/controller/'
    with ZipFile(distribution / 'lib' / 'sharedLogic-jvm.jar') as jar:
        relay = jar.read(root + 'node/iroh/IrohNodeConnection.class')
        controller = jar.read(root + 'DefaultAppServerController.class')
        if b'acknowledgeSteeredInput' not in relay or b'getActiveInputs' not in controller:
            raise SystemExit('Missing active-turn steering relay or controller binding')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('distribution', type=Path)
    verify(parser.parse_args().distribution)

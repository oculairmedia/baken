"""Reject a wrapper distribution missing the active-turn relay before cutover."""

import argparse
from pathlib import Path
from zipfile import ZipFile


def verify(distribution: Path) -> None:
    root = 'ca/oculair/baken/data/controller/'
    with ZipFile(distribution / 'lib' / 'sharedLogic-jvm.jar') as jar:
        relay = jar.read(root + 'node/iroh/IrohNodeConnection.class')
        controller = jar.read(root + 'DefaultAppServerController.class')
        # The object activeInputs() returns is a class of its own; it submits to the running turn.
        bound = [jar.read(name) for name in jar.namelist() if name.startswith(root + 'DefaultAppServerController$activeInputs$')]
    acknowledges = b'acknowledgeSteeredInput' in relay and b'activeInputs$' in relay
    offers = b'activeInputs$' in controller and any(b'submitInputToActiveTurn' in code for code in bound)
    if not (acknowledges and offers):
        raise SystemExit('Missing active-turn steering relay or controller binding')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('distribution', type=Path)
    verify(parser.parse_args().distribution)

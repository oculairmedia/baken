import argparse

from .server import run

parser = argparse.ArgumentParser(
    prog="python -m amphion_plugin",
    description="AmphionLive voice backend plugin (Voice Backend Plugin v1). Loopback only; does not start AmphionLive.",
    epilog="Configured by environment: AMPHION_PLUGIN_HOST, AMPHION_PLUGIN_PORT, AMPHION_URL, AMPHION_MAX_SESSIONS, "
    "AMPHION_SETUP_TIMEOUT_MS, AMPHION_USER_ASR, AMPHION_BARGE_SIGNALS, AMPHION_TOKENIZER_JSON, AMPHION_ALLOW_NULL_PERSONA "
    "(test only). Full reference: the amphion_plugin package docstring.",
)
parser.parse_args()
run()

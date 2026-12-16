"""One offline English utterance. stdin: 16 kHz mono s16le; stdout: UTF-8 events."""

import array
from pathlib import Path
import sys


def send(event, text=""):
    clean = " ".join(text.split())
    print(event + ("\t" + clean if clean else ""), flush=True)


def recognize():
    import moonshine_voice as moonshine

    model = Path(__file__).parent / sys.argv[1]
    if not model.is_dir():
        raise FileNotFoundError("Missing local speech model")
    with moonshine.Transcriber(model, moonshine.ModelArch.MEDIUM_STREAMING, update_interval=0.25) as engine:
        with engine.create_stream() as stream:
            stream.start()
            send("READY")
            previous = ""
            pending = 0
            while data := sys.stdin.buffer.read(2560):
                samples = array.array("h", data)
                if sys.byteorder != "little":
                    samples.byteswap()
                stream.add_audio([sample / 32768 for sample in samples], 16000)
                pending += len(samples)
                if pending < 5120:
                    continue
                pending = 0
                lines = stream.update_transcription().lines
                text = " ".join(line.text for line in lines).strip()
                if text and lines[-1].is_complete:
                    break
                if text and text != previous:
                    send("PARTIAL", text)
                    previous = text
            result = stream.stop()
            final = " ".join(line.text for line in result.lines).strip()
            send("FINAL" if final else "EMPTY", final)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        recognize()
    except Exception:
        send("ERROR")
        sys.exit(1)

"""One Gradle run whose time limit starts when it gets a build slot, not while it waits for one."""
import os
import signal
import subprocess as sp
import time
from threading import Timer

TIMED_OUT = 124
SLOT_ACQUIRED = ("[gradle-slot] acquired slot ", "[remote-gate] acquired Windows slot ")


def stop(proc):
    if os.name != "posix":
        sp.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)])
        return
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass


class Deadline:
    """Stops [proc] after [limit] seconds, counted from the first line that says it got its slot."""

    def __init__(self, proc, limit):
        self.proc, self.expired, self.started = proc, False, None
        self.timer = Timer(limit, self.expire)

    def expire(self):
        self.expired = True
        stop(self.proc)

    def see(self, line):
        if self.started is None and line.startswith(SLOT_ACQUIRED):
            self.started = time.monotonic()
            self.timer.start()


def follow(proc, deadline):
    try:
        for line in proc.stdout:
            deadline.see(line)
            print(line, end="", flush=True)
        return proc.wait()
    except BaseException:
        stop(proc)
        raise
    finally:
        deadline.timer.cancel()


def run_build(tasks, cwd, limit=900):
    """Exit code (124 for the limit), seconds waited, seconds built."""
    queued = time.monotonic()
    command = ["bash", "-c", 'exec gradle-slot ./gradlew -Parchitecture.strict=true "$@"', "prove", *tasks]
    with sp.Popen(
        command, cwd=cwd, stdout=sp.PIPE, stderr=sp.STDOUT, text=True, errors="replace",
        start_new_session=os.name == "posix",
    ) as proc:
        deadline = Deadline(proc, limit)
        rc = follow(proc, deadline)
    end = time.monotonic()
    started = deadline.started or end
    return TIMED_OUT if deadline.expired else rc, round(started - queued), round(end - started)

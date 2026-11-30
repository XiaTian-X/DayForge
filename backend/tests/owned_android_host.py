"""Start the isolated backend with its Python process as the signal owner."""

from pathlib import Path
import subprocess


def start_owned_host(backend: Path, arguments, *, cwd, env, log, timeout):
    # Finish resolving the locked environment before there is a process group
    # to stop. Both group signals and direct signals then reach the same owner.
    subprocess.run(
        ["uv", "sync", "--frozen", "--project", str(backend)],
        cwd=cwd,
        env=env,
        stdout=log,
        stderr=subprocess.STDOUT,
        check=True,
        timeout=timeout,
    )
    return subprocess.Popen(
        [str(backend / ".venv" / "bin" / "python"), *arguments],
        cwd=cwd,
        env=env,
        stdout=log,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )

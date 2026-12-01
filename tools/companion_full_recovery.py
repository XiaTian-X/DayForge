"""Ownership and immutable cleanup for the companion session. No automatic rerun of interrupted tests."""
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import uuid

from tools.run_android_tests import COVERAGE_INPUT, RESULTS, TARGET, TEST_PACKAGE, digest, discover
from tools.run_command_process_gates import Host


class RecoveryUnsafe(ValueError):
    """A previous owner/resource may still be live. Stop before any device cleanup."""


def _require(condition, message):
    if not condition:
        raise RecoveryUnsafe(message)


def _read(path):
    _require(path.resolve() == path and path.is_file(), f"Missing or linked recovery record: {path}")
    return json.loads(path.read_text())


def _write(path, value):
    raw = (json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as file:
        tmp = Path(file.name)
        file.write(raw)
        file.flush()
        os.fsync(file.fileno())
    try:
        os.link(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def _binding(root):
    session = _read(root / "session.json")["session_id"]
    _require(str(uuid.UUID(session)) == session, "Invalid companion session identity")
    return {"format": 1, "run_id": root.name, "session_id": session}


def _owner_path(log):
    return log.with_name(log.name + ".owner.json")


def record_owner(log: Path, process):
    """Called immediately after Popen(start_new_session=True), under the process owner's existing finally."""
    area = log.parent
    root = area.parent if re.fullmatch(r"shard-[012]-backend", area.name) else area
    record = {**_binding(root), "log": str(log.relative_to(root)), "pid": process.pid, "pgid": process.pid}
    # Popen returns after the child's setsid/exec handshake. Even an already exited child had this group.
    _write(_owner_path(log), record)


def _ended(root, log):
    if not log.exists() and not _owner_path(log).exists():
        return None
    record = _read(_owner_path(log))
    pid = record["pid"]
    _require(record == {**_binding(root), "log": str(log.relative_to(root)), "pid": pid, "pgid": pid}
             and type(pid) is int and pid > 1, "Unbound child process-group receipt")
    try:
        os.killpg(pid, 0)
    except ProcessLookupError:
        return pid
    raise RecoveryUnsafe(f"Prior process group {pid} still exists for {log.name}; preserve device and evidence")


def _device_idle(gate, fixture):
    host = Host(gate.adb, gate.serial, gate.run, 60)
    _require(not host.pids(), "Prior isolated target is still running; preserve device and evidence")
    ports = set()
    for label, name, key in (("joint-reverse", "joint-backend", "url"),
                             ("recovery-reverse-source", "recovery-backend", "source_url"),
                             ("recovery-reverse-restored", "recovery-backend", "restored_url")):
        if (fixture / (label + ".log")).exists():
            ready = _read(fixture / name / "ready.json")
            match = re.fullmatch(r"http://127\.0\.0\.1:([1-9][0-9]{3,4})", ready[key])
            _require(match and 1024 <= int(match[1]) <= 65535, "Unknown previously owned reverse port")
            ports.add("tcp:" + match[1])
    if ports:
        # Keep unrelated forwards out of the archive. A surviving mapping is still an outstanding resource.
        for row in host.text("reverse", "--list").splitlines():
            fields = row.split()
            _require(len(fields) == 3, "Cannot establish reverse ownership after interruption")
            _require(fields[-2] not in ports, "A prior shard reverse port is still allocated")
    return sorted(ports)


def recover_unsealed_shard(gate, index):
    """Preserve a partial trial and allow later independent shards only after settling ownership."""
    try:
        return _recover(gate, index)
    except RecoveryUnsafe:
        raise
    except Exception as error:
        raise RecoveryUnsafe(f"Cannot settle interrupted shard {index}: {error}") from error


def _recover(gate, index):
    root = gate.run
    _require(type(index) is int and 0 <= index <= 2, "Invalid interrupted shard index")
    name = f"shard-{index}"
    fixture = root / (name + "-backend")
    _require(fixture.is_dir() and fixture.resolve() == fixture and not (root / (name + "-capture.json")).exists(),
             "Expected an allocated unsealed original shard")
    terminal = root / (name + "-interrupted.json")
    binding = {**_binding(root), "shard_index": index, "status": "interrupted_unsealed"}
    logs = [root / (name + ".log"), fixture / "joint-backend-process.log", fixture / "recovery-backend-process.log"]
    groups = {}
    for log in logs:
        pid = _ended(root, log)
        if pid is not None:
            groups[str(log.relative_to(root))] = pid
    # A log with no owner is an unresolved launch window, including an interrupted uv sync.
    def pins():
        result = {}
        for label, pattern in (("results", "TEST-*.xml"), ("coverage", "*.ec")):
            for path in sorted((root / (name + "-" + label)).rglob(pattern)):
                _require(path.resolve() == path and path.is_file(), "Linked interrupted output")
                # A hard kill may leave empty XML/EC. Retain its exact original bytes as incomplete.
                result[str(path.relative_to(root))] = digest(path) if path.stat().st_size else hashlib.sha256(b"").hexdigest()
        return result

    if terminal.exists():
        record = _read(terminal)
        _require(all(record[k] == v for k, v in binding.items()) and record["terminated_groups"] == groups
                 and record["artifact_sha256"] == pins() and record["target_absent"] is True,
                 "Wrong or changed interrupted-shard receipt")
        return record
    ports = _device_idle(gate, fixture)
    started = root / (name + "-started.json")
    has_execution = str(logs[0].relative_to(root)) in groups
    if started.exists():
        begin = _read(started)
        _require(begin["run_id"] == root.name and begin["session_id"] == binding["session_id"]
                 and begin["shard_index"] == index, "Cannot attribute residual UTP outputs to this shard")
    _require(not has_execution or started.exists(), "Missing original shard start receipt")
    later_started = any((root / f"shard-{i}-started.json").exists() for i in range(index + 1, 3))
    if has_execution and not later_started:
        # The started receipt precedes rotation of stale results. The Gradle group is created only after that
        # rotation returned. If both destinations exist, the shared build output cannot be attributed safely.
        for relative, label in ((RESULTS, "results"), (COVERAGE_INPUT, "coverage")):
            shared = gate.build / relative
            archived = root / f"{name}-{label}"
            if shared.exists():
                _require(not archived.exists(), f"Ambiguous residual {label}; preserve both outputs")
                gate.rotate(relative, archived.name)
    record = {**binding, "terminated_groups": groups, "released_reverse_ports": ports,
              "execution_started": has_execution, "target_absent": True, "artifact_sha256": pins()}
    _write(terminal, record)
    return record


def verify_sealed_shard_backend(gate, index):
    """A native capture precedes backend shutdown. Do not infer the latter from the former."""
    try:
        return _settled_backend(gate, index)
    except RecoveryUnsafe:
        raise
    except Exception as error:
        raise RecoveryUnsafe(f"Cannot settle sealed shard {index} backend: {error}") from error


def _settled_backend(gate, index):
    from tools.android_joint_backend import (
        JOINT_CLASS, JOINT_MATERIAL_CLASS, JOINT_RECOVERY_401_CLASS, JOINT_RECOVERY_CLASS, JOINT_SCHEDULER_CLASS,
    )
    from tools.companion_full_results import EVIDENCE_ERRORS, backend_proof

    root = gate.run
    _require(type(index) is int and 0 <= index <= 2, "Invalid sealed shard index")
    name = f"shard-{index}"
    fixture = root / (name + "-backend")
    _require(fixture.is_dir() and fixture.resolve() == fixture, "Missing original allocated backend directory")
    binding = _binding(root)
    capture_path = root / (name + "-capture.json")
    capture = _read(capture_path)
    _require(capture["run_id"] == binding["run_id"] and capture["session_id"] == binding["session_id"]
             and capture["shard_index"] == index, "Native capture from another session or shard")
    proof = root / f"ordinary-partition-{index}.log"
    _require(digest(proof) == capture["discovery_sha256"], "Native capture no longer binds the original discovery")
    methods = discover(proof.read_text())
    try:
        pins = backend_proof(root, index, methods)
        return {**binding, "shard_index": index, "status": "backend_complete", "proof": pins}
    except EVIDENCE_ERRORS as problem:
        incomplete = str(problem)

    classes = {cls for cls, _ in methods}
    logs = [root / (name + ".log")]
    if classes & {JOINT_CLASS, JOINT_MATERIAL_CLASS, JOINT_RECOVERY_401_CLASS, JOINT_SCHEDULER_CLASS}:
        logs.append(fixture / "joint-backend-process.log")
    if JOINT_RECOVERY_CLASS in classes:
        logs.append(fixture / "recovery-backend-process.log")
    # Every launched Gradle/peer owner must be accounted for, even an unexpected peer.
    for label in ("joint-backend-process.log", "recovery-backend-process.log"):
        if (fixture / label).exists() and fixture / label not in logs:
            logs.append(fixture / label)
    groups = {}
    for log in logs:
        pid = _ended(root, log)
        _require(pid is not None, "Missing original owner for sealed native capture: " + log.name)
        groups[str(log.relative_to(root))] = pid
    record = {**binding, "shard_index": index, "status": "backend_incomplete",
              "native_capture_sha256": digest(capture_path), "terminated_groups": groups,
              "backend_problem": incomplete}
    terminal = fixture / "interrupted-backend.json"
    if terminal.exists():
        previous = _read(terminal)
        _require(all(previous[k] == v for k, v in record.items()) and previous["target_absent"] is True,
                 "Changed interrupted backend evidence")
        return previous
    ports = _device_idle(gate, fixture)
    record.update(target_absent=True, released_reverse_ports=ports)
    _write(terminal, record)
    return record


def _cleanup_record(root, prefix):
    _require(prefix == "final" or re.fullmatch(r"final-resume-[0-9a-f]{32}", prefix), "Invalid final-cleanup prefix")
    hashes = {}

    def content(name):
        path = root / (prefix + "-" + name + ".log")
        _require(path.resolve() == path and path.is_file(), "Missing raw final cleanup: " + path.name)
        data = path.read_bytes()
        hashes[path.name] = hashlib.sha256(data).hexdigest()
        return data.decode()

    content("stop-testbed")
    for label, package in (("tests", TEST_PACKAGE), ("testbed", TARGET)):
        lines = content("packages-" + label).splitlines()
        _require(all(row.startswith("package:") for row in lines), "Malformed final package listing")
        if "package:" + package in lines:
            _require(content("uninstall-" + label).strip() == "Success", "Unsuccessful isolated package uninstall")
        _require(not content("absent-" + package).strip(), "Isolated package remains after final cleanup")
    return {**_binding(root), "prefix": prefix, "cleanup_completed": True, "logs_sha256": hashes}


def validate_final_cleanup(root, *, session_id):
    """Recheck the exact signed-off cleanup prefix and all original (possibly empty) stdout logs."""
    record = _read(root / "final-cleanup.json")
    _require(record["session_id"] == session_id and record == _cleanup_record(root, record["prefix"]),
             "Original final cleanup differs from its session receipt")
    return record


def final_cleanup(gate, clean_callable):
    root = gate.run
    if (root / "final-cleanup.json").exists():
        return validate_final_cleanup(root, session_id=_binding(root)["session_id"])
    prefix = "final-resume-" + uuid.uuid4().hex if any(root.glob("final-*.log")) else "final"
    clean_callable(gate, prefix)
    result = _cleanup_record(root, prefix)
    _write(root / "final-cleanup.json", result)
    return result

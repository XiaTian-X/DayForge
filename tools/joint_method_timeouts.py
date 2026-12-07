"""Effective JUnit timeouts for the five real-backend phone journeys."""
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from tools.android_joint_backend import JOINT_CLASS

DEFAULT_MS = 150_000
METHOD_TIMEOUTS = {
    "realForwardTimerContinuesAcrossActualSync": 180_000,
    "realCountdownTimerContinuesAcrossActualSync": 180_000,
    "realMixedCoreFactsKeepGoalMetricLinksAndBothCountModes": 180_000,
    "realDurableCountCommandRequiredMetricAckReplayAndColdDelivery": DEFAULT_MS,
    "realOnceUndoAndOfflineChallengeRestartRetainOriginalFacts": DEFAULT_MS,
}
SOURCE = "android/app/src/androidTest/java/" + JOINT_CLASS.replace(".", "/") + ".kt"
DESCRIPTOR = ("L" + JOINT_CLASS.replace(".", "/") + ";").encode()


def frozen_source_timeouts(root):
    """Historical and current candidates both have exactly the original five methods."""
    text = (root / SOURCE).read_text()
    found = re.findall(r"^\s*@Test(?:\(timeout\s*=\s*([0-9_]+)\))?\s+fun\s+(\w+)\(\)", text, re.M)
    methods = {name: int(timeout) if timeout else DEFAULT_MS for timeout, name in found}
    legacy = dict.fromkeys(METHOD_TIMEOUTS, DEFAULT_MS)
    if (len(found) != len(METHOD_TIMEOUTS) or set(methods) != set(METHOD_TIMEOUTS)
            or methods not in (legacy, METHOD_TIMEOUTS)):
        raise ValueError("Unexpected joint journey identities or timeouts in frozen source")
    return methods


def annotations_from_dump(lines):
    """dexdump prints a class's runtime annotations before its descriptor."""
    annotations = []
    pending_method = None
    annotation_class = definition_class = None
    for line in lines:
        if line.startswith(b"Class #"):
            match = re.fullmatch(rb"Class #(\d+) annotations:\s*", line)
            if match:
                annotation_class = match[1]
                annotations = []
                pending_method = None
            else:
                match = re.fullmatch(rb"Class #(\d+)\s+-\s*", line)
                definition_class = match[1] if match else None
            continue
        if line.startswith(b"Annotations on "):
            match = re.fullmatch(rb"Annotations on method #\d+ '(\w+)'\s*", line)
            pending_method = match[1].decode() if match else None
        elif line.startswith(b"  VISIBILITY_RUNTIME Lorg/junit/Test;"):
            annotations.append((pending_method, line))
        elif line.startswith(b"  Class descriptor  : "):
            if line.strip() == b"Class descriptor  : '" + DESCRIPTOR + b"'":
                if definition_class is None or definition_class != annotation_class:
                    raise ValueError("Missing joint-class DEX annotations")
                methods = {}
                for name, annotation in annotations:
                    match = re.fullmatch(rb"  VISIBILITY_RUNTIME Lorg/junit/Test;(?: timeout=(\d+))?\s*", annotation)
                    if not name or not match or name in methods:
                        raise ValueError("Invalid JUnit method annotation in joint DEX class")
                    methods[name] = int(match[1]) if match[1] else DEFAULT_MS
                yield methods
            pending_method = None


def apk_timeouts(apk, expected):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidates = [p for p in (Path(sdk) / "build-tools").glob("*/dexdump")
                  if re.fullmatch(r"\d+\.\d+\.\d+", p.parent.name)] if sdk else []
    if not candidates:
        raise ValueError("Android SDK build-tools dexdump is required for joint APK verification")
    executable = max(candidates, key=lambda p: tuple(map(int, p.parent.name.split("."))))
    found = []
    with ZipFile(apk) as archive, TemporaryDirectory() as directory:
        for member in archive.infolist():
            if not re.fullmatch(r"classes(?:[2-9]|[1-9]\d+)?\.dex", member.filename):
                continue
            # Type references can be in several dex files. Only the declaring class counts.
            data = archive.read(member)
            if DESCRIPTOR + b"\0" not in data:
                continue
            dex = Path(directory) / "candidate.dex"
            dex.write_bytes(data)
            del data
            with subprocess.Popen([str(executable), "-a", "-n", str(dex)], stdout=subprocess.PIPE) as proc:
                try:
                    found.extend(annotations_from_dump(proc.stdout))
                finally:
                    proc.stdout.close()
                if proc.wait() != 0:
                    raise ValueError("Android SDK rejected the joint-test DEX")
    if found != [expected]:
        raise ValueError("Signed test APK has different joint methods or JUnit timeouts")
    return found[0]

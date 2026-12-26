# SPDX-License-Identifier: GPL-3.0-or-later
"""Read only the known outcomes of local sideload tests on a clean iOS root."""
import json

IPAS = ("LaunchProbe-1.ipa", "LaunchProbe-2.ipa", "DevProbe.ipa", "CameraProbe.ipa",
        "GroupProbe-1.ipa", "GroupProbe-2.ipa", "IsolationProbe-1.ipa", "AppFinder.ipa")
BUILDS = (1, 1, 2)
GROUP_ERRORS = {b"G": "group unavailable", b"S": "suite unavailable", b"P": "persistence mismatch",
                b"F": "group file missing", b"H": "group preference missing", b"L": "private preference differs",
                b"U": "group preference differs", b"D": "group file differs",
                b"M": "private marker missing", b"R": "file read failed", b"-": "unexpected result"}


def result_file(mobile, name):
    apps = mobile / "Containers/Data/Application"
    paths = list(apps.glob("*/Documents/" + name))
    if len(paths) != 1:
        return None
    path = paths[0]
    if any(p.is_symlink() for p in (path, path.parent, path.parent.parent)) or not path.is_file():
        return None
    return path


def trial_record(mobile, number=1):
    path = result_file(mobile, "LaunchTrials.json")
    if path is None or not 1 <= number <= len(BUILDS):
        return {}
    try:
        with path.open("rb") as stream:
            data = stream.read(4097)
        runs = json.loads(data) if len(data) <= 4096 else None
    except (OSError, ValueError, RecursionError):
        return {}
    if not isinstance(runs, list) or len(runs) != number:
        return {}
    for run, version in zip(runs, BUILDS):
        if not isinstance(run, dict) or type(run.get("build")) is not int or run["build"] != version:
            return {}
        if any(type(run.get(key, 0)) is not int or run.get(key, 0) < 0 for key in ("taps", "seconds")):
            return {}
    if any(r.get("lateTap") is not True or r.get("seconds", 0) < 30 or r.get("taps", 0) < 2 for r in runs[:-1]):
        return {}
    return runs[-1]


def group_status(mobile, number, isolated=False):
    """Distinguish an earlier launch's marker from the current run."""
    name = "IsolationProbe-result" if isolated else "GroupProbe-result"
    path = result_file(mobile, name)
    if path is None or not 1 <= number <= len(BUILDS):
        return None
    try:
        with path.open("rb") as stream:
            state = stream.read(2)
    except OSError:
        return None
    if isolated:
        return "isolated" if state == b"+" else "unexpected group access or invalid marker"
    if state == str(number).encode("ascii"):
        return "persisted" if number > 1 else "created"
    if number > 1 and state == str(number - 1).encode("ascii"):
        return None
    return GROUP_ERRORS.get(state, "unexpected marker")

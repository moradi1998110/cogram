#!/usr/bin/env python3
"""Prints JaCoCo's reports as a Markdown table, one row for each area of Phogram's code.

Usage: coverage-summary.py COVERAGE.xml...

Fails when a report is missing or an area names a class the reports do not have, so that a renamed class or a moved
build folder cannot pass for "nothing to cover".
"""
import collections
import sys
import xml.etree.ElementTree as ElementTree

COGRAM = "org/telegram/cogram/"
ENGINE = "eu/siacs/conversations/"

# Nested classes count with the class around them.
AREAS = [
    ("Polls, checklists, timed media", COGRAM, ["Polls", "TodoLists", "TimedMedia"]),
    ("Lock state, passcode, media encryption", COGRAM, ["LockMachine", "PasscodeHash", "MediaCrypt"]),
    ("Stories, posts, drawing files", COGRAM, ["Stories", "Posts", "drawings/DrawingFormats"]),
    ("Uploads, scheduled messages, settings", COGRAM, ["UploadParts", "ScheduledMessages", "EncryptedPreferences"]),
    ("Send queues, crash reports", COGRAM, ["ChatQueues", "Tombstone"]),
    ("Gateway", COGRAM, ["CogramGateway"]),
    ("Backend", COGRAM, ["XmppBackend"]),
    ("Keys and strict lock (checked on emulators)", COGRAM,
     ["ContentKey", "DataKey", "ContentColumns", "DataVault", "MediaVault", "StrongLock"]),
    ("Message and contact ids (checked on emulators)", COGRAM, ["XmppIdMap"]),
    ("Engine: OMEMO", ENGINE, ["crypto/axolotl/AxolotlService", "crypto/axolotl/XmppAxolotlMessage"]),
    ("Engine: incoming messages", ENGINE, ["parser/MessageParser"]),
]


def read(paths):
    """Each top-level class's counters: {name: {"BRANCH": [covered, all], "LINE": [covered, all]}}."""
    classes = {}
    for path in paths:
        found = 0
        for element in ElementTree.parse(path).getroot().iter("class"):
            found += 1
            name = element.get("name").split("$")[0]
            counters = classes.setdefault(name, collections.defaultdict(lambda: [0, 0]))
            for counter in element.findall("counter"):
                covered = int(counter.get("covered"))
                total = counters[counter.get("type")]
                total[0] += covered
                total[1] += covered + int(counter.get("missed"))
        if not found:
            raise SystemExit(f"{path} lists no classes: were they compiled where gradle/coverage.gradle looks?")
    return classes


def row(name, counters):
    cells = [name]
    for kind in ("BRANCH", "LINE"):
        covered = sum(c[kind][0] for c in counters)
        total = sum(c[kind][1] for c in counters)
        cells.append(f"{100 * covered / total:.1f}% ({covered}/{total})" if total else "-")
    return "| " + " | ".join(cells) + " |"


def main(paths):
    if not paths:
        raise SystemExit(__doc__)
    classes = read(paths)
    print("### Unit test coverage\n")
    print("| Area | Branches | Lines |")
    print("|---|---|---|")
    missing = []
    for area, package, names in AREAS:
        missing += [package + name for name in names if package + name not in classes]
        print(row(area, [classes[package + name] for name in names if package + name in classes]))
    print(row("All of Phogram's own code", [c for name, c in classes.items() if name.startswith(COGRAM)]))
    print(row("All of the engine", [c for name, c in classes.items() if not name.startswith(COGRAM)]))
    print("\nA covered line only ran in a test; it is not proven right.")
    if missing:
        raise SystemExit("not in the reports: " + ", ".join(missing))


if __name__ == "__main__":
    main(sys.argv[1:])

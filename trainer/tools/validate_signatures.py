"""Check the shipped signatures still match this client, exactly once each.

Run after a client update, or after adding a signature by hand. A pattern that
has become ambiguous is the dangerous case - it still "matches", so a trainer
that took the first hit would patch the wrong function. The trainer's own
scan_one refuses ambiguous matches at runtime for the same reason; this is the
offline version, so a broken signature is found before the game is started
rather than as a silent `n/a` in the menu.

Exit status is 0 when every pattern is unique.

    python validate_signatures.py
    python validate_signatures.py --exe path\\to\\theHunter.exe
"""

import argparse
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from find_signatures import Image, count_matches, DEFAULT_EXE  # noqa: E402

DEFAULT_SIGS = os.path.join(HERE, "..", "py", "trainer", "signatures.json")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--exe", default=DEFAULT_EXE)
    parser.add_argument("--signatures", default=DEFAULT_SIGS)
    args = parser.parse_args(argv)

    if not os.path.isfile(args.exe):
        print("error: %s not found" % args.exe, file=sys.stderr)
        return 2
    if not os.path.isfile(args.signatures):
        print("error: %s not found" % args.signatures, file=sys.stderr)
        return 2

    img = Image(args.exe)
    with open(args.signatures) as fh:
        sigs = json.load(fh)

    print("validating %s" % os.path.abspath(args.signatures))
    print("against    %s\n" % os.path.abspath(args.exe))

    ok = bad = pending = 0
    for name, d in sorted(sigs.items()):
        if name.startswith("_") or not isinstance(d, dict):
            continue
        pattern = d.get("pattern")
        if not pattern:
            pending += 1
            continue
        n = count_matches(img, pattern)
        if n == 1:
            verdict, ok = "unique", ok + 1
        elif n == 0:
            verdict, bad = "NOT FOUND", bad + 1
        else:
            verdict, bad = "AMBIGUOUS (%d)" % n, bad + 1
        print("  %-30s %-16s %s" % (name, verdict, d.get("note", "")[:44]))

    print("\n%d unique, %d broken, %d awaiting offsets" % (ok, bad, pending))
    if bad:
        print("\nRegenerate a broken one with:\n"
              "    python find_signatures.py --skip \"CClass::Method\"")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())

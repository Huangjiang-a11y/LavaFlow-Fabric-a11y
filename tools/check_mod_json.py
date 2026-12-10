#!/usr/bin/env python3
"""Reads fabric.mod.json out of a built mod jar and checks it is what it claims.

Why this exists: the mod json is generated at build time, and generating it can go wrong in ways a
successful compile cannot see. The first attempt at substituting the version used Gradle's expand(),
whose Groovy template engine interpreted the description's ``\\n`` escape into a real newline and
wrote a file that is not valid JSON at all. Gradle was happy, the jar was produced, the workflow was
green -- and the launcher would have refused to read it. Nothing in the pipeline opened the produced
file, so nothing noticed.

Usage: check_mod_json.py <jar> <expected version>
"""

import json
import sys
import zipfile


def fail(message):
    print("error: " + message, file=sys.stderr)
    sys.exit(1)


def main():
    if len(sys.argv) != 3:
        fail("usage: check_mod_json.py <jar> <expected version>")
    jar, expected = sys.argv[1], sys.argv[2]

    try:
        with zipfile.ZipFile(jar) as archive:
            try:
                raw = archive.read("fabric.mod.json")
            except KeyError:
                fail("fabric.mod.json is not in " + jar)
    except OSError as failure:
        fail("could not open " + jar + ": " + str(failure))

    try:
        mod = json.loads(raw)
    except ValueError as failure:
        # Decoded for the message, not for parsing: the point of this branch is to show what the file
        # actually contains, which is unreadable from a JSONDecodeError alone.
        text = raw.decode("utf-8", "replace")
        fail("fabric.mod.json is not valid JSON: %s\n--- first 400 bytes ---\n%s" % (failure, text[:400]))

    version = mod.get("version")
    if version != expected:
        fail("fabric.mod.json says version %r, the project says %r" % (version, expected))

    # The usual cause of an unsubstituted placeholder: the filter never ran, so the launcher would
    # show the literal token.
    if "${" in str(version):
        fail("version still contains a template placeholder: %r" % (version,))

    print("fabric.mod.json is valid JSON; version %s" % version)


if __name__ == "__main__":
    main()

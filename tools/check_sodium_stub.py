#!/usr/bin/env python3
"""Verify that LavaFlow's Sodium compatibility stubs still match the real Sodium jar.

The stub in src/sodiumStub exists only to compile the compatibility mixins without a Sodium
artifact. Nothing at build time can catch it going out of date: a stub that declares a member the
real class no longer has compiles cleanly and then fails inside a mixin at runtime, which is how a
VkCommandBuffer field that Sodium had already removed went unnoticed until the game was launched.

So the check is done against a real jar instead:

    python3 tools/check_sodium_stub.py sodium.jar

Exit code is 0 when every referenced member exists with the expected shape, 1 otherwise.
"""
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

TARGET = "net/caffeinemc/mods/sodium/client/gpu/device/backend/DrawBackend"

REPO = Path(__file__).resolve().parent.parent
STUB = REPO / "src/sodiumStub/java/net/caffeinemc/mods/sodium/client/gpu/device/backend/DrawBackend.java"
CONSUMERS = [
    REPO / "src/minecraft/java/dev/lavaflow/minecraft/sodium/LavaFlowSodium.java",
    REPO / "src/minecraft/java/dev/lavaflow/minecraft/sodium/mixin/DrawBackendMixin.java",
]


def find_javap() -> str:
    """Prefer the JDK the build uses.

    On CI, /usr/bin/javap may belong to a stock JDK older than the one Minecraft needs, and javap
    refuses class files newer than itself. JAVA_HOME is what setup-java points at, so it wins.
    """
    home = os.environ.get("JAVA_HOME")
    if home:
        candidate = Path(home) / "bin" / ("javap.exe" if os.name == "nt" else "javap")
        if candidate.exists():
            return str(candidate)
    beside_python = Path(sys.executable).with_name("javap")
    if beside_python.exists():
        return str(beside_python)
    return shutil.which("javap") or "javap"


def javap(jar: Path, cls: str) -> str:
    """Disassemble one class out of the jar; -s prints descriptors, -p includes private members."""
    proc = subprocess.run(
        [find_javap(), "-p", "-s", "-cp", str(jar), cls.replace("/", ".")],
        capture_output=True, text=True,
    )
    if proc.returncode != 0:
        raise SystemExit(f"javap failed for {cls}:\n{proc.stderr.strip()}")
    return proc.stdout


def real_members(disassembly: str):
    """Return (enum constants, {name: [descriptor, ...]}) from javap output."""
    constants, methods = set(), {}
    name = None
    for line in disassembly.splitlines():
        line = line.strip()
        const = re.match(r"public static final \S+\.DrawBackend (\w+);", line)
        if const:
            constants.add(const.group(1))
            name = None
            continue
        decl = re.match(r"(?:public|private|protected|static|final|abstract|synchronized|native|\s)*"
                        r"[\w.$\[\]<>, ]+? (\w+)\(([^)]*)\);", line)
        if decl:
            name = decl.group(1)
            methods.setdefault(name, [])
            continue
        desc = re.match(r"descriptor: \((.*)\)(\S+)", line)
        if desc and name:
            methods[name].append(f"({desc.group(1)}){desc.group(2)}")
            name = None
    return constants, methods


def stub_constants() -> set:
    text = STUB.read_text(encoding="utf-8")
    body = text.split("{", 1)[1]
    return {m for m in re.findall(r"^\s{4}([A-Z][A-Z0-9_]*)\s*[,;]", body, re.M)}


def main() -> int:
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    jar = Path(sys.argv[1])
    if not jar.is_file():
        raise SystemExit(f"no such jar: {jar}")

    with zipfile.ZipFile(jar) as zf:
        if TARGET + ".class" not in zf.namelist():
            print(f"FAIL: {jar} has no {TARGET}. Sodium moved or renamed the class; "
                  f"the stub and the mixin both need updating.")
            return 1

    disassembly = javap(jar, TARGET)
    constants, methods = real_members(disassembly)
    problems = []

    stub = stub_constants()
    for name in sorted(stub - constants):
        problems.append(f"stub declares constant {name}, real class does not have it")
    for name in sorted(constants - stub):
        problems.append(f"real class added constant {name}, stub does not declare it")

    if "chooseBackend" not in methods:
        problems.append("real class no longer has chooseBackend(); DrawBackendMixin targets it")
    else:
        if not any(d == "()Lnet/caffeinemc/mods/sodium/client/gpu/device/backend/DrawBackend;"
                   for d in methods["chooseBackend"]):
            problems.append(f"chooseBackend changed shape: {methods['chooseBackend']}")
        # The mixin handler is static, so the target must be static too; mixin rejects the pair
        # otherwise, and only at runtime.
        if not re.search(r"static [\w.$\[\]]+ chooseBackend\(", disassembly):
            problems.append("chooseBackend is no longer static; DrawBackendMixin injects a static handler")

    referenced = set()
    for path in CONSUMERS:
        if not path.exists():
            continue
        text = path.read_text(encoding="utf-8")
        referenced |= set(re.findall(r"DrawBackend\.([A-Z][A-Z0-9_]*)", text))
    for name in sorted(referenced - constants):
        problems.append(f"{name} is referenced by LavaFlow but missing from the real class")

    if problems:
        print(f"FAIL: {jar.name} no longer matches the stub ({TARGET})")
        for p in problems:
            print("  -", p)
        return 1

    print(f"OK: {jar.name} matches the stub "
          f"(constants {sorted(constants)}, chooseBackend present)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

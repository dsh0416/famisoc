"""Extract the first 64 cases for each official NES6502 opcode, at a fixed revision."""
from concurrent.futures import ThreadPoolExecutor
import json
import time
import urllib.request

from common import ROOT, main

REVISION = "2f6980a2d95757486c7bee24355c360e40e2a224"
COUNT = 64
OPCODES = """
00 01 05 06 08 09 0a 0d 0e 10 11 15 16 18 19 1d 1e
20 21 24 25 26 28 29 2a 2c 2d 2e 30 31 35 36 38 39 3d 3e
40 41 45 46 48 49 4a 4c 4d 4e 50 51 55 56 58 59 5d 5e
60 61 65 66 68 69 6a 6c 6d 6e 70 71 75 76 78 79 7d 7e
81 84 85 86 88 8a 8c 8d 8e 90 91 94 95 96 98 99 9a 9d
a0 a1 a2 a4 a5 a6 a8 a9 aa ac ad ae b0 b1 b4 b5 b6 b8 b9 ba bc bd be
c0 c1 c4 c5 c6 c8 c9 ca cc cd ce d0 d1 d5 d6 d8 d9 dd de
e0 e1 e4 e5 e6 e8 e9 ea ec ed ee f0 f1 f5 f6 f8 f9 fd fe
""".split()


def first_cases(response, count=COUNT):
    """Stream only the required prefix; strings may contain braces/escapes."""
    depth = 0
    quoted = escaped = False
    current = bytearray()
    cases = []
    while len(cases) < count:
        chunk = response.read(8192)
        if not chunk:
            raise ValueError("Truncated instruction corpus")
        for char in chunk:
            if depth or char == ord("{"):
                current.append(char)
            if quoted:
                if escaped:
                    escaped = False
                elif char == ord("\\"):
                    escaped = True
                elif char == ord('"'):
                    quoted = False
            elif char == ord('"'):
                quoted = True
            elif char == ord("{"):
                depth += 1
            elif char == ord("}"):
                depth -= 1
                if depth == 0:
                    cases.append(json.loads(current))
                    current.clear()
                    if len(cases) == count:
                        return cases


def import_opcode(opcode):
    destination = ROOT / "src/sim/resources/cpu/nes6502" / f"{opcode}.jsonl"
    if destination.exists() and len(destination.read_text().splitlines()) == COUNT:
        return
    url = f"https://raw.githubusercontent.com/SingleStepTests/65x02/{REVISION}/nes6502/v1/{opcode}.json"
    for attempt in range(4):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                cases = first_cases(response)
            break
        except OSError:
            if attempt == 3:
                raise
            time.sleep(1)
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(".download")
    temporary.write_text("".join(json.dumps(case, separators=(",", ":"), ensure_ascii=False) + "\n" for case in cases), encoding="utf-8")
    temporary.replace(destination)
    print(f"{opcode}: {len(cases)} vectors", flush=True)


def refresh():
    if len(OPCODES) != 151 or len(set(OPCODES)) != 151:
        raise ValueError("Official opcode manifest must contain 151 unique entries")
    with ThreadPoolExecutor(max_workers=8) as executor:
        list(executor.map(import_opcode, OPCODES))


if __name__ == "__main__":
    main(refresh)

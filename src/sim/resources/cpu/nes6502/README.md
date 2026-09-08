# Offline 2A03 instruction vectors

Source: [SingleStepTests/65x02, nes6502/v1](https://github.com/SingleStepTests/65x02/tree/2f6980a2d95757486c7bee24355c360e40e2a224/nes6502/v1).
Revision: `2f6980a2d95757486c7bee24355c360e40e2a224`.
License: MIT; upstream notice is retained in `LICENSE`.

Each JSONL file contains the first 64 scenarios of the corresponding upstream
JSON array, in original order. All 151 official opcodes are included: 9664
independent, deterministic scenarios. `scripts/import-cpu-vectors.ps1` reproduces
this subset with PowerShell 7; normal tests need no network access. Remove a
specific generated JSONL file before reimporting it (the importer resumes by
skipping files that already contain 64 lines).

This is the **NES** corpus, so ADC/SBC remain binary with D set. It is not the
generic decimal-capable 6502 corpus. JSON fields preserve upstream initial and
final CPU/RAM states and the full ordered read/write bus trace. Only whitespace
and the outer array are changed during import.

`CpuInstructionSpec` loads CPU state through a simulation-only subclass, checks
every bus address/direction/data byte, checks SYNC at instruction boundaries,
then checks PC/A/X/Y/S/P and final RAM. Read data comes from the initial RAM and
actual DUT writes, not from the expected trace. B and U are normalized when
comparing stored P; stack writes still check their exact eight bits.

The suite also checks that this sample retains all three branch lengths and
both indexed-read page-cross outcomes. These vectors cover official instructions,
not illegal instructions, interrupt-pin timing, DMA arbitration or the SoC map.
Dedicated tests cover those other interfaces where implemented. This is a
bounded sample of the upstream 10000 scenarios per opcode, not full compatibility
certification.

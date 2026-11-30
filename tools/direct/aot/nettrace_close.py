#!/usr/bin/env python3
"""Makes a .nettrace file from a process that never shut its runtime down readable by dotnet-pgo.

An engine that exits without stopping CoreCLR (Godot does) leaves the EventPipe file without its end tag, and
possibly with half a block at the end; TraceEvent then fails with "Read past end of stream". This writes a
copy cut after the last complete block and closed with the end tag. Usage: nettrace_close.py IN OUT"""
import os
import runpy
import sys

TRACE_TOOL = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "linuxfs", "overlay", "usr",
                          "local", "bin", "droiddeck-dotnet-trace")


def close(source, target, tool=TRACE_TOOL):
    module = runpy.run_path(tool)
    reader_class = next(v for v in module.values() if isinstance(v, type) and hasattr(v, "next_object"))
    reader = reader_class(source)
    reader.read()
    with open(source, "rb") as f:
        data = f.read(reader.offset)
    closed = data.endswith(b"\x01") and reader.offset == os.path.getsize(source)
    with open(target, "wb") as f:
        f.write(data if closed else data + b"\x01")
    return reader.offset, os.path.getsize(source), closed


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    kept, size, closed = close(argv[0], argv[1])
    print("nettrace_close: kept %d of %d bytes%s" % (kept, size, " (already closed)" if closed else ", end tag added"))
    return 0


if __name__ == "__main__":
    sys.exit(main())

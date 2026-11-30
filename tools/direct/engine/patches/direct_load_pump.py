#!/usr/bin/env python3
"""Lanner Direct: a main-thread resource load that waits for a loader thread keeps the rendering server's queue moving.

    direct_load_pump.py GODOT_SRC

    DROIDDECK_DIRECT_LOAD_PUMP=1   on (default off = stock)

Stock 4.5.1: ResourceLoader::load() on the main thread, for a resource a WorkerThreadPool task is already loading
(a threaded preload is open and a scene load asks for one of its files), blocks in
WorkerThreadPool::wait_for_task_completion. A loader thread that makes a rendering-server call which returns a
value waits for the main thread to flush the server's command queue, which a blocked main thread never does.
load_threaded_get() already avoids this by syncing the rendering server while it waits (_ensure_load_progress);
the plain load() path does not. With the switch on it does the same. Fails unless the anchor is found once.
"""
import os
import sys

MARK = "// Lanner Direct (direct_load_pump.py)"

OLD = """				PREPARE_FOR_WTP_WAIT
				Error wait_err = WorkerThreadPool::get_singleton()->wait_for_task_completion(load_task.task_id);
"""
NEW = """				PREPARE_FOR_WTP_WAIT
				{
					""" + MARK + """
					static const bool direct_pump = OS::get_singleton()->get_environment("DROIDDECK_DIRECT_LOAD_PUMP") == "1";
					if (direct_pump && Thread::is_main_thread()) {
						const WorkerThreadPool::TaskID direct_task = load_task.task_id;
						while (!WorkerThreadPool::get_singleton()->is_task_completed(direct_task)) {
							if (!_ensure_load_progress()) {
								break;
							}
							OS::get_singleton()->delay_usec(500);
						}
					}
				}
				Error wait_err = WorkerThreadPool::get_singleton()->wait_for_task_completion(load_task.task_id);
"""


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    path = os.path.join(sys.argv[1], "core", "io", "resource_loader.cpp")
    with open(path, encoding="utf-8") as f:
        s = f.read()
    if MARK in s:
        raise SystemExit("direct_load_pump: already applied")
    if s.count(OLD) != 1:
        raise SystemExit("direct_load_pump: expected the pool wait exactly once, found %d" % s.count(OLD))
    s = s.replace(OLD, NEW)
    with open(path, "w", encoding="utf-8") as f:
        f.write(s)
    print("direct_load_pump: patched", path)


if __name__ == "__main__":
    main()

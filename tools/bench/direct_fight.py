#!/usr/bin/env python3
"""Lab-7 bench arm for Lanner Direct: one launch per fight, the scripted fight driven by touch, frames from SurfaceFlinger.

Lab 8 prep: --with-latency N measures press-to-screen with the Direct probe (direct_latency.py; needs an app from
direct/pad-steam or later) at the menu and at the start of each fight, and every fight records what the shim logged
about Steam's overlay notice and how many Steam Input calls reached Steam (the checks docs/direct/input-2.md asks for).

Why it is not run.py's screen mode: on Direct with Steam the on-screen pad did not reach the game in lab 7, and Save and Quit hangs
the game on the way back to the main menu (lab 7), so a fight cannot be repeated inside one launch. Each fight is therefore
the first of its launch: Direct is started on a COPY of the user folder with the abort guard, Continue is tapped, the same
nine cards as scenarios/fight.json are dragged, and the engine process is killed. Frame times are the intervals between
the present times SurfaceFlinger recorded for the game's layer, taken inside the same animation windows as run.py uses.
"""
import argparse
import json
import re
import statistics
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import batchlib  # noqa: E402
import benchlib  # noqa: E402
import direct_latency  # noqa: E402

PACKAGE = "chat.comb.lanner"
FILES = f"/data/user/0/{PACKAGE}/files"
COPY = f"{FILES}/direct/usercopy/2868840"
REAL = f"{FILES}/linuxfs/root/.local/share/SlayTheSpire2"
ACTIVITY = f"{PACKAGE}/com.droiddeck.launcher.direct.DirectLaunchActivity"
LAUNCHER = ("rm -f /tmp/lanner-steam-2868840.log; /opt/lanner-steam/lanner-steam-run --detach --app 2868840 --socket /tmp/lst.sock "
            "--lib /opt/lanner-steam/valve/libsteam_api64.so --proxy /opt/lanner-steam/lanner-steam-proxy --wait-ms 90000 "
            "--log /tmp/lanner-steam-2868840.log --env LANNER_STEAM_CENSUS=1; echo launcher-rc=$?")
POWER_CONFIG = """
buffers { size_kb: 4096 fill_policy: DISCARD }
data_sources { config { name: "android.power" android_power_config { battery_poll_ms: 1000 collect_power_rails: true
  battery_counters: BATTERY_COUNTER_CURRENT battery_counters: BATTERY_COUNTER_VOLTAGE } } }
duration_ms: %(duration_ms)d
"""
TRACE_PROCESSOR = sorted(Path.home().glob(".local/share/perfetto/prebuilts/trace_processor_shell*"))
SAMPLER = "/data/local/tmp/lab7-sf"
ENEMY = (1760, 670)
PLAY = (1200, 450)
END_TURN = (2040, 890)
CONTINUE = (1101, 733)
MENU_NEUTRAL = (1900, 350)
PIP_FROM, PIP_TO = (2060, 830), (500, 250)
BAR_Y, BAR_X0, BAR_X1 = 754, 1628, 1908
DRAG_MS = 400
TEXT_ZONE = (0.36, 0.64)
TICK_MS = 1000.0 / 120.0
GAME_LOG = f"{FILES}/direct/logs/godot.log"
ENEMY_TAIL_S = 4.0   # batched: fixed wait after the enemy's move line until the next hand (no hand detector on this harness yet)


def card(name, x, target, expect=None):
    return {"kind": "card", "name": name, "swipe": (x, 1000, target[0], target[1], DRAG_MS), "settle_ms": 2000, "expect_enemy_hp": expect}


def end_turn(index, expect=None):
    return {"kind": "end_turn", "name": f"End Turn {index}", "swipe": (*END_TURN, *END_TURN, 100), "settle_ms": 6000, "expect_enemy_hp": expect}


STEPS = [
    card("Strike", 900, ENEMY, 0.867), card("Strike", 1180, ENEMY), card("Defend", 1100, PLAY), end_turn(1, 0.733),
    card("Strike", 1090, ENEMY, 0.6), card("Strike", 1180, ENEMY), card("Strike", 1470, ENEMY), end_turn(2),
    card("Strike", 910, ENEMY, 0.311), card("Strike", 1010, ENEMY), card("Defend", 1280, PLAY), end_turn(3, 0.178),
]


class Abort(Exception):
    pass


class Arm:
    def __init__(self, args):
        self.args = args
        self.serial = args.serial
        self.dir = Path(args.out)
        (self.dir / "shots").mkdir(parents=True, exist_ok=True)
        self.ctl_path = str(Path(__file__).resolve().parents[1] / "droiddeckctl")
        self.delta_ms = None
        self.fights = []

    def log(self, text):
        line = f"{time.strftime('%H:%M:%S')} {text}"
        print(line, flush=True)
        with open(self.dir / "run.log", "a") as handle:
            handle.write(line + "\n")

    def sh(self, command, timeout=60):
        return subprocess.run(["adb", "-s", self.serial, "shell", command], capture_output=True, text=True, timeout=timeout).stdout

    def ctl(self, *argv, timeout=120):
        out = subprocess.run(["python3", self.ctl_path, "--serial", self.serial, *argv], capture_output=True, text=True, timeout=timeout,
                             env={**__import__("os").environ, "DROIDDECK_PACKAGE": PACKAGE}).stdout
        try:
            return json.loads(out)
        except ValueError:
            return {"ok": False, "raw": out}

    def rootfs(self, kind, script, timeout=120):
        answer = self.ctl(kind, "--timeout", str(timeout), "--", "/bin/sh", "-c", script, timeout=timeout + 30)
        out = answer.get("stdout")
        return out.get("text", "") if isinstance(out, dict) else str(out or "")

    def nap(self, seconds):
        self.sh(f"sleep {seconds}", timeout=seconds + 30)

    def phone_ms(self):
        before = time.time()
        phone = int(self.sh("date +%s%N").strip()) / 1e6
        after = time.time()
        self.delta_ms = phone - (before + after) * 500.0
        return int(phone)

    def to_phone(self, host_s):
        return int(host_s * 1000.0 + self.delta_ms)

    def swipe(self, x1, y1, x2, y2, ms):
        subprocess.run(["adb", "-s", self.serial, "shell", f"input swipe {x1} {y1} {x2} {y2} {ms}"], capture_output=True, timeout=30)
        return time.time()

    def screen(self, label):
        from PIL import Image
        import io
        data = subprocess.run(["adb", "-s", self.serial, "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout
        path = self.dir / "shots" / f"{label}.png"
        path.write_bytes(data)
        return Image.open(io.BytesIO(data)).convert("RGB")

    @staticmethod
    def enemy_hp(image):
        """The filled share of the enemy's health bar: the right end of the last run of 10 or more red pixels. None when
        no bar is there. The health numbers are drawn over the bar's middle, so a bar that ends under them reads as
        the numbers' left edge (see hp_matches)."""
        best = None
        for y in range(BAR_Y - 5, BAR_Y + 6):
            row = [image.getpixel((x, y)) for x in range(BAR_X0, BAR_X1)]
            run = 0
            end = None
            for index, (r, g, b) in enumerate(row):
                if r > 150 and g < 90 and b < 90:
                    run += 1
                    if run >= 10:
                        end = index
                else:
                    run = 0
            if end is not None:
                share = (end + 1) / len(row)
                best = share if best is None else max(best, share)
        return None if best is None else round(best, 3)

    @staticmethod
    def hp_matches(seen, expected, tolerance=0.035):
        if seen is None:
            return False
        if TEXT_ZONE[0] <= expected <= TEXT_ZONE[1]:
            return TEXT_ZONE[0] <= seen <= TEXT_ZONE[1]
        return abs(seen - expected) <= tolerance

    def thermal(self):
        text = self.sh("dumpsys battery | grep temperature; dumpsys thermalservice | grep -m1 'Thermal Status'; grep MemAvailable /proc/meminfo; "
                       "dumpsys activity activities | grep -m1 topResumedActivity; dumpsys battery | grep -c 'powered: true'")
        temp = re.search(r"temperature: (\d+)", text)
        status = re.search(r"Thermal Status: (\d+)", text)
        mem = re.search(r"MemAvailable:\s+(\d+)", text)
        return {"battery_c": int(temp.group(1)) / 10 if temp else None, "status": int(status.group(1)) if status else None,
                "mem_available_mb": int(mem.group(1)) // 1024 if mem else None, "lanner_in_front": PACKAGE in text,
                "powered": text.strip().splitlines()[-1].strip() not in ("", "0")}

    def engine_pid(self):
        found = re.search(r"^\S+\s+(\d+).*lanner:direct", self.sh("ps -A | grep lanner:direct"), re.M)
        return found.group(1) if found else None

    def kill_engine(self):
        pid = self.engine_pid()
        if pid:
            self.rootfs("native", f"kill -9 {pid}")
            self.nap(3)
        return pid

    def manifest(self, root):
        script = (f"cd {root} && find . -type f | sort | while IFS= read -r f; do h=$(sha256sum \"$f\" | cut -c1-64); "
                  "echo \"$h $(stat -c '%s %Y %Z' \"$f\") $f\"; done")
        return self.rootfs("native", script, timeout=300)

    def launch(self, index):
        if self.engine_pid():
            raise Abort("a :direct process is already running")
        self.sh("cmd media_session volume --stream 3 --set 0")
        self.rootfs("native", f"rm -f {FILES}/direct/logs/godot.log {FILES}/direct/logs/save-guard.txt")
        answer = self.rootfs("guest", LAUNCHER, timeout=60)
        if "launcher-rc=0" not in answer:
            raise Abort(f"the proxy launcher failed: {answer[:300]}")
        self.sh("logcat -b all -c")
        env = f"DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR={COPY}"
        if self.args.env:
            env += ";" + self.args.env
        start = self.phone_ms()
        self.sh(f"am start -W -n {ACTIVITY} --es direct_app_id 2868840 --es direct_env '{env}' --ez direct_on_screen_pad false")
        menu = None
        deadline = time.time() + 90
        while time.time() < deadline and menu is None:
            self.nap(1)
            found = re.search(r"^\s*(\d+\.\d+).*Time to main menu: ([\d,]+)ms", self.sh("logcat -d -v epoch -s godot | grep 'Time to main menu:'"), re.M)
            if found:
                menu = (float(found.group(1)) * 1000.0 - start, int(found.group(2).replace(",", "")))
        if menu is None:
            raise Abort("the main menu did not come up within 90 s")
        self.nap(4)
        self.swipe(*PIP_FROM, *PIP_TO, 700)
        self.nap(2)
        state = self.thermal()
        self.log(f"fight {index}: menu {menu[0] / 1000:.1f} s after am start (game's own figure {menu[1]} ms), MemAvailable {state['mem_available_mb']} MB, {state['battery_c']} C")
        return {"launch_to_menu_ms": round(menu[0]), "menu_at_ms": round(start + menu[0]), "game_time_to_menu_ms": menu[1], "at_menu": state, "direct_env": env}

    def sampler_start(self):
        script = (f"touch {SAMPLER}.run; L=$(dumpsys SurfaceFlinger --list | grep -o -E '[0-9a-f]+ SurfaceView\\[[^]]*DirectEngineActivity\\]\\(BLAST\\)#[0-9]+' | head -1); "
                  f"echo \"layer $L\" > {SAMPLER}.txt; dumpsys SurfaceFlinger --latency-clear \"$L\"; "
                  f"while [ -e {SAMPLER}.run ]; do echo \"T $(date +%s%N) $(grep MemAvailable /proc/meminfo | tr -s ' ' | cut -d' ' -f2)\"; "
                  f"dumpsys SurfaceFlinger --latency \"$L\"; sleep 0.25; done >> {SAMPLER}.txt")
        self.sampler = subprocess.Popen(["adb", "-s", self.serial, "shell", script], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def sampler_stop(self, tag):
        self.sh(f"rm -f {SAMPLER}.run")
        try:
            self.sampler.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.sampler.kill()
        local = self.dir / f"sf-{tag}.txt"
        subprocess.run(["adb", "-s", self.serial, "pull", f"{SAMPLER}.txt", str(local)], capture_output=True, timeout=60)
        self.sh(f"rm -f {SAMPLER}.txt")
        return local

    def power_start(self, seconds):
        remote = "/data/misc/perfetto-traces/lab7-power.pftrace"
        self.power = subprocess.Popen(["adb", "-s", self.serial, "shell", f"perfetto --txt -c - -o {remote}"], stdin=subprocess.PIPE,
                                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.power.stdin.write((POWER_CONFIG % {"duration_ms": seconds * 1000}).encode())
        self.power.stdin.close()
        self.power_started = self.phone_ms()

    def power_finish(self, tag, window_start):
        self.sh("pkill -INT -x perfetto")
        try:
            self.power.wait(timeout=60)
        except subprocess.TimeoutExpired:
            self.power.kill()
        remote = "/data/misc/perfetto-traces/lab7-power.pftrace"
        local = self.dir / f"power-{tag}.pftrace"
        subprocess.run(["adb", "-s", self.serial, "pull", remote, str(local)], capture_output=True, timeout=120)
        self.sh(f"rm -f {remote}")
        if not local.exists() or not TRACE_PROCESSOR:
            return None
        head_ns = int(max(0, (window_start - self.power_started) / 1000.0 - 0.5) * 1e9)
        query = ("with r as (select id, name from counter_track where name like 'power.rails.%'), "
                 "z as (select min(ts) as m from counter where track_id in (select id from r)) "
                 "select r.name as n, min(c.ts) as t0, max(c.ts) as t1, min(c.value) as e0, max(c.value) as e1 "
                 f"from counter c join r on c.track_id=r.id, z where c.ts >= z.m + {head_ns} group by r.id")
        out = subprocess.run([str(TRACE_PROCESSOR[-1]), "-q", "/dev/stdin", str(local)], input=query, capture_output=True, text=True, timeout=120).stdout
        rows = []
        for line in out.splitlines()[1:]:
            parts = [part.strip('"') for part in line.split(",")]
            if len(parts) == 5:
                rows.append((parts[0][len("power.rails."):], float(parts[3]), float(parts[4]), int(parts[1]), int(parts[2])))
        return benchlib.rails_power(rows) if rows else None

    def play_stepwise(self, index, steps, record):
        for number, step in enumerate(STEPS):
            done = self.swipe(*step["swipe"])
            done_ms = self.to_phone(done)
            entry = {"kind": step["kind"], "name": step["name"], "settle_ms": step["settle_ms"], "t_done_ms": done_ms,
                     "t_first_sent_ms": done_ms - step["swipe"][4] - 150}
            self.nap(step["settle_ms"] / 1000.0)
            if step.get("expect_enemy_hp") is not None:
                seen = self.enemy_hp(self.screen(f"f{index}-s{number:02d}"))
                entry["enemy_hp"] = seen
                if not self.hp_matches(seen, step["expect_enemy_hp"]):
                    steps.append(entry)
                    record["steps"] = steps
                    raise Abort(f"fight {index} step {number} {step['name']}: enemy bar {seen}, expected {step['expect_enemy_hp']}")
            steps.append(entry)

    def turns(self):
        """STEPS cut after every End Turn: [[step, ...], ...]."""
        out, current = [], []
        for step in STEPS:
            current.append(step)
            if step["kind"] == "end_turn":
                out.append(current)
                current = []
        return out + ([current] if current else [])

    def play_batched(self, index, steps, record):
        """One `adb shell` a turn: every gesture of the turn started at its own offset, then wait for the game's own log
        lines (the turn's cards, then the enemy's move), then a short fixed tail for the rest of the enemy's turn."""
        ids = batchlib.CallIds("direct")
        for number, group in enumerate(self.turns()):
            swipes = [(step["kind"], (*step["swipe"][:4], self.args.drag_ms if step["kind"] == "card" else step["swipe"][4])) for step in group]
            gestures = batchlib.turn_gestures(swipes, self.args.burst_gap_ms)
            counts = batchlib.parse_counts(self.rootfs("native", batchlib.count_script(GAME_LOG)))
            turn = batchlib.Turn(number, [{"kind": step["kind"], "pads": [], "expect_enemy_hp": step.get("expect_enemy_hp")} for step in group])
            result = batchlib.BurstResult(turn=number, cards_expected=turn.cards)
            try:
                out = self.sh(batchlib.gestures_script(gestures), timeout=sum(g.dur_ms for g in gestures) / 1000.0 + len(gestures) * 2 + 30)
                result.presses = batchlib.parse_gesture_output(out, gestures)
            except batchlib.BurstError as problem:
                raise Abort(f"fight {index} turn {number + 1}: {problem}") from problem
            batchlib.wait_for_turn(self, turn, result, GAME_LOG, counts, batchlib.LOG_WAIT_S,
                                   guest=lambda script, timeout=60: self.rootfs("native", script, timeout))
            ready = None
            hp = None
            if result.timed_out is None and turn.end_step is not None:
                self.nap(ENEMY_TAIL_S)
                ready = self.phone_ms()
                hp = self.enemy_hp(self.screen(f"f{index}-t{number:02d}"))
            steps.extend(batchlib.burst_steps(turn, result, ready, hp))
            record["bursts"].append(dict(result.__dict__))
            self.log(f"fight {index} turn {number + 1}: cards logged {result.cards_logged}/{result.cards_expected}, enemy move {result.moves_logged}, "
                     f"bar {hp}, gestures at {[p['t_sent_ms'] - result.presses[0]['t_sent_ms'] for p in result.presses]} ms")
            if result.timed_out:
                raise Abort(f"fight {index} turn {number + 1}: {result.timed_out}: a dropped gesture; raise --burst-gap-ms")
            want = turn.expect_enemy_hp
            if want is not None and not self.hp_matches(hp, want):
                raise Abort(f"fight {index} turn {number + 1}: enemy bar {hp}, expected {want}")

    def shell(self, script, timeout=120):
        return self.sh(script, timeout)

    def guest(self, script, timeout=30):
        return self.rootfs("guest", script, timeout)

    def now_ms(self):
        return self.phone_ms()

    def sleep(self, seconds, fixed=False):
        self.nap(seconds)

    def fight(self, index):
        before = self.thermal()
        if not before["lanner_in_front"] or not before["powered"]:
            raise Abort(f"owner pickup? {before}")
        if before["status"] is not None and before["status"] >= self.args.max_thermal_status:
            raise Abort(f"thermal status {before['status']} before fight {index}")
        record = {"index": index, "before": before, **self.launch(index)}
        latency = {}
        if self.args.with_latency:
            latency["menu"] = self.latency(f"menu-f{index}", self.args.menu_region, "pad:down", "pad:up")
            # a touch puts the game back into mouse mode before Continue is tapped (an empty part of the menu picture:
            # look at shots/f1-menu-neutral.png on the first run)
            self.swipe(*MENU_NEUTRAL, *MENU_NEUTRAL, 60)
            self.screen(f"f{index}-menu-neutral")
            self.nap(1)
        self.swipe(*CONTINUE, *CONTINUE, 100)
        hp = None
        deadline = time.time() + 60
        while time.time() < deadline:
            self.nap(1.5)
            hp = self.enemy_hp(self.screen(f"f{index}-wait"))
            if hp is not None and hp >= 0.9:
                break
        if hp is None or abs(hp - 1.0) > 0.035:
            raise Abort(f"fight {index}: the fight is not at its start (enemy bar {hp})")
        self.nap(3)
        if self.args.with_latency:
            latency["fight"] = self.latency(f"fight-f{index}", self.args.fight_region, "pad:right", "pad:left")
            self.swipe(*PLAY, *PLAY, 60)
            self.nap(1.5)
            after_presses = self.enemy_hp(self.screen(f"f{index}-after-latency"))
            if after_presses is None or abs(after_presses - 1.0) > 0.035:
                raise Abort(f"fight {index}: the latency presses changed the fight (enemy bar {after_presses})")
        record["latency"] = latency
        self.sampler_start()
        if self.args.with_power:
            self.power_start(120)
        self.nap(1.5)
        start = self.phone_ms()
        steps = []
        if self.args.driver == "batched":
            record["driver"] = {"name": "batched", "gap_ms": self.args.burst_gap_ms, "drag_ms": self.args.drag_ms,
                                "transport": "input swipe, one background process per gesture, one adb round trip a turn",
                                "wait": "the game's log (cards, then the enemy's move), then a fixed tail"}
            record["bursts"] = []
            try:
                self.play_batched(index, steps, record)
            except Abort:
                record["steps"] = steps
                raise
        else:
            record["driver"] = {"name": "stepwise"}
            self.play_stepwise(index, steps, record)
        end = self.phone_ms()
        power = self.power_finish(f"f{index}", start) if self.args.with_power else None
        sf = self.sampler_stop(f"f{index}")
        after = self.thermal()
        self.screen(f"f{index}-end")
        godot = self.rootfs("native", f"cat {FILES}/direct/logs/godot.log")
        (self.dir / f"godot-f{index}.log").write_text(godot)
        logcat = subprocess.run(["adb", "-s", self.serial, "logcat", "-b", "all", "-v", "epoch", "-d"], capture_output=True, timeout=120).stdout
        (self.dir / f"logcat-f{index}.txt").write_bytes(logcat)
        guard = [line for line in logcat.decode(errors="replace").splitlines() if "DirectSaveGuard" in line and "inline cache" not in line]
        shim_lines = [line.split("lanner-steam:")[-1].strip()[:240] for line in logcat.decode(errors="replace").splitlines()
                      if " lanner-steam: " in line and ("GameOverlayActivated_t" in line or "Steam Input:" in line or "answered in this process" in line)]
        pad_lines = [line.split("DirectPad:")[-1].strip()[:120] for line in logcat.decode(errors="replace").splitlines() if " DirectPad: " in line]
        pid = self.kill_engine()
        proxy = self.rootfs("guest", "cat /tmp/lanner-steam-2868840.log; echo ---; ps -ef | grep lanner-steam-proxy | grep -v grep | wc -l", timeout=60)
        (self.dir / f"proxy-f{index}.log").write_text(proxy)
        real = self.manifest(REAL)
        (self.dir / f"real-after-f{index}.txt").write_text(real)
        same = real.strip() == Path(self.args.real_baseline).read_text().strip()
        record.update({"window_ms": [start, end], "steps": steps, "power": power, "after": after, "sf_file": sf.name, "engine_pid": pid,
                       "guard": [line.split("DirectSaveGuard:")[-1].strip()[:200] for line in guard],
                       "guard_alarm": any("ALARM" in line for line in guard),
                       "proxy_reaped": "proxy reaped" in proxy, "copies_from_cloud": godot.count(" from cloud to local"),
                       "pad": pad_evidence(proxy, shim_lines, pad_lines, godot, end - record.get("menu_at_ms", start)),
                       "cards_played_log": len(re.findall(r"(?m)^\[INFO\].*[Pp]lay", godot)),
                       "real_tree_identical": same})
        record.update(analyse(sf.read_text(), steps, start, end, self.args.hz))
        self.fights.append(record)
        self.log(f"fight {index}: animation p99 {record['animation'].get('p99')} ms, fps {record['animation'].get('fps')}, over 50 ms/min "
                 f"{record['animation'].get('over50_per_min')}, mem min {record['mem_available_min_mb']} MB, {after['battery_c']} C status {after['status']}, "
                 f"watts {power and power.get('total_w')}, real tree identical {same}, guard alarm {record['guard_alarm']}, copies {record['copies_from_cloud']}")
        if not same:
            raise Abort("THE REAL SAVE TREE CHANGED")
        if record["guard_alarm"]:
            raise Abort("save guard ALARM")
        return record

    def latency(self, name, region, first, second):
        """Press-to-screen with the Direct probe; never aborts the fight (a build without the probe just records the error)."""
        try:
            result = direct_latency.measure(self.serial, self.dir, name, region, [first, second], self.args.with_latency)
        except Exception as problem:  # noqa: BLE001 - the fight goes on without the figure
            result = {"ok": False, "error": {"code": "BENCH", "message": str(problem)[:200]}}
        self.log(f"latency {name}: toScreen {result.get('toScreen')}, toChangedFrame {result.get('toChangedFrame')}, statuses {result.get('statuses')}, error {result.get('error')}")
        return result

    def run(self):
        ok = True
        try:
            for index in range(1, self.args.fights + 1):
                self.fight(index)
        except Abort as problem:
            ok = False
            self.log(f"ABORT: {problem}")
            self.kill_engine()
        summary = {"ok": ok, "name": self.args.name, "env": self.args.env, "hz": self.args.hz, "fights": self.fights}
        summary["arm"] = arm_stats(self.fights)
        (self.dir / "summary.json").write_text(json.dumps(summary, indent=1))
        self.log("arm: " + json.dumps(summary["arm"]))
        return 0 if ok else 1


def pad_evidence(proxy_log, shim_lines, pad_lines, godot_log, seconds_ms):
    """What lab 8 has to read about the pad (docs/direct/input-2.md): Steam's overlay notices as the shim logged them and as
    the proxy counted them, the Steam Input calls that reached Steam, and the game's own controller lines."""
    calls = {name: int(count) for count, name in re.findall(r"census: (\d+) SteamAPI_ISteamInput_(\w+)", proxy_log)}
    notices = re.search(r"census: (\d+) of callback 331", proxy_log)
    first = re.search(r"census: first callback 331 \(GameOverlayActivated_t, active (\d+)\)", proxy_log)
    return {"overlay_notices_from_steam": int(notices.group(1)) if notices else 0,
            "first_overlay_notice_active": int(first.group(1)) if first else None,
            "shim": shim_lines[:12], "direct_pad": pad_lines[:4], "steam_input_calls": calls,
            # with the game's controller step running, GetConnectedControllers is asked once a second; lab 7 had 2 in 139 s
            "connected_controllers_asked": calls.get("GetConnectedControllers", 0),
            "steam_input_polled_per_frame": calls.get("RunFrame", 0) > 0,
            "controller_detected": re.findall(r"CONTROLLER DETECTED: (\S+)", godot_log)[:4],
            "session_s": round(seconds_ms / 1000.0, 1)}


def parse_sf(text):
    """-> (frames [(present wall ms, interval ms)], [(wall ms, MemAvailable MB)], offset ms). Present times are CLOCK_MONOTONIC;
    the offset to wall time is the smallest (dump wall time - newest present) over the samples."""
    presents = set()
    mem = []
    offsets = []
    wall = None
    newest = None
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 3 and parts[0] == "T":
            if wall is not None and newest is not None:
                offsets.append(wall - newest)
            wall = int(parts[1])
            mem.append((wall / 1e6, int(parts[2]) // 1024))
            newest = None
        elif len(parts) == 3 and parts[0].isdigit():
            actual = int(parts[1])
            if 0 < actual < 2 ** 62:
                presents.add(actual)
                newest = actual if newest is None else max(newest, actual)
    if not presents or not offsets:
        return [], mem, None
    ordered = sorted(presents)
    offset = min(offsets)
    frames = [((now + offset) / 1e6, (now - before) / 1e6) for before, now in zip(ordered, ordered[1:])]
    return frames, mem, offset / 1e6


def analyse(text, steps, start, end, hz):
    frames, mem, offset = parse_sf(text)
    windows = benchlib.animation_windows(steps)
    target = 1000.0 / hz
    inside = [(at, value) for at, value in frames if start < at <= end]
    gaps = sum(1 for _, value in inside if value > 1000.0)
    slow = []
    for at, value in frames:
        if value > 50.0:
            owner = next((f"{number:02d} {step['name']}" for number, step in enumerate(steps)
                          if step["t_first_sent_ms"] < at <= step["t_done_ms"] + step["settle_ms"]), None)
            if owner:
                slow.append({"step": owner, "ms_after_release": round(at - next(s for n, s in enumerate(steps) if f"{n:02d} {s['name']}" == owner)["t_done_ms"]), "frame_ms": round(value, 1)})
    in_fight = [value for at, value in mem if start <= at <= end]
    picked, _ = benchlib.select_frames(frames, windows)
    ticks = {}
    for value in picked:
        key = min(6, max(1, round(value / TICK_MS)))
        ticks[key] = ticks.get(key, 0) + 1
    tick_pct = {str(key) + ("+" if key == 6 else ""): round(100.0 * count / len(picked), 1) for key, count in sorted(ticks.items())} if picked else {}
    return {"animation": benchlib.window_stats(frames, windows, target), "whole_fight": benchlib.frame_stats([v for _, v in inside], end - start, target),
            "ticks_of_8ms_pct": tick_pct, "frames_seen": len(frames), "gaps_over_1s": gaps, "clock_offset_ms": offset, "slow_frames": slow,
            "mem_available_min_mb": min(in_fight) if in_fight else None, "mem_available_mean_mb": round(statistics.mean(in_fight)) if in_fight else None}


def arm_stats(fights, skip_first=True):
    done = [fight for fight in fights if fight.get("animation", {}).get("p99") is not None]
    used = done[1:] if skip_first and len(done) > 1 else done
    if not used:
        return {}

    def mean(path):
        values = [path(fight) for fight in used if path(fight) is not None]
        return round(statistics.mean(values), 2) if values else None
    return {"fights_used": [fight["index"] for fight in used], "first_excluded": skip_first and len(done) > 1,
            "p99_ms": mean(lambda f: f["animation"]["p99"]), "p99_each": [fight["animation"]["p99"] for fight in done],
            "p50_ms": mean(lambda f: f["animation"]["p50"]), "fps": mean(lambda f: f["animation"]["fps"]),
            "over50_per_min": mean(lambda f: f["animation"]["over50_per_min"]), "over33_per_min": mean(lambda f: f["animation"]["over33_per_min"]),
            "over_1p5x_pct": mean(lambda f: f["animation"].get("over_1p5x_pct")),
            "watts": mean(lambda f: (f.get("power") or {}).get("total_w")),
            "battery_c_end": mean(lambda f: f["after"]["battery_c"]), "thermal_status_max": max(f["after"]["status"] or 0 for f in used),
            "mem_available_min_mb": min(f["mem_available_min_mb"] for f in used if f["mem_available_min_mb"] is not None),
            "launch_to_menu_s": mean(lambda f: f["launch_to_menu_ms"] / 1000.0),
            "press_p50_ms": {place: mean(lambda f, place=place: (((f.get("latency") or {}).get(place) or {}).get("toScreen") or {}).get("p50Ms"))
                             for place in ("menu", "fight")},
            "press_p95_ms": {place: mean(lambda f, place=place: (((f.get("latency") or {}).get(place) or {}).get("toScreen") or {}).get("p95Ms"))
                             for place in ("menu", "fight")}}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--name", required=True)
    parser.add_argument("--fights", type=int, default=4)
    parser.add_argument("--env", default="", help="extra direct_env entries, ';' separated")
    parser.add_argument("--hz", type=float, default=60.0, help="the arm's target rate, for the pacing figures")
    parser.add_argument("--with-power", action="store_true")
    parser.add_argument("--with-latency", type=int, default=0, metavar="N", help="N pad presses with the Direct probe at the menu and at each fight's start")
    parser.add_argument("--menu-region", default="0.36,0.655,0.13,0.09", help="run.py's: the menu entries the focus moves over")
    parser.add_argument("--fight-region", default="0.535,0.62,0.03,0.11", help="run.py's: the hand, where the selected card rises")
    parser.add_argument("--max-thermal-status", type=int, default=3)
    parser.add_argument("--real-baseline", required=True, help="full manifest of the real save tree; compared after every fight")
    parser.add_argument("--driver", choices=("stepwise", "batched"), default="stepwise",
                        help="batched: a turn's gestures in one adb round trip, waits on the game's log (docs/bench/batched-driver.md)")
    parser.add_argument("--burst-gap-ms", type=int, default=batchlib.DEFAULT_GAP_MS, help="batched: ms between the end of a gesture and the next one's start")
    parser.add_argument("--drag-ms", type=int, default=DRAG_MS, help="batched: how long a card drag takes (the stepwise driver's 400)")
    parser.add_argument("--reanalyse", action="store_true")
    args = parser.parse_args()
    if args.reanalyse:
        summary = json.loads((Path(args.out) / "summary.json").read_text())
        for fight in summary["fights"]:
            fight.update(analyse((Path(args.out) / fight["sf_file"]).read_text(), fight["steps"], *fight["window_ms"], args.hz))
        summary["arm"] = arm_stats(summary["fights"])
        (Path(args.out) / "summary.json").write_text(json.dumps(summary, indent=1))
        print(json.dumps(summary["arm"]))
        return 0
    return Arm(args).run()


if __name__ == "__main__":
    sys.exit(main())

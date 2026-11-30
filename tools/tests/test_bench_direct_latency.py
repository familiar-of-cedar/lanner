from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "bench"))
import direct_latency
import direct_fight

MS = 1_000_000
EVENT = 5_000 * MS


def sf(frames):
    """A SurfaceFlinger --latency dump: the refresh period, then desired / actual / ready per frame."""
    return "8333333\n" + "".join(f"{d}\t{a}\t{r}\n" for d, a, r in frames)


def frame(ready_ms, present_after_ms=21):
    """A frame ready [ready_ms] after the press and on the panel [present_after_ms] later."""
    ready = EVENT + int(ready_ms * MS)
    return (ready - 2 * MS, ready + int(present_after_ms * MS), ready)


def row(last_same_ms, change_ms, status="ok", name="pad:down"):
    return {"input": name, "status": status, "eventNs": EVENT, "injectUs": 200, "lastSameUs": None if last_same_ms is None else int(last_same_ms * 1000),
            "changeUs": None if change_ms is None else int(change_ms * 1000), "samples": 5, "noise": 16, "delta": 300}


class ParseTest(unittest.TestCase):
    def test_keeps_presented_frames_once_and_skips_the_sampler_lines(self):
        a, b = frame(10), frame(18)
        pending = (EVENT, 2 ** 63 - 1, EVENT + 30 * MS)
        text = "layer abc SurfaceView[x](BLAST)#1\nT 123 456\n" + sf([a, b, pending]) + sf([b, a]) + "0\t0\t0\n"
        self.assertEqual(direct_latency.parse_sf_rows(text), [a, b])


class JoinTest(unittest.TestCase):
    def test_the_first_frame_ready_inside_the_probes_window_gives_the_panel_time(self):
        frames = direct_latency.parse_sf_rows(sf([frame(-5), frame(11.7), frame(28.4), frame(45)]))
        # the copy that began 20 ms after the press still showed the old picture; the one that ended at 31 ms showed the new one
        joined = direct_latency.to_screen(row(20, 31), frames)
        self.assertEqual(joined["screen"], "ok")
        self.assertEqual(joined["framesInWindow"], 1)
        self.assertEqual(joined["toScreenUs"], 49_400)  # ready at 28.4 ms, 21 ms to the panel
        self.assertEqual(joined["readyUs"], 28_400)
        self.assertEqual(joined["toScreenMaxUs"], 49_400)

    def test_two_frames_in_the_window_bound_the_answer(self):
        frames = direct_latency.parse_sf_rows(sf([frame(22), frame(30.3)]))
        joined = direct_latency.to_screen(row(20, 31), frames)
        self.assertEqual((joined["framesInWindow"], joined["toScreenUs"], joined["toScreenMaxUs"]), (2, 43_000, 51_300))

    def test_a_frame_just_after_the_copy_ended_is_inside_the_slack_and_a_later_one_is_not(self):
        self.assertEqual(direct_latency.to_screen(row(20, 31), [frame(32.5)])["screen"], "ok")
        self.assertEqual(direct_latency.to_screen(row(20, 31), [frame(34)])["screen"], "no-frame-in-window")
        self.assertEqual(direct_latency.to_screen(row(20, 31), [])["screen"], "no-surfaceflinger-rows")

    def test_rows_without_a_change_are_not_joined(self):
        joined = direct_latency.to_screen(row(None, None, status="no-change"), [frame(10)])
        self.assertEqual((joined["screen"], joined["toScreenUs"]), ("no-change", None))


class SummaryTest(unittest.TestCase):
    def test_summary_has_run_pys_shape_and_ends_at_the_display(self):
        frames, rows = [], []
        for n in range(20):
            event = EVENT + n * 500 * MS
            ready = event + (25 + n % 3) * MS
            frames.append((ready - MS, ready + 20 * MS, ready))
            rows.append({"input": "pad:down" if n % 2 == 0 else "pad:up", "status": "ok", "eventNs": event, "injectUs": 150,
                         "lastSameUs": 20_000, "changeUs": 29_000 + (n % 3) * 1000, "samples": 4, "noise": 10, "delta": 200 + n})
        rows.append(row(None, None, status="no-change"))
        rows.append({**row(20, 31), "eventNs": EVENT + 60_000 * MS})
        summary = direct_latency.summarise(rows, sorted(frames, key=lambda f: f[2]))
        self.assertEqual((summary["samples"], summary["answered"], summary["endsAt"]), (22, 20, "display"))
        self.assertEqual(summary["statuses"], {"ok": 20, "no-change": 1, "no-frame-in-window": 1})
        self.assertEqual(summary["toScreen"]["n"], 20)
        self.assertEqual(summary["toScreen"]["minMs"], 45.0)
        self.assertEqual(summary["toScreen"]["maxMs"], 47.0)
        self.assertEqual(summary["toScreen"]["p50Ms"], 46.0)
        self.assertEqual(summary["queuedToScreen"]["p50Ms"], 20.0)
        self.assertEqual(sorted(summary["byInput"]), ["pad:down", "pad:up"])
        self.assertEqual(summary["ambiguous"], 0)
        self.assertEqual(summary["smallestDelta"], 200)

    def test_region_is_checked(self):
        self.assertEqual(direct_latency.region_list("0.36,0.655,0.13,0.09"), [0.36, 0.655, 0.13, 0.09])
        for bad in ("0.9,0.1,0.2,0.1", "0,0,0,1", "0,0,1"):
            with self.assertRaises(ValueError):
                direct_latency.region_list(bad)


class PadEvidenceTest(unittest.TestCase):
    LAB7 = ("lanner-steam-proxy: census: 2 SteamAPI_ISteamInput_ActivateActionSet\nlanner-steam-proxy: census: 2 SteamAPI_ISteamInput_GetActionSetHandle\n"
            "lanner-steam-proxy: census: 2 SteamAPI_ISteamInput_GetConnectedControllers\nlanner-steam-proxy: census: 1 SteamAPI_ISteamInput_Init\n")

    def test_lab_7s_census_reads_as_a_controller_step_that_stopped(self):
        got = direct_fight.pad_evidence(self.LAB7, [], ["on-screen pad connected as joypad 15"], "", 139_000)
        self.assertEqual((got["connected_controllers_asked"], got["steam_input_polled_per_frame"], got["overlay_notices_from_steam"]), (2, False, 0))
        self.assertEqual((got["controller_detected"], got["session_s"], got["first_overlay_notice_active"]), ([], 139.0, None))

    def test_a_working_pad_shows_in_every_source(self):
        proxy = ("lanner-steam-proxy: census: first callback 331 (GameOverlayActivated_t, active 1)\n"
                 "lanner-steam-proxy: census: 118 SteamAPI_ISteamInput_GetConnectedControllers\nlanner-steam-proxy: census: 1 of callback 331\n")
        got = direct_fight.pad_evidence(proxy, ["Steam sent GameOverlayActivated_t: active 1, ...: not passed to the game"], [], "[INFO] CONTROLLER DETECTED: NONE\n", 120_000)
        self.assertEqual((got["overlay_notices_from_steam"], got["first_overlay_notice_active"], got["connected_controllers_asked"]), (1, 1, 118))
        self.assertEqual(got["controller_detected"], ["NONE"])
        self.assertFalse(got["steam_input_polled_per_frame"])
        self.assertTrue(direct_fight.pad_evidence(proxy + "x census: 7000 SteamAPI_ISteamInput_RunFrame\n", [], [], "", 1)["steam_input_polled_per_frame"])


if __name__ == "__main__":
    unittest.main()

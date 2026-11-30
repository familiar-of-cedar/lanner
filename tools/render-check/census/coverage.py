#!/usr/bin/env python3
"""Every feature the game's data uses must be exercised by at least one synthetic skeleton.

  coverage.py synth-census.json game_features.json

game_features.json is census_report.py's output for the game, reduced to feature names and the number of skeletons that use
them (counts only: no skeleton, slot or bone names, nothing from the files). A feature missing from the synthetic set means
an artifact the sweep cannot catch in CI.
"""
import json, sys

synth = {r["feature"] for r in json.load(open(sys.argv[1]))["rows"]}
game = json.load(open(sys.argv[2]))
skip = set(game.get("not_synthesised", []))
missing = [f for f in game["features"] if f not in synth and f not in skip]
print("synthetic rigs cover %d of %d game features" % (len(game["features"]) - len(missing) - len([f for f in game["features"] if f in skip and f not in synth]), len(game["features"])))
if missing:
    print("not covered:", ", ".join(missing))
    sys.exit(1)

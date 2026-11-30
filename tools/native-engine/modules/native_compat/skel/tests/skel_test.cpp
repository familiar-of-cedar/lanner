// Host tests for the clean-room skeleton core. Build: see run_tests.sh.
#include "../atlas.h"
#include "../json.h"
#include "../skel.h"

#include <cmath>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

using namespace skel;

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { std::printf("FAIL %s:%d %s\n", __FILE__, __LINE__, #cond); failures++; } } while (0)
#define NEAR(a, b) do { double _a = (a), _b = (b); if (std::fabs(_a - _b) > 1e-3) { std::printf("FAIL %s:%d %s = %g, want %g\n", __FILE__, __LINE__, #a, _a, _b); failures++; } } while (0)

static std::unique_ptr<SkeletonData> load(const std::string &json, float scale = 1) {
	std::string err;
	auto sd = load_json(json.data(), json.size(), scale, err);
	if (!sd) {
		std::printf("load error: %s\n", err.c_str());
		failures++;
	}
	return sd;
}

static const char *RIG4 = R"({
 "skeleton": {"spine": "4.2.43", "hash": "h"},
 "bones": [
  {"name": "root", "x": 10},
  {"name": "arm", "parent": "root", "rotation": 90, "length": 20},
  {"name": "hand", "parent": "arm", "x": 20},
  {"name": "flat", "parent": "arm", "inherit": "onlyTranslation", "x": 5},
  {"name": "target", "parent": "root", "x": 0, "y": 30}
 ],
 "slots": [
  {"name": "body", "bone": "root", "attachment": "body"},
  {"name": "skin", "bone": "root", "attachment": "skin", "color": "ff000080"},
  {"name": "fx", "bone": "hand", "blend": "additive"}
 ],
 "ik": [{"name": "aim", "bones": ["arm"], "target": "target", "mix": 0}],
 "skins": [{"name": "default", "attachments": {
   "body": {"body": {"x": 1, "y": 2, "rotation": 90, "width": 4, "height": 2}},
   "skin": {"skin": {"type": "mesh", "uvs": [0,0, 1,0],
      "vertices": [1, 0, 0, 0, 1,  2, 0, 2, 0, 0.5, 1, 2, 0, 0.5],
      "triangles": [0, 1, 0], "hull": 2}},
   "fx": {"spark": {"width": 2, "height": 2}, "flash": {"width": 4, "height": 4}}
 }}],
 "events": {"hit": {"int": 3}},
 "animations": {
  "spin": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 90}]}}},
  "ease": {"bones": {"root": {"translatex": [{"time": 0, "value": 0, "curve": [0.25, 0, 0.75, 100]}, {"time": 1, "value": 100}]}}},
  "left": {"bones": {"root": {"translate": [{"x": 10}]}}},
  "right": {"bones": {"root": {"translate": [{"x": 20}]}}},
  "swap": {"slots": {"fx": {"attachment": [{"name": "spark"}, {"time": 0.5, "name": "flash"}, {"time": 0.75, "name": null}]},
                     "skin": {"rgba": [{"color": "00ff00ff"}]}},
           "events": [{"time": 0.25, "name": "hit"}, {"time": 0.9, "name": "hit", "int": 7}],
           "drawOrder": [{"time": 0.5, "offsets": [{"slot": "fx", "offset": -2}]}],
           "attachments": {"default": {"skin": {"skin": {"deform": [{"time": 0, "offset": 4, "vertices": [0, 4]}]}}}}},
  "aim": {"ik": {"aim": [{"mix": 1}]}}
 }
})";

static void test_world_transforms() {
	auto sd = load(RIG4);
	if (!sd) return;
	Skeleton sk(sd.get());
	sk.update_world_transform();
	const Bone &hand = sk.bones[2];
	NEAR(hand.world_x, 10);
	NEAR(hand.world_y, 20);
	NEAR(hand.world_rotation_x(), 90);
	const Bone &flat = sk.bones[3];
	NEAR(flat.world_x, 10);
	NEAR(flat.world_y, 5);
	NEAR(flat.world_rotation_x(), 0); // onlyTranslation ignores the arm's 90 degrees
	// Skeleton flip mirrors positions.
	sk.scale_x = -1;
	sk.update_world_transform();
	NEAR(sk.bones[2].world_x, -10);
}

static void test_region_and_weighted_mesh() {
	auto sd = load(RIG4);
	if (!sd) return;
	Skeleton sk(sd.get());
	sk.update_world_transform();
	std::vector<float> v;
	CHECK(sk.world_vertices(0, v) == 4);
	// width 4 height 2 rotated 90 about (1,2), root at (10,0): bottom-left corner (-2,-1) -> (1,-2)+(1,2)
	NEAR(v[0], 10 + 1 + 1);
	NEAR(v[1], 0 + 2 - 2);
	CHECK(sk.world_vertices(1, v) == 2);
	NEAR(v[0], 10); // vertex 0: one influence (root) at (0,0)
	NEAR(v[1], 0);
	// vertex 1: half root (10+2, 0) + half arm (arm at (10,0) rotated 90: local (2,0) -> (10, 2)) = (11, 1)
	NEAR(v[2], 11);
	NEAR(v[3], 1);
}

static void test_linear_and_bezier() {
	auto sd = load(RIG4);
	if (!sd) return;
	Skeleton sk(sd.get());
	apply_animation(*sd->find_animation("spin"), sk, -1, 0.5f, false, nullptr, 1, MixBlend::Replace);
	NEAR(sk.bones[0].rotation, 45);
	sk.setup_pose();
	// Symmetric ease-in-out bezier passes through the midpoint.
	apply_animation(*sd->find_animation("ease"), sk, -1, 0.5f, false, nullptr, 1, MixBlend::Replace);
	NEAR(sk.bones[0].x, 10 + 50);
	sk.setup_pose();
	apply_animation(*sd->find_animation("ease"), sk, -1, 0.25f, false, nullptr, 1, MixBlend::Replace);
	CHECK(sk.bones[0].x < 10 + 25); // eased in
	CHECK(sd->find_animation("ease")->duration == 1);
	// The curve is read as ten straight pieces: (0.082, 2.8) to (0.176, 10.4) at s = 0.1 and 0.2, so halfway
	// between them is 6.6. Solved exactly the curve gives about 6.2 there.
	sk.setup_pose();
	apply_animation(*sd->find_animation("ease"), sk, -1, 0.129f, false, nullptr, 1, MixBlend::Replace);
	const char *bz = std::getenv("DROIDDECK_NATIVE_SPINE_BEZIER");
	if (bz && bz[0] == '0' && !bz[1])
		CHECK(sk.bones[0].x > 10 + 5.9f && sk.bones[0].x < 10 + 6.45f);
	else if (!bz || std::atoi(bz) == 10)
		CHECK(std::fabs(sk.bones[0].x - (10 + 6.6f)) < 0.01f);
}

static void test_slots_events_draw_order_deform() {
	auto sd = load(RIG4);
	if (!sd) return;
	Skeleton sk(sd.get());
	const Animation &swap = *sd->find_animation("swap");
	std::vector<Event> ev;
	apply_animation(swap, sk, -1, 0.3f, true, &ev, 1, MixBlend::Replace);
	CHECK(sk.slots[2].attachment && sk.slots[2].attachment->name == "spark");
	CHECK(sk.slots[2].data->blend == BlendMode::Additive);
	NEAR(sk.slots[1].color.g, 1);
	NEAR(sk.slots[1].color.r, 0);
	CHECK(ev.size() == 1 && ev[0].int_value == 3);
	CHECK(sk.draw_order[0] == 0 && sk.draw_order[2] == 2);
	CHECK(sk.slots[1].deform.size() == 6);
	NEAR(sk.slots[1].deform[5], 4);
	ev.clear();
	apply_animation(swap, sk, 0.3f, 0.6f, true, &ev, 1, MixBlend::Replace);
	CHECK(sk.slots[2].attachment && sk.slots[2].attachment->name == "flash");
	CHECK(sk.draw_order[0] == 2 && sk.draw_order[1] == 0 && sk.draw_order[2] == 1);
	CHECK(ev.empty());
	apply_animation(swap, sk, 0.6f, 0.8f, true, &ev, 1, MixBlend::Replace);
	CHECK(sk.slots[2].attachment == nullptr);
	// Looping past the end fires the late event, then the early one.
	ev.clear();
	apply_animation(swap, sk, 0.8f, 0.3f, true, &ev, 1, MixBlend::Replace);
	CHECK(ev.size() == 2 && ev[0].int_value == 7 && ev[1].int_value == 3);
	// Deformed weighted vertex 1, influence 2 (arm) moved +4 in arm space (arm x axis is world up).
	sk.update_world_transform();
	std::vector<float> v;
	sk.world_vertices(1, v);
	NEAR(v[2], 11 - 2);
	NEAR(v[3], 1);
}

// An attachment, deform, sequence frame or draw order that an animation set must not outlive that animation:
// a slot with no setup attachment that only "attack" shows (a tentacle that reaches out and is hidden again by
// leaving the animation) stays drawn, at its unposed setup position, once "idle" takes over.
static const char *RIG_LEAK = R"({
 "skeleton": {"spine": "4.2.43", "hash": "h"},
 "bones": [
  {"name": "root"},
  {"name": "reach", "parent": "root", "x": 0, "y": 100, "rotation": 180, "length": 30},
  {"name": "reach2", "parent": "reach", "x": 30, "length": 30}
 ],
 "slots": [
  {"name": "body", "bone": "root", "attachment": "body"},
  {"name": "tentacle", "bone": "reach"},
  {"name": "front", "bone": "root", "attachment": "front"}
 ],
 "skins": [{"name": "default", "attachments": {
   "body": {"body": {"width": 10, "height": 10}},
   "tentacle": {"worm": {"type": "mesh", "uvs": [0,0, 1,0, 1,1, 0,1],
      "vertices": [0, 0, 60, 0, 60, 20, 0, 20], "triangles": [0, 1, 2, 0, 2, 3], "hull": 4}},
   "front": {"front": {"width": 10, "height": 10}}
 }}],
 "animations": {
  "attack": {"slots": {"tentacle": {"attachment": [{"name": "worm"}]}},
             "bones": {"reach": {"translate": [{"x": 0, "y": -90}]}},
             "drawOrder": [{"time": 0, "offsets": [{"slot": "front", "offset": -2}]}]},
  "idle": {"bones": {"root": {"rotate": [{"time": 0, "value": 0}, {"time": 1, "value": 5}]}}}
 }
})";

static void leak_step(AnimationState &st, Skeleton &sk, float dt) {
	st.update(dt);
	st.apply(sk);
	sk.update(dt);
	sk.update_world_transform();
}

static void test_animation_leaves_slots_at_setup() {
	auto sd = load(RIG_LEAK);
	if (!sd) return;
	AnimationStateData asd;
	asd.skeleton = sd.get();
	AnimationState st(&asd);
	Skeleton sk(sd.get());
	st.set_animation(0, "attack", false);
	leak_step(st, sk, 0.1f);
	CHECK(sk.slots[1].attachment && sk.slots[1].attachment->name == "worm");
	CHECK(sk.draw_order[0] == 2 && sk.draw_order[1] == 0);
	std::vector<float> v;
	sk.world_vertices(1, v);
	NEAR(v[1], 10); // posed: the reach bone sits 90 below its setup
	// The queued next animation replaces it (default mix 0): the tentacle is gone and the order is the setup one.
	st.set_animation(0, "idle", true);
	leak_step(st, sk, 0.1f);
	CHECK(sk.slots[1].attachment == nullptr);
	CHECK(sk.draw_order[0] == 0 && sk.draw_order[1] == 1 && sk.draw_order[2] == 2);
	CHECK(sk.slots[0].attachment && sk.slots[0].attachment->name == "body");
	// Same through a crossfade: the tentacle is dropped when the mix starts, as a discrete key does not blend.
	st.set_animation(0, "attack", false);
	leak_step(st, sk, 0.1f);
	CHECK(sk.slots[1].attachment != nullptr);
	asd.set_mix("attack", "idle", 0.5f);
	st.set_animation(0, "idle", true);
	leak_step(st, sk, 0.1f);
	CHECK(sk.slots[1].attachment == nullptr);
	// A script's own attachment survives animation frames that do not key the slot.
	CHECK(sk.set_attachment("tentacle", "worm"));
	leak_step(st, sk, 0.1f);
	CHECK(sk.slots[1].attachment && sk.slots[1].attachment->name == "worm");
}

static void test_crossfade() {
	auto sd = load(RIG4);
	if (!sd) return;
	AnimationStateData asd;
	asd.skeleton = sd.get();
	asd.set_mix("left", "right", 1);
	AnimationState st(&asd);
	Skeleton sk(sd.get());
	st.set_animation(0, "left", true);
	st.update(0.1f);
	st.apply(sk);
	NEAR(sk.bones[0].x, 20);
	st.set_animation(0, "right", true);
	st.update(0.5f);
	st.apply(sk);
	NEAR(sk.bones[0].x, 25); // halfway from setup+10 to setup+20
	st.update(0.6f);
	st.apply(sk);
	NEAR(sk.bones[0].x, 30);
	CHECK(!st.current(0)->from);
	// Queued animation starts after the current one.
	st.add_animation(0, "spin", false, 0.2f);
	st.update(0.25f);
	CHECK(st.current(0)->animation == sd->find_animation("spin"));
}

static void test_ik() {
	auto sd = load(RIG4);
	if (!sd) return;
	Skeleton sk(sd.get());
	sk.bones[4].x = 20;
	sk.bones[4].y = 0; // target to the right of root
	apply_animation(*sd->find_animation("aim"), sk, -1, 0, false, nullptr, 1, MixBlend::Replace);
	sk.update_world_transform();
	NEAR(sk.bones[1].world_rotation_x(), 0); // arm now points along +x at the target
	NEAR(sk.bones[2].world_x, 30);
}

// Skin-required bones and constraints only act while a skin that lists them is set.
static const char *RIG_SKIN = R"({
 "skeleton": {"spine": "4.2.43", "hash": "h"},
 "bones": [
  {"name": "root"},
  {"name": "arm", "parent": "root", "length": 20},
  {"name": "tall", "parent": "root", "y": 400, "skin": true},
  {"name": "target", "parent": "root", "x": 0, "y": 30}
 ],
 "slots": [],
 "ik": [{"name": "aim", "bones": ["arm"], "target": "target", "skin": true}],
 "skins": [{"name": "default"}, {"name": "short", "ik": ["aim"]}, {"name": "tall", "bones": ["tall"]}]
})";

static void test_skin_gating() {
	auto sd = load(RIG_SKIN);
	if (!sd) return;
	CHECK(sd->bones[2].skin_required);
	CHECK(sd->ik[0].skin_required);
	Skeleton sk(sd.get());
	sk.update_world_transform();
	CHECK(!sk.bones[2].active);
	NEAR(sk.bones[2].world_y, 0); // unposed without a skin that lists it
	NEAR(sk.bones[1].world_rotation_x(), 0); // aim is off without its skin
	CHECK(sk.set_skin("short"));
	sk.setup_pose();
	sk.update_world_transform();
	NEAR(sk.bones[1].world_rotation_x(), 90); // aim now points the arm at the target
	CHECK(!sk.bones[2].active);
	CHECK(sk.set_skin("tall"));
	sk.setup_pose();
	sk.update_world_transform();
	CHECK(sk.bones[2].active);
	NEAR(sk.bones[2].world_y, 400);
	NEAR(sk.bones[1].world_rotation_x(), 0);
}

// A NoScale child under a parent with non-uniform world scale (numbers from the Gardener's fin).
static void test_noscale_nonuniform_parent() {
	auto sd = load(R"({"skeleton": {"spine": "4.2.43"}, "bones": [
	  {"name": "root"},
	  {"name": "stalk", "parent": "root", "rotation": -53.417, "scaleX": 0.8235},
	  {"name": "fin", "parent": "stalk", "rotation": 308.154, "inherit": "noScale"}]})");
	if (!sd) return;
	Skeleton sk(sd.get());
	sk.update_world_transform();
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_NOSCALE_MODE");
	const bool aim = !(m && m[0] == '0');
	NEAR(sk.bones[2].world_rotation_x(), aim ? -110.5157 : -105.263);
	NEAR(std::hypot(sk.bones[2].a, sk.bones[2].c), 1);
	if (aim) {
		// In the game's y-down skeleton (scale y -1) the parent's world matrix is the harness's raw
		// (0.4908, -0.8030, -0.6613, -0.5960), reflected and stretched; the game's fin reads 3.68 deg.
		sk.bones[1].rotation = 53.417f;
		sk.scale_y = -1;
		sk.update_world_transform();
		NEAR(sk.bones[1].a, 0.4908);
		NEAR(sk.bones[1].d, -0.5960);
		NEAR(std::round(sk.bones[2].world_rotation_x() * 10) / 10, 3.7);
	}
}

// A sheared NoScale child under a non-uniform parent aims with its rotation alone (hunter_killer's jaw_r).
static void test_noscale_sheared_child() {
	auto sd = load(R"({"skeleton": {"spine": "4.2.43"}, "bones": [
	  {"name": "root"},
	  {"name": "p", "parent": "root", "rotation": 30, "scaleX": 1.5, "scaleY": 0.6},
	  {"name": "c", "parent": "p", "rotation": -120, "scaleX": 0.5, "scaleY": 1.1, "shearX": 12, "shearY": 13, "inherit": "noScale"}]})");
	if (!sd) return;
	Skeleton sk(sd.get());
	sk.update_world_transform();
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_NOSCALE_MODE");
	if (m && m[0] != '1') return;
	const char *sh = std::getenv("DROIDDECK_NATIVE_SPINE_NOSCALE_AIM_SHEAR");
	const Bone &b = sk.bones[2];
	if (sh && sh[0] == '1') {
		NEAR(b.a, -0.0790);
		NEAR(b.d, -0.1547);
		return;
	}
	NEAR(b.a, -0.1149);
	NEAR(b.b, 1.0748);
	NEAR(b.c, -0.4866);
	NEAR(b.d, -0.2341);
}

// Physics model 2: a rotate-only constraint (inertia 0.5) holds back half of its parent's turn at a
// zero-delta update, then a damped spring pulls it back in fixed 1/60 steps counted from the float clock.
static void test_physics_model2() {
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_MODEL");
	if (m && m[0] != '2') return;
	auto sd = load(R"({"skeleton": {"spine": "4.2.43"}, "bones": [
	  {"name": "root"}, {"name": "head", "parent": "root"},
	  {"name": "ear", "parent": "head", "length": 60}]})");
	if (!sd) return;
	PhysicsData pd;
	pd.bone = 2;
	pd.rotate = 1;
	pd.inertia = 0.5f;
	pd.strength = 100;
	pd.damping = 0.85f;
	sd->physics.push_back(pd);
	Skeleton sk(sd.get());
	sk.update_world_transform(); // starts at the setup pose
	sk.bones[1].rotation = 30;
	sk.update_world_transform(); // zero delta: half the turn is held back
	NEAR(sk.bones[2].world_rotation_x(), 15);
	sk.update(1.0f / 60);
	sk.update_world_transform(); // one step: v = 100 * 15 / 60 deg/s, offset -15 + v / 60
	NEAR(sk.bones[2].world_rotation_x(), 30 - 15 + 25.0 / 60);
	// The float clock runs 1, 1, 1, 0, 1, 1, 2 steps over the next updates (as the game's did).
	std::vector<float> r;
	for (int i = 0; i < 7; i++) {
		sk.update(1.0f / 60);
		sk.update_world_transform();
		r.push_back(sk.bones[2].world_rotation_x());
	}
	NEAR(r[3], r[2]);
	CHECK(std::fabs(r[6] - r[5]) > 1.5f * std::fabs(r[5] - r[4]));
}

// A scale-only physics bone (rotate 0) stretches from movement along the bone as drawn: the turn
// offset it keeps (but does not apply) does not aim its tip.
static void test_physics_scale_tip() {
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_MODEL");
	if (m && m[0] != '2') return;
	auto sd = load(R"({"skeleton": {"spine": "4.2.43"}, "bones": [
	  {"name": "root"}, {"name": "head", "parent": "root"},
	  {"name": "ear", "parent": "head", "length": 60}]})");
	if (!sd) return;
	PhysicsData pd;
	pd.bone = 2;
	pd.rotate = 0;
	pd.scale_x = 1;
	pd.inertia = 0.5f;
	pd.strength = 100;
	pd.damping = 0.85f;
	pd.limit = 5000;
	sd->physics.push_back(pd);
	Skeleton sk(sd.get());
	sk.update_world_transform();
	sk.bones[1].rotation = 90;
	sk.update_world_transform(); // zero delta: the offset holds back half the turn, unapplied
	sk.bones[1].x = 10; // across the ear, which now points along y
	sk.update(1.0f / 60);
	sk.update_world_transform();
	const Bone &e = sk.bones[2];
	const float s = std::hypot(e.a, e.c);
	const char *tip = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_TIP");
	if (tip && tip[0] == '1') {
		CHECK(std::fabs(s - 1) > 0.03f);
	} else {
		CHECK(std::fabs(s - 1) < 0.01f);
	}
}

// A physics bone pointing near 180 degrees whose tip lag crosses the -180/180 seam turns a little,
// not a full turn (sewer_clam's horn_back_1 swung far off the game's here).
static void test_physics_seam() {
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_MODEL");
	if (m && m[0] != '2') return;
	for (float dy : {3.0f, -3.0f}) {
		auto sd = load(R"({"skeleton": {"spine": "4.2.43"}, "bones": [
		  {"name": "root"}, {"name": "head", "parent": "root", "rotation": 179.5},
		  {"name": "ear", "parent": "head", "length": 60}]})");
		if (!sd) return;
		PhysicsData pd;
		pd.bone = 2;
		pd.rotate = 1;
		pd.inertia = 0.5f;
		pd.strength = 100;
		pd.damping = 0.85f;
		pd.limit = 5000;
		sd->physics.push_back(pd);
		Skeleton sk(sd.get());
		sk.update_world_transform();
		float worst = 0;
		for (int i = 0; i < 6; i++) {
			sk.bones[1].y += i == 0 ? dy : 0;
			sk.update(1.0f / 60);
			sk.update_world_transform();
			const Bone &e = sk.bones[2];
			float off = std::fmod(std::fabs(e.world_rotation_x() - 179.5f), 360.0f);
			off = std::min(off, 360 - off);
			worst = std::max(worst, off);
		}
		const char *seam = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_SEAM");
		if (!(seam && seam[0] == '0')) CHECK(worst < 5);
	}
}

// Wind turns a physics bone by force * length / reference scale (sewer_clam's horns, 77 to 180 long,
// all matched the game this way): a 100-long bone pointing up under wind 10, strength 100 settles near
// -0.1 rad off.
static void test_physics_wind_lever() {
	const char *m = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_MODEL");
	if (m && m[0] != '2') return;
	auto sd = load(R"({"skeleton": {"spine": "4.2.43", "referenceScale": 100}, "bones": [
	  {"name": "root"}, {"name": "stalk", "parent": "root", "rotation": 90, "length": 100}]})");
	if (!sd) return;
	CHECK(std::fabs(sd->reference_scale - 100) < 1e-3f);
	PhysicsData pd;
	pd.bone = 1;
	pd.rotate = 1;
	pd.inertia = 0.5f;
	pd.strength = 100;
	pd.damping = 0.85f;
	pd.limit = 5000;
	pd.wind = 10;
	sd->physics.push_back(pd);
	Skeleton sk(sd.get());
	sk.update_world_transform();
	for (int i = 0; i < 600; i++) {
		sk.update(1.0f / 60);
		sk.update_world_transform();
	}
	const float off = sk.bones[1].world_rotation_x() - 90;
	const char *wind = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_WIND");
	if (wind && wind[0] == '0') {
		CHECK(std::fabs(off) < 0.2f);
	} else {
		CHECK(off < -5 && off > -6.5f);
	}
}

static void test_spine3_layout() {
	const char *rig3 = R"({
	 "skeleton": {"spine": "3.8.99"},
	 "bones": [{"name": "root"}, {"name": "b", "parent": "root", "transform": "noScale", "x": 1}],
	 "slots": [{"name": "s", "bone": "b", "attachment": "a"}],
	 "skins": {"default": {"s": {"a": {"width": 2, "height": 2}}}, "alt": {"s": {"a": {"width": 8, "height": 8}}}},
	 "animations": {"go": {"bones": {"b": {"rotate": [{"time": 0, "angle": 0, "curve": [0.5, 0, 0.5, 1]}, {"time": 2, "angle": 180}]}},
	                "deform": {}}}
	})";
	auto sd = load(rig3, 2);
	if (!sd) return;
	CHECK(sd->major_version() == 3);
	CHECK(sd->bones[1].inherit == Inherit::NoScale);
	NEAR(sd->bones[1].x, 2); // scaled on load
	Skeleton sk(sd.get());
	apply_animation(*sd->find_animation("go"), sk, -1, 1, false, nullptr, 1, MixBlend::Replace);
	NEAR(sk.bones[1].rotation, 90); // 3.x normalized curve, symmetric
	std::vector<float> v;
	sk.setup_pose();
	sk.update_world_transform();
	sk.world_vertices(0, v);
	NEAR(v[4] - v[0], 4); // default skin region is 2 wide at scale 2
	CHECK(sk.set_skin("alt"));
	sk.update_world_transform();
	sk.world_vertices(0, v);
	NEAR(v[4] - v[0], 16);
}

static void test_json_reader() {
	JsonValue v;
	std::string err;
	const char *t = R"({"a": [1, -2.5e1, true, null, "xé\n"], "b": {}})";
	CHECK(parse_json(t, std::strlen(t), v, err));
	CHECK(v.get("a")->array.size() == 5);
	NEAR(v.get("a")->array[1].number, -25);
	CHECK(v.get("a")->array[4].string == "x\xc3\xa9\n");
	CHECK(!parse_json("{\"a\": }", 7, v, err));
}


static void test_atlas() {
	const char *a4 = "\nmonsters.png\nsize: 100,50\nfilter: Linear,Linear\npma: true\nbody\nbounds: 10,20,4,2\nfx_spark\nbounds: 0,0,8,6\noffsets: 1,2,10,10\nrotate: 90\n\nsecond.png\nsize: 64,64\nspark\nbounds: 0,0,2,2\nflash\nbounds: 2,0,4,4\nskin\nbounds: 0,32,32,32\n";
	Atlas at;
	std::string err;
	CHECK(parse_atlas(a4, std::strlen(a4), at, err));
	CHECK(at.pages.size() == 2 && at.pages[0].pma && at.pages[0].width == 100);
	CHECK(at.regions.size() == 5);
	const AtlasRegion *body = at.find("body");
	CHECK(body && body->page == 0);
	NEAR(body->u, 0.1);
	NEAR(body->v2, 22.0 / 50);
	const AtlasRegion *fx = at.find("fx_spark");
	CHECK(fx && fx->degrees == 90 && fx->original_width == 10);
	NEAR(fx->u2, 6.0 / 100); // footprint is height wide when turned
	const char *a3 = "page.png\nsize: 16,16\nformat: RGBA8888\nfilter: Nearest,Nearest\nrepeat: none\nr\n  rotate: false\n  xy: 4, 4\n  size: 8, 4\n  orig: 8, 8\n  offset: 0, 2\n  index: -1\n";
	CHECK(parse_atlas(a3, std::strlen(a3), at, err));
	CHECK(at.pages.size() == 1 && !at.pages[0].linear);
	const AtlasRegion *r = at.find("r");
	CHECK(r && r->x == 4 && r->height == 4 && r->original_height == 8 && r->offset_y == 2);

	// Binding: a trimmed region shrinks its quad to the packed pixels; uvs land on the page.
	auto sd = load(RIG4);
	if (!sd) return;
	CHECK(parse_atlas(a4, std::strlen(a4), at, err));
	auto missing = bind_atlas(*sd, at);
	CHECK(missing.empty());
	const Attachment *bodyA = sd->default_skin->find(0, "body");
	CHECK(bodyA->page == 0);
	NEAR(bodyA->region_uv[0], 0.1); // bottom-left u
	NEAR(bodyA->region_uv[1], 22.0 / 50); // bottom-left v (bottom of the region in the page)
	NEAR(bodyA->region_uv[5], 20.0 / 50); // top-right v
	const Attachment *mesh = sd->default_skin->find(1, "skin");
	CHECK(mesh->page == 1 && mesh->page_uvs.size() == 4);
	NEAR(mesh->page_uvs[0], 0);
	NEAR(mesh->page_uvs[1], 0.5); // mesh uv v=0 is the image top: the top of the region in the page
}

// ------------------------------------------------------------------ binary (synthetic data only)

struct BinWriter {
	std::vector<uint8_t> b;
	void u8(int v) { b.push_back(uint8_t(v)); }
	void u32(uint32_t v) {
		for (int i = 3; i >= 0; i--) u8(int((v >> (i * 8)) & 0xff));
	}
	void f(float v) {
		uint32_t u;
		std::memcpy(&u, &v, 4);
		u32(u);
	}
	void v(uint32_t x) {
		do {
			uint8_t c = x & 0x7f;
			x >>= 7;
			u8(c | (x ? 0x80 : 0));
		} while (x);
	}
	void s(const char *t) {
		if (!t) { v(0); return; }
		v(uint32_t(std::strlen(t)) + 1);
		for (const char *c = t; *c; c++) u8(*c);
	}
	void bone(const char *name, int parent, float rot, float x, float y, float len) {
		s(name);
		if (parent >= 0) v(uint32_t(parent));
		for (float x8 : { rot, x, y, 1.0f, 1.0f, 0.0f, 0.0f, len }) f(x8);
		u8(0); // inherit normal
		u8(0); // skin required
	}
};

static std::vector<uint8_t> synthetic_binary() {
	BinWriter w;
	for (int i = 0; i < 8; i++) w.u8(i);
	w.s("4.2.43");
	for (float x : { 0.0f, 0.0f, 100.0f, 100.0f, 100.0f }) w.f(x); // bounds, reference scale
	w.u8(0); // no editor-only data
	const char *strings[] = { "body", "skin", "mesh", "linked" };
	w.v(4);
	for (const char *t : strings) w.s(t);
	// Bones: an arm of two 10-unit bones bent counter-clockwise, its IK target at the tip, and a follower.
	w.v(5);
	w.bone("root", -1, 0, 0, 0, 0);
	w.bone("upper", 0, 90, 0, 0, 10);
	w.bone("lower", 1, 90, 10, 0, 10);
	w.bone("target", 0, 0, -10, 10, 0);
	w.bone("follow", 0, 0, 0, -5, 0);
	// Slots.
	w.v(2);
	w.s("a"); w.v(0); w.u32(0xffffffff); w.u32(0xffffffff); w.v(1); w.v(0);
	w.s("b"); w.v(2); w.u32(0xff000080); w.u32(0x10203040); w.v(3); w.v(1);
	// IK: bend positive, mix 1.
	w.v(1);
	w.s("ik"); w.v(0); w.v(2); w.v(1); w.v(2); w.v(3); w.u8(2 | 32);
	// Transform (world): offsets rotation 10, x 1, y 2; mixes rotate 1, x 1, y 0.5.
	w.v(1);
	w.s("tc"); w.v(1); w.v(1); w.v(4); w.v(3);
	w.u8(8 | 16 | 32); w.f(10); w.f(1); w.f(2);
	w.u8(2 | 4 | 8); w.f(1); w.f(1); w.f(0.5f);
	w.v(0); // path constraints
	w.v(0); // physics constraints
	// Default skin.
	w.v(2);
	w.v(0); w.v(1); w.v(1);
	w.u8(0 | 32 | 64 | 128); w.u32(0x00ff00ff); // region with color, a 4-image sequence and rotation
	w.v(4); w.v(1); w.v(2); w.v(0); w.f(90);
	for (float x : { 1.0f, 2.0f, 1.0f, 1.0f, 20.0f, 10.0f }) w.f(x);
	w.v(1); w.v(2);
	w.v(3); w.u8(2); w.v(3); w.v(3); // mesh: hull 3, 3 vertices
	for (float x : { 0.0f, 0.0f, 10.0f, 0.0f, 0.0f, 10.0f }) w.f(x);
	for (float x : { 0.0f, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f }) w.f(x);
	w.v(0); w.v(1); w.v(2);
	w.v(4); w.u8(3 | 128); w.v(0); w.v(3); // linked mesh sharing deform keys with "mesh"
	w.v(0); // named skins
	// Events.
	w.v(1);
	w.s("hit"); w.v(5); w.f(1.5f); w.s("str"); w.s(nullptr);
	// One animation.
	w.v(1);
	w.s("anim"); w.v(0);
	w.v(1); w.v(1); w.v(2); // slot 1, two timelines
	w.u8(0); w.v(2); w.f(0); w.v(4); w.f(0.75f); w.v(3); // attachment: linked, then mesh
	w.u8(5); w.v(2); w.v(0); w.f(0); w.u8(255); w.f(1); w.u8(0); w.u8(0); // alpha 1 -> 0, linear
	w.v(1); w.v(0); w.v(2); // bone 0, two timelines
	w.u8(0); w.v(2); w.v(1); w.f(0); w.f(0); w.f(1); w.f(90); w.u8(2);
	for (float x : { 0.25f, 0.0f, 0.75f, 90.0f }) w.f(x); // rotate 0 -> 90, eased symmetric bezier
	w.u8(1); w.v(2); w.v(0); w.f(0); w.f(0); w.f(0); w.f(1); w.f(10); w.f(20); w.u8(1); // translate, stepped
	w.v(1); w.v(0); w.v(2); w.v(0); // ik timeline
	w.u8(1 | 8); w.f(0); // mix 1, bend positive
	w.u8(1 | 2 | 32 | 64); w.f(1); w.f(0.25f); // mix 0.25, stretch, bend negative; stepped from the frame before
	w.v(1); w.v(0); w.v(1); w.v(0); w.f(0); for (float x : { 0.5f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f }) w.f(x);
	w.v(0); w.v(0); // path, physics timelines
	w.v(1); w.v(0); w.v(2); w.v(1); w.v(1); w.v(3); w.u8(0); w.v(2); w.v(0); // deform on "mesh"
	w.f(0); w.v(0);
	w.f(1); w.u8(0); w.v(2); w.v(2); w.f(3); w.f(4); // curve right after the time, then count 2 from offset 2
	w.v(0); w.v(1); w.v(1); w.u8(1); w.v(1); w.f(0); w.u32(0 << 4 | 1); w.f(0.1f); // sequence on "body": once, 0.1 s per image
	w.v(1); w.f(0.25f); w.v(1); w.v(1); w.v(0xffffffffu); // draw order: slot 1 moves back one
	w.v(1); w.f(0.75f); w.v(0); w.v(14); w.f(2); w.u8(0); // event: int 7, float 2, data string
	return w.b;
}

// Path and physics constraints, a path attachment, a named skin and a path timeline, in the layouts
// read from real 4.2 files (see skel_binary.cpp).
static std::vector<uint8_t> synthetic_path_physics(const std::vector<float> &curve = { -5, 0, 0, 0, 5, 0, 15, 0, 20, 0, 25, 0 }) {
	BinWriter w;
	for (int i = 0; i < 8; i++) w.u8(i);
	w.s("4.2.43");
	for (float x : { 0.0f, 0.0f, 100.0f, 100.0f, 100.0f }) w.f(x);
	w.u8(0);
	w.v(1); w.s("path");
	w.v(3);
	w.bone("root", -1, 0, 0, 0, 0);
	w.bone("b", 0, 90, 1, 4, 10); // placed by the path
	w.bone("c", 0, 0, 0, 10, 10); // swings with physics
	w.v(1);
	w.s("s"); w.v(0); w.u32(0xffffffff); w.u32(0xffffffff); w.v(1); w.v(0);
	w.v(0); w.v(0); // ik, transform
	w.v(1); // path: percent position, fixed spacing, chain rotate
	w.s("follow"); w.v(0); w.u8(0); w.v(1); w.v(1); w.v(0); w.u8(1 | 1 << 1 | 1 << 3);
	for (float x : { 0.25f, 5.0f, 1.0f, 1.0f, 0.5f }) w.f(x);
	w.v(1); // physics: rotate, limit and mass follow; mix follows the global flags byte
	w.s("jiggle"); w.v(1); w.v(2); w.u8(8 | 64 | 128); w.f(1); w.f(100);
	w.u8(30); for (float x : { 0.5f, 80.0f, 0.9f, 2.0f, 3.0f, 0.0f }) w.f(x);
	w.u8(128); w.f(0.75f);
	w.v(1); w.v(0); w.v(1); w.v(1); // default skin: slot 0, "path"
	w.u8(4 | 32); w.v(6); // path attachment, constant speed: a straight 20-unit curve from (0, 0) to (20, 0)
	for (float x : curve) w.f(x);
	w.f(20); w.f(40); // one curve length per 3 vertices
	w.v(1); w.s("alt"); w.v(0); for (int i = 0; i < 4; i++) w.v(0); w.v(0); // named skin, inline name
	w.v(0); // events
	w.v(1); w.s("go"); w.v(0);
	w.v(0); w.v(0); w.v(0); w.v(0); // slot, bone, ik, transform timelines
	w.v(1); w.v(0); w.v(1); w.u8(0); w.v(2); w.v(0); // path position: 0 -> 1 over 1 s
	w.f(0); w.f(0.25f); w.f(1); w.f(0.75f); w.u8(0);
	// Physics: every constraint's mix (target 0) 1 -> 0, then constraint 0's type-5 setting (wind, held at -2).
	w.v(2);
	w.v(0); w.v(1); w.u8(7); w.v(2); w.v(0); w.f(0); w.f(1); w.f(1); w.f(0); w.u8(0);
	w.v(1); w.v(1); w.u8(5); w.v(1); w.v(0); w.f(0); w.f(-2);
	w.v(1); w.v(0); w.v(1); w.v(0); w.v(1); w.v(1); w.u8(0); w.v(2); w.v(0); // deform on "path"
	w.f(0); w.v(0);
	w.f(1); w.u8(1); w.v(2); w.v(4); w.f(7); w.f(8); // stepped, 2 floats from offset 4
	w.v(0); w.v(0); // draw order, events
	return w.b;
}

static void test_binary_path_physics() {
	std::vector<uint8_t> bin = synthetic_path_physics();
	std::string err;
	auto sd = load_binary(bin.data(), bin.size(), 2, err);
	if (!sd) {
		std::printf("path/physics load error: %s\n", err.c_str());
		failures++;
		return;
	}
	CHECK(sd->paths.size() == 1 && sd->physics.size() == 1 && sd->skins.size() == 2);
	if (sd->paths.size() != 1 || sd->physics.size() != 1 || sd->skins.size() != 2) {
		return;
	}
	const PathData &p = sd->paths[0];
	CHECK(p.bones.size() == 1 && p.bones[0] == 1 && p.target == 0);
	CHECK(p.position_mode == 1 && p.spacing_mode == 1 && p.rotate_mode == 1);
	NEAR(p.position, 0.25); // percent: not scaled
	NEAR(p.spacing, 10); // fixed: scaled
	NEAR(p.mix_y, 0.5);
	const PhysicsData &ph = sd->physics[0];
	CHECK(ph.bone == 2 && ph.order == 1);
	NEAR(ph.rotate, 1);
	NEAR(ph.limit, 200);
	NEAR(ph.fps, 30);
	NEAR(ph.mass_inverse, 2);
	NEAR(ph.wind, 3);
	NEAR(ph.gravity, 0);
	NEAR(ph.mix, 0.75);
	CHECK(sd->skins[1]->name == "alt");
	const Attachment *path = sd->default_skin->find(0, "path");
	CHECK(path && path->type == AttachmentType::Path && path->constant_speed && !path->closed);
	CHECK(path && path->lengths.size() == 2 && path->vertex_count == 6);
	if (path && path->lengths.size() == 2) {
		NEAR(path->lengths[0], 40);
	}
	const Animation *anim = sd->find_animation("go");
	const char *settings_env = std::getenv("DROIDDECK_NATIVE_SPINE_PHYSICS_SETTINGS");
	const bool settings = !(settings_env && settings_env[0] == '0');
	const size_t want = settings ? 4 : 3;
	CHECK(anim && anim->timelines.size() == want);
	if (anim && anim->timelines.size() == want) {
		const Timeline &pos = anim->timelines[0];
		CHECK(pos.type == TimelineType::PathPosition);
		NEAR(pos.curve.evaluate(0.5f, 0), 0.5);
		const Timeline &mix = anim->timelines[1];
		CHECK(mix.type == TimelineType::PhysicsMix && mix.target == -1);
		NEAR(mix.curve.evaluate(0.5f, 0), 0.5);
		if (settings) {
			const Timeline &wind = anim->timelines[2];
			CHECK(wind.type == TimelineType::PhysicsSetting && wind.target == 0 && wind.setting == 5);
			NEAR(wind.curve.evaluate(0.5f, 0), -2);
		}
		const Timeline &def = anim->timelines[want - 1];
		CHECK(def.type == TimelineType::Deform && def.deforms.size() == 2 && def.curve.kinds[0] == Curve::STEPPED);
		if (def.deforms.size() == 2 && def.deforms[1].size() == 6) {
			NEAR(def.deforms[1][4], 14);
			NEAR(def.deforms[1][5], 16);
		}
	}
	CHECK(!load_binary(bin.data(), bin.size() - 1, 1, err));

	// At scale 1: the path puts "b" a quarter along (x 5), halfway to y 0 (mix y 0.5) and, chained to the
	// point 5 further on, pointing along the path.
	auto one = load_binary(bin.data(), bin.size(), 1, err);
	CHECK(one != nullptr);
	if (!one) {
		return;
	}
	Skeleton sk(one.get());
	sk.update_world_transform();
	const Bone &b = sk.bones[1];
	// Path eval mode 1 maps distance to the curve parameter through a 10-step table and evaluates the
	// curve there, so an unevenly parameterized straight curve lands within a few hundredths.
	CHECK(std::fabs(b.world_x - 5) < 0.05);
	NEAR(b.world_y, 2);
	NEAR(b.world_rotation_x(), 0);
	NEAR(b.rotation, 90); // the animated pose is kept for the next frame
	sk.paths[0].position = 0.5f;
	sk.update_world_transform();
	NEAR(b.world_x, 10);

	// Physics: at rest the bone stays put; moved up, its tip lags and it turns clockwise, then settles.
	const Bone &c = sk.bones[2];
	for (int i = 0; i < 30; i++) {
		sk.update(1.0f / 30);
		sk.update_world_transform();
	}
	NEAR(c.world_rotation_x(), 0);
	sk.y += 10;
	sk.update(1.0f / 30);
	sk.update_world_transform();
	float swung = c.world_rotation_x();
	CHECK(swung < -3);
	for (int i = 0; i < 300; i++) {
		sk.update(1.0f / 30);
		sk.update_world_transform();
	}
	CHECK(std::fabs(c.world_rotation_x()) < 1);
	NEAR(c.world_y, 20);
}

// Chain rotation on a bent path. Every mode aims the bone at a point on the curve; what differs is
// which point. Mode 1 (the default, matching the game) takes the point the gap away along the path's
// 10-chord table, with length gaps stretched by table length over stored length; mode 2 takes the curve
// point exactly the gap away in a straight line; mode 0 places by arc without chaining.
static void test_path_chain_bend() {
	// One curve from (0, 0) to (20, 20) bending through (20, 0): a sharp turn. Stored length 20.
	std::vector<uint8_t> bin = synthetic_path_physics({ -5, 0, 0, 0, 20, 0, 20, 0, 20, 20, 20, 25 });
	std::string err;
	auto sd = load_binary(bin.data(), bin.size(), 1, err);
	CHECK(sd != nullptr);
	if (!sd) {
		return;
	}
	auto bez = [](float t, float &x, float &y) {
		const float u = 1 - t;
		x = 3 * u * u * t * 20 + 3 * u * t * t * 20 + t * t * t * 20;
		y = t * t * t * 20;
	};
	// Distance along the 10-chord table to bezier parameter t.
	float chord[10], table = 0;
	for (int k = 0; k < 10; k++) {
		float x0, y0, x1, y1;
		bez(k / 10.0f, x0, y0);
		bez((k + 1) / 10.0f, x1, y1);
		chord[k] = std::hypot(x1 - x0, y1 - y0);
		table += chord[k];
	}
	auto table_dist = [&](float t) {
		float d = 0;
		const int k = std::min(int(t * 10), 9);
		for (int i = 0; i < k; i++) {
			d += chord[i];
		}
		return d + (t * 10 - k) * chord[k];
	};
	struct Aim { float miss, straight, along; };
	// For each place along the bend: how far the bone's ray misses the curve, and the straight and table
	// distances from the bone's start to the curve point it aims at.
	auto aims = [&](int spacing_mode) {
		sd->paths[0].spacing_mode = spacing_mode;
		Skeleton sk(sd.get());
		// Length spacing: the bone's 10 plus -5 gives the same 5-unit gap as fixed spacing 5.
		sk.paths[0].spacing = spacing_mode == 0 ? -5.0f : 5.0f;
		const Bone &b = sk.bones[1];
		std::vector<Aim> out;
		for (float pos : { 0.25f, 0.4f, 0.5f, 0.6f }) {
			sk.paths[0].position = pos;
			sk.update_world_transform();
			const float r = std::atan2(b.c, b.a), dx = std::cos(r), dy = std::sin(r);
			const float sx = b.world_x, sy = b.world_y * 2 - 4; // undo mix y 0.5 (rest y 4)
			Aim a { 1e9f, 0, 0 };
			float start_t = 0, start_miss = 1e9f, hit_t = 0;
			for (int k = 0; k <= 20000; k++) {
				const float t = k / 20000.0f;
				float x, y;
				bez(t, x, y);
				const float ox = x - sx, oy = y - sy, ahead = ox * dx + oy * dy;
				if (std::hypot(ox, oy) < start_miss) {
					start_miss = std::hypot(ox, oy);
					start_t = t;
				}
				const float miss = std::fabs(ox * dy - oy * dx);
				if (ahead > 2 && miss < a.miss) {
					a.miss = miss;
					a.straight = ahead;
					hit_t = t;
				}
			}
			a.along = table_dist(hit_t) - table_dist(start_t);
			out.push_back(a);
		}
		return out;
	};
	// Fixed spacing keeps arc positions in every mode (the Gardener's stalks sit there in the game).
	float fixed_off = 0;
	for (const Aim &a : aims(1)) {
		fixed_off = std::max(fixed_off, std::fabs(a.straight - 5));
	}
	CHECK(fixed_off > 0.05f);
	const char *mode = std::getenv("DROIDDECK_NATIVE_SPINE_PATH_CHAIN");
	const char *eval = std::getenv("DROIDDECK_NATIVE_SPINE_PATH_EVAL");
	const char *stretch = std::getenv("DROIDDECK_NATIVE_SPINE_PATH_STRETCH");
	if (eval && std::atoi(eval) == 0) {
		return; // eval 0 walks table chords, not the curve
	}
	const int m = mode ? std::atoi(mode) : 1;
	const float scale = stretch && stretch[0] == '0' ? 1.0f : table / 20;
	CHECK(table > 25); // the bend is much longer than the stored 20, so the stretch shows
	for (const Aim &a : aims(0)) {
		CHECK(a.miss < 0.02f);
		if (m == 1) {
			CHECK(std::fabs(a.along - 5 * scale) < 0.03f);
		} else if (m == 2 && scale == 1) {
			CHECK(std::fabs(a.straight - 5) < 0.03f);
		}
	}
}

static void test_binary() {
	std::vector<uint8_t> bin = synthetic_binary();
	std::string err;
	auto sd = load_binary(bin.data(), bin.size(), 1, err);
	if (!sd) {
		std::printf("binary load error: %s\n", err.c_str());
		failures++;
		return;
	}
	CHECK(sd->version == "4.2.43" && sd->hash == "0001020304050607");
	CHECK(sd->bones.size() == 5 && sd->bones[2].parent == 1);
	CHECK(sd->slots[1].blend == BlendMode::Additive && sd->slots[1].has_dark);
	NEAR(sd->slots[1].color.a, 128.0 / 255);
	CHECK(sd->ik.size() == 1 && sd->ik[0].bend_positive && sd->ik[0].mix == 1);
	CHECK(sd->transforms.size() == 1 && !sd->transforms[0].local);
	CHECK(sd->events[0].int_value == -3 && sd->events[0].string_value == "str");
	const Attachment *region = sd->default_skin->find(0, "body");
	CHECK(region && region->type == AttachmentType::Region);
	NEAR(region->rotation, 90);
	CHECK(region->has_sequence && region->path == "body01" && region->sequence.frame_path(region->sequence_base, 3) == "body04");
	NEAR(region->color.g, 1);
	NEAR(region->color.r, 0);
	const Attachment *mesh = sd->default_skin->find(1, "mesh");
	const Attachment *linked = sd->default_skin->find(1, "linked");
	CHECK(mesh && linked && linked->triangles.size() == 3 && linked->timeline_attachment == mesh);

	// The solved IK chain reproduces the authored bend; the follower takes the target's rotation and position.
	Skeleton sk(sd.get());
	sk.update_world_transform();
	NEAR(std::cos(sk.bones[2].world_rotation_x() * 3.14159265 / 180), -1); // pointing along -x
	NEAR(sk.bones[4].world_rotation_x(), 10);
	NEAR(sk.bones[4].world_x, -9);
	NEAR(sk.bones[4].world_y, 3.5);
	NEAR(sk.bones[4].y, -5); // the animated pose is kept; constraints only change the world transform

	const Animation *anim = sd->find_animation("anim");
	CHECK(anim && anim->duration == 1);
	std::vector<Event> ev;
	sk.setup_pose();
	apply_animation(*anim, sk, -1, 0.5f, false, &ev, 1, MixBlend::Replace);
	NEAR(sk.bones[0].rotation, 45); // symmetric ease: halfway at half time
	NEAR(sk.bones[0].x, 0); // stepped
	NEAR(sk.slots[1].color.a, 0.5);
	CHECK(sk.slots[1].attachment == linked);
	CHECK(sk.draw_order[0] == 1 && sk.draw_order[1] == 0);
	CHECK(sk.ik[0].mix == 1 && sk.ik[0].bend_positive);
	NEAR(sk.transforms[0].mix_rotate, 0.5);
	CHECK(sk.slots[0].sequence_index == 3); // once: 5 images in at 0.1 s each, held on the last
	CHECK(ev.empty());
	sk.setup_pose();
	apply_animation(*anim, sk, -1, 0.25f, false, nullptr, 1, MixBlend::Replace);
	CHECK(sk.slots[0].sequence_index == 2);
	apply_animation(*anim, sk, 0.5f, 1, false, &ev, 1, MixBlend::Replace);
	NEAR(sk.bones[0].x, 10);
	NEAR(sk.bones[0].y, 20);
	CHECK(sk.slots[1].attachment == mesh);
	CHECK(ev.size() == 1 && ev[0].int_value == 7 && ev[0].string_value == "str");
	NEAR(sk.ik[0].mix, 0.25);
	CHECK(!sk.ik[0].bend_positive && sk.ik[0].stretch);
	CHECK(sk.slots[1].deform.size() == 6);
	if (sk.slots[1].deform.size() == 6) {
		NEAR(sk.slots[1].deform[2], 3);
		NEAR(sk.slots[1].deform[3], 4);
	}

	// Damaged files fail cleanly.
	CHECK(!load_binary(bin.data(), bin.size() - 1, 1, err));
	bin.push_back(0);
	CHECK(!load_binary(bin.data(), bin.size(), 1, err));
	bin.pop_back();
	bin[9] = '3'; // version "4.3.43"
	CHECK(!load_binary(bin.data(), bin.size(), 1, err));
}

int main() {
	test_atlas();
	test_json_reader();
	test_world_transforms();
	test_region_and_weighted_mesh();
	test_linear_and_bezier();
	test_slots_events_draw_order_deform();
	test_crossfade();
	test_animation_leaves_slots_at_setup();
	test_ik();
	test_skin_gating();
	test_noscale_nonuniform_parent();
	test_noscale_sheared_child();
	test_physics_model2();
	test_physics_scale_tip();
	test_physics_seam();
	test_physics_wind_lever();
	test_spine3_layout();
	test_binary();
	test_binary_path_physics();
	test_path_chain_bend();
	if (failures) {
		std::printf("%d failure(s)\n", failures);
		return 1;
	}
	std::printf("skel tests OK\n");
	return 0;
}

// Feature census for one Spine skeleton file, using the stand-in's own loader (the same data model the phone runs).
// Prints one JSON object: {"file": ..., "version": ..., "features": {name: count}, "unsupported": [...]}.
//   census FILE...      (binary .skel 4.2, or .json)
// What is counted is what the file's DATA uses; whether the stand-in implements it is decided in census_report.py.
#include "skel/skel.h"
#include <cstdio>
#include <cstring>
#include <map>
#include <string>
#include <vector>
using namespace skel;

static std::vector<uint8_t> slurp(const char *p) {
	std::vector<uint8_t> d;
	FILE *f = fopen(p, "rb");
	if (!f) return d;
	uint8_t b[65536];
	size_t n;
	while ((n = fread(b, 1, sizeof b, f)) > 0) d.insert(d.end(), b, b + n);
	fclose(f);
	return d;
}
static std::string esc(const std::string &s) {
	std::string o;
	for (char c : s) {
		if (c == '"' || c == '\\') o += '\\';
		o += c;
	}
	return o;
}

int main(int argc, char **argv) {
	for (int ai = 1; ai < argc; ai++) {
		auto d = slurp(argv[ai]);
		std::string err;
		std::unique_ptr<SkeletonData> sd;
		if (!d.empty() && d[0] == '{') sd = load_json((const char *)d.data(), d.size(), 1, err);
		else sd = load_binary(d.data(), d.size(), 1, err);
		if (!sd) {
			printf("{\"file\":\"%s\",\"error\":\"%s\"}\n", esc(argv[ai]).c_str(), esc(err).c_str());
			continue;
		}
		std::map<std::string, int> f;
		static const char *inh[] = { "normal", "onlyTranslation", "noRotationOrReflection", "noScale", "noScaleOrReflection" };
		static const char *bl[] = { "normal", "additive", "multiply", "screen" };
		for (auto &b : sd->bones) {
			f[std::string("bone.inherit.") + inh[int(b.inherit)]]++;
			if (b.skin_required) f["bone.skin_required"]++;
			if (b.shear_x != 0 || b.shear_y != 0) f["bone.shear"]++;
			if (b.scale_x < 0 || b.scale_y < 0) f["bone.negative_scale"]++;
		}
		f["bone"] += int(sd->bones.size());
		for (auto &s : sd->slots) {
			f[std::string("slot.blend.") + bl[int(s.blend)]]++;
			if (s.has_dark) f["slot.two_color_tint"]++;
		}
		f["slot"] += int(sd->slots.size());
		f["skin"] += int(sd->skins.size());
		if (sd->skins.size() > 1) f["skin.multiple"]++;
		for (auto &sk : sd->skins) {
			for (auto &m : sk->slots)
				for (auto &kv : m) {
					const Attachment &a = *kv.second;
					switch (a.type) {
						case AttachmentType::Region: f["attachment.region"]++; break;
						case AttachmentType::Mesh:
							if (a.timeline_attachment != &a) f["attachment.linked_mesh"]++;
							else if (a.weighted()) f["attachment.mesh_weighted"]++;
							else f["attachment.mesh"]++;
							break;
						case AttachmentType::BoundingBox: f["attachment.bounding_box"]++; break;
						case AttachmentType::Path: f["attachment.path"]++; break;
						case AttachmentType::Point: f["attachment.point"]++; break;
						case AttachmentType::Clipping: f["attachment.clipping"]++; break;
					}
					if (a.has_sequence) f["attachment.sequence"]++;
				}
		}
		for (auto &c : sd->ik) {
			f["constraint.ik"]++;
			if (c.bones.size() == 1) f["constraint.ik.one_bone"]++;
			if (c.bones.size() == 2) f["constraint.ik.two_bone"]++;
			if (c.softness != 0) f["constraint.ik.softness"]++;
			if (c.stretch) f["constraint.ik.stretch"]++;
			if (c.compress) f["constraint.ik.compress"]++;
			if (c.uniform) f["constraint.ik.uniform"]++;
			if (c.skin_required) f["constraint.skin_required"]++;
		}
		for (auto &c : sd->transforms) {
			f["constraint.transform"]++;
			f[c.local ? (c.relative ? "constraint.transform.local_relative" : "constraint.transform.local_absolute")
					  : (c.relative ? "constraint.transform.world_relative" : "constraint.transform.world_absolute")]++;
			if (c.skin_required) f["constraint.skin_required"]++;
		}
		for (auto &c : sd->paths) {
			f["constraint.path"]++;
			f["constraint.path.rotate_mode." + std::to_string(c.rotate_mode)]++;
			f["constraint.path.spacing_mode." + std::to_string(c.spacing_mode)]++;
			f["constraint.path.position_mode." + std::to_string(c.position_mode)]++;
			if (c.skin_required) f["constraint.skin_required"]++;
		}
		f["constraint.physics"] += int(sd->physics.size());
		f["event"] += int(sd->events.size());
		static const char *tn[] = { "rotate", "translate", "translate_x", "translate_y", "scale", "scale_x", "scale_y", "shear",
			"shear_x", "shear_y", "attachment", "rgba", "rgb", "alpha", "rgba2", "rgb2", "deform", "draw_order", "event", "ik",
			"inherit", "transform", "sequence", "path_position", "path_spacing", "path_mix", "physics_mix", "physics_setting" };
		for (auto &a : sd->animations) {
			f["animation"]++;
			std::map<int, int> seen;
			for (auto &t : a.timelines) {
				f[std::string("timeline.") + tn[int(t.type)]]++;
				for (uint8_t k : t.curve.kinds) {
					if (k == Curve::BEZIER) { f["curve.bezier"]++; break; }
				}
			}
		}
		std::string un;
		for (auto &u : sd->unsupported) un += (un.empty() ? "\"" : ",\"") + esc(u) + "\"";
		printf("{\"file\":\"%s\",\"version\":\"%s\",\"features\":{", esc(argv[ai]).c_str(), esc(sd->version).c_str());
		bool first = true;
		for (auto &kv : f) {
			printf("%s\"%s\":%d", first ? "" : ",", kv.first.c_str(), kv.second);
			first = false;
		}
		printf("},\"unsupported\":[%s]}\n", un.c_str());
	}
}

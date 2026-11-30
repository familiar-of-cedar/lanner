// Clean-room code for DroidDeck/Kestrel: written from scratch from public format notes and first principles.
// Written from scratch. The world transform, constraint and update-order code (the section "world transforms and
// constraints" in skel.cpp) was written after reading what the official spine-runtimes 4.2 sources compute (the licence allows
// reading) so that it matches the game's runtime number for number; the structure, names and code are our own.
#include "skel.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstdio>

namespace skel {

namespace {

constexpr float DEG = 3.14159265358979323846f / 180.0f;

float wrap180(float degrees) {
	degrees = std::fmod(degrees, 360.0f);
	if (degrees > 180) {
		degrees -= 360;
	} else if (degrees < -180) {
		degrees += 360;
	}
	return degrees;
}

float cubic(float p0, float p1, float p2, float p3, float s) {
	float u = 1 - s;
	return u * u * u * p0 + 3 * u * u * s * p1 + 3 * u * s * s * p2 + s * s * s * p3;
}

} // namespace

// ---------------------------------------------------------------- attachments and skins

void Attachment::update_region_offsets() {
	float w = width * scale_x, h = height * scale_y;
	float l = (trim[0] - 0.5f) * w, b = (trim[1] - 0.5f) * h, r = (trim[2] - 0.5f) * w, t = (trim[3] - 0.5f) * h;
	float cs = std::cos(rotation * DEG), sn = std::sin(rotation * DEG);
	const float corners[8] = { l, b, r, b, r, t, l, t }; // BL, BR, TR, TL
	for (int i = 0; i < 4; i++) {
		float lx = corners[i * 2], ly = corners[i * 2 + 1];
		offset[i * 2] = x + lx * cs - ly * sn;
		offset[i * 2 + 1] = y + lx * sn + ly * cs;
	}
}

std::string Sequence::frame_path(const std::string &base, int index) const {
	std::string n = std::to_string(start + index);
	while (int(n.size()) < digits) {
		n.insert(n.begin(), '0');
	}
	return base + n;
}

Attachment *Skin::find(int slot, const std::string &key) const {
	if (slot < 0 || slot >= int(slots.size())) {
		return nullptr;
	}
	auto it = slots[slot].find(key);
	return it == slots[slot].end() ? nullptr : it->second.get();
}

// ---------------------------------------------------------------- curves

void Curve::add(float t, const float *values, Kind kind) {
	frames.push_back(t);
	for (int c = 0; c < channels; c++) {
		frames.push_back(values[c]);
	}
	kinds.push_back(kind);
	beziers.resize(kinds.size() * channels * 4, 0.0f);
}

void Curve::set_bezier(int frame, int channel, float cx1, float cy1, float cx2, float cy2) {
	kinds[frame] = BEZIER;
	float *b = &beziers[(frame * channels + channel) * 4];
	b[0] = cx1;
	b[1] = cy1;
	b[2] = cx2;
	b[3] = cy2;
}

int Curve::search(float t) const {
	int n = frame_count();
	int lo = 0, hi = n - 1;
	while (lo < hi) {
		int mid = (lo + hi + 1) / 2;
		if (time(mid) <= t) {
			lo = mid;
		} else {
			hi = mid - 1;
		}
	}
	return lo;
}

float Curve::evaluate(float t, int channel) const {
	int n = frame_count();
	if (n == 0) {
		return 0;
	}
	int i = search(t);
	float v0 = value(i, channel);
	if (i == n - 1 || t < time(i) || (t == time(i) && kinds[i] != BEZIER)) {
		return v0;
	}
	float t0 = time(i), t1 = time(i + 1), v1 = value(i + 1, channel);
	switch (kinds[i]) {
		case STEPPED:
			return v0;
		case LINEAR:
			return v0 + (v1 - v0) * (t - t0) / (t1 - t0);
		case BEZIER: {
			const float *b = &beziers[(i * channels + channel) * 4];
			// The game reads a curve as straight lines between points at s = 1/10, 2/10 ... of the cubic:
			// sewer_clam's top bone matched Proton to 0.0003 degrees that way, 0.0055 with the exact curve
			// (hunter_killer's tail compounds that to 2 px). DROIDDECK_NATIVE_SPINE_BEZIER=0 solves exactly,
			// another number sets how many segments.
			static const int segments = [] {
				const char *v = std::getenv("DROIDDECK_NATIVE_SPINE_BEZIER");
				return v ? std::max(std::atoi(v), 0) : 10;
			}();
			if (segments > 0) {
				float px = t0, py = v0;
				for (int k = 1; k < segments; k++) {
					const float s = float(k) / segments;
					const float x = cubic(t0, b[0], b[2], t1, s), y = cubic(v0, b[1], b[3], v1, s);
					if (x >= t) {
						return x > px ? py + (y - py) * (t - px) / (x - px) : y;
					}
					px = x;
					py = y;
				}
				return t1 > px ? py + (v1 - py) * (t - px) / (t1 - px) : v1;
			}
			// x(s) is monotonic for valid curves; bisect for the s whose x equals t.
			float lo = 0, hi = 1;
			for (int k = 0; k < 24; k++) {
				float mid = (lo + hi) * 0.5f;
				if (cubic(t0, b[0], b[2], t1, mid) < t) {
					lo = mid;
				} else {
					hi = mid;
				}
			}
			return cubic(v0, b[1], b[3], v1, (lo + hi) * 0.5f);
		}
	}
	return v0;
}

// ---------------------------------------------------------------- setup data lookups

int SkeletonData::find_bone(const std::string &name) const {
	for (const auto &b : bones) {
		if (b.name == name) {
			return b.index;
		}
	}
	return -1;
}

int SkeletonData::find_slot(const std::string &name) const {
	for (const auto &s : slots) {
		if (s.name == name) {
			return s.index;
		}
	}
	return -1;
}

const Skin *SkeletonData::find_skin(const std::string &name) const {
	for (const auto &s : skins) {
		if (s->name == name) {
			return s.get();
		}
	}
	return nullptr;
}

const Animation *SkeletonData::find_animation(const std::string &name) const {
	for (const auto &a : animations) {
		if (a.name == name) {
			return &a;
		}
	}
	return nullptr;
}

const EventData *SkeletonData::find_event(const std::string &name) const {
	for (const auto &e : events) {
		if (e.name == name) {
			return &e;
		}
	}
	return nullptr;
}

int SkeletonData::find_ik(const std::string &name) const {
	for (size_t i = 0; i < ik.size(); i++) {
		if (ik[i].name == name) {
			return int(i);
		}
	}
	return -1;
}

int SkeletonData::find_transform(const std::string &name) const {
	for (size_t i = 0; i < transforms.size(); i++) {
		if (transforms[i].name == name) {
			return int(i);
		}
	}
	return -1;
}

int SkeletonData::major_version() const {
	return version.empty() ? 0 : std::atoi(version.c_str());
}

// ---------------------------------------------------------------- posed skeleton

void Bone::setup() {
	x = data->x;
	y = data->y;
	rotation = data->rotation;
	scale_x = data->scale_x;
	scale_y = data->scale_y;
	shear_x = data->shear_x;
	shear_y = data->shear_y;
	inherit = data->inherit;
}

float Bone::world_rotation_x() const { return std::atan2(c, a) / DEG; }
float Bone::world_scale_x() const { return std::sqrt(a * a + c * c); }
float Bone::world_scale_y() const { return std::sqrt(b * b + d * d); }

void Slot::setup(const Skeleton &skeleton) {
	color = data->color;
	dark = data->dark;
	attachment = data->attachment.empty() ? nullptr : skeleton.attachment(data->index, data->attachment);
	deform.clear();
	sequence_index = -1;
}

Skeleton::Skeleton(const SkeletonData *d) : data(d) {
	bones.resize(d->bones.size());
	for (size_t i = 0; i < bones.size(); i++) {
		bones[i].data = &d->bones[i];
	}
	slots.resize(d->slots.size());
	for (size_t i = 0; i < slots.size(); i++) {
		slots[i].data = &d->slots[i];
	}
	ik.resize(d->ik.size());
	for (size_t i = 0; i < ik.size(); i++) {
		ik[i].data = &d->ik[i];
	}
	transforms.resize(d->transforms.size());
	for (size_t i = 0; i < transforms.size(); i++) {
		transforms[i].data = &d->transforms[i];
	}
	paths.resize(d->paths.size());
	for (size_t i = 0; i < paths.size(); i++) {
		paths[i].data = &d->paths[i];
	}
	physics.resize(d->physics.size());
	for (size_t i = 0; i < physics.size(); i++) {
		physics[i].data = &d->physics[i];
	}
	// A bone no update reaches (skin-required, skin off) keeps the game's untouched identity, which in this y-up
	// space is the y flip the getters undo.
	for (auto &b : bones) {
		b.d = -1;
	}
	children_.resize(bones.size());
	for (size_t i = 0; i < bones.size(); i++) {
		if (d->bones[i].parent >= 0) {
			children_[size_t(d->bones[i].parent)].push_back(int(i));
		}
	}
	setup_pose();
	rebuild_cache();
}

void Skeleton::setup_bones() {
	for (auto &b : bones) {
		b.setup();
	}
	for (auto &k : ik) {
		k.mix = k.data->mix;
		k.softness = k.data->softness;
		k.bend_positive = k.data->bend_positive;
		k.compress = k.data->compress;
		k.stretch = k.data->stretch;
	}
	for (auto &t : transforms) {
		const TransformData &d = *t.data;
		t.mix_rotate = d.mix_rotate;
		t.mix_x = d.mix_x;
		t.mix_y = d.mix_y;
		t.mix_scale_x = d.mix_scale_x;
		t.mix_scale_y = d.mix_scale_y;
		t.mix_shear_y = d.mix_shear_y;
	}
	for (auto &p : paths) {
		const PathData &d = *p.data;
		p.position = d.position;
		p.spacing = d.spacing;
		p.mix_rotate = d.mix_rotate;
		p.mix_x = d.mix_x;
		p.mix_y = d.mix_y;
	}
	for (auto &p : physics) {
		const PhysicsData &d = *p.data;
		p.inertia = d.inertia;
		p.strength = d.strength;
		p.damping = d.damping;
		p.mass_inverse = d.mass_inverse;
		p.wind = d.wind;
		p.gravity = d.gravity;
		p.mix = d.mix;
	}
}

void Skeleton::setup_slots() {
	draw_order.resize(slots.size());
	for (size_t i = 0; i < slots.size(); i++) {
		draw_order[i] = int(i);
		slots[i].setup(*this);
	}
}

void Skeleton::setup_pose() {
	setup_bones();
	setup_slots();
}

const Attachment *Skeleton::attachment(int slot, const std::string &key) const {
	if (key.empty()) {
		return nullptr;
	}
	if (skin) {
		if (const Attachment *a = skin->find(slot, key)) {
			return a;
		}
	}
	return data->default_skin ? data->default_skin->find(slot, key) : nullptr;
}

bool Skeleton::set_skin(const std::string &name) {
	const Skin *next = name.empty() ? nullptr : data->find_skin(name);
	if (!name.empty() && !next) {
		return false;
	}
	skin = next;
	for (auto &s : slots) {
		if (!s.data->attachment.empty()) {
			s.attachment = attachment(s.data->index, s.data->attachment);
			s.deform.clear();
		}
	}
	rebuild_cache();
	return true;
}

bool Skeleton::set_attachment(const std::string &slot_name, const std::string &key) {
	int s = data->find_slot(slot_name);
	if (s < 0) {
		return false;
	}
	const Attachment *a = key.empty() ? nullptr : attachment(s, key);
	if (!key.empty() && !a) {
		return false;
	}
	if (slots[s].attachment != a) {
		slots[s].deform.clear();
		slots[s].sequence_index = -1;
	}
	slots[s].attachment = a;
	slots[s].animated = false;
	return true;
}

// ---------------------------------------------------------------- world transforms and constraints
//
// How the game's Spine 4.2 runtime builds a pose, which this reproduces (render-check compares them number for number):
//  * Every frame the local values (the pose the animation wrote) are copied to the "applied" values, and the update
//    cache is walked: bones and constraints in one list. A constraint only changes the applied values and the world
//    matrices of its bones, never the pose, so nothing has to be saved and restored afterwards.
//  * The cache is built by dependency, not by data order: constraints are visited in `order` (0, 1, 2, ...), each one
//    first sorts in the bones it needs (target, constrained bones and their parents, path attachment bones), is added,
//    and then marks the children of the bones it moved as needing another update after it. Remaining bones follow in
//    index order.
// Written for this module from the behaviour of the official runtime (spine-runtimes 4.2, spine-cpp, read for its
// maths; licence allows reading); the code, names and structure here are our own.

namespace {

constexpr float RAD = 180.0f / 3.14159265358979323846f;
constexpr float PI_F = 3.14159265358979323846f;
constexpr float PI2_F = PI_F * 2;
constexpr float PATH_EPS = 0.00001f;

inline float sign_of(float v) { return v < 0 ? -1.0f : (v > 0 ? 1.0f : 0.0f); }
inline float wrap_pi(float r) {
	if (r > PI_F) {
		r -= PI2_F;
	} else if (r < -PI_F) {
		r += PI2_F;
	}
	return r;
}
inline float wrap_deg(float d) {
	if (d > 180) {
		d -= 360;
	} else if (d < -180) {
		d += 360;
	}
	return d;
}

// Point and tangent angle on a path curve at parameter p (a bezier from (x1,y1) through handles to (x2,y2)).
void curve_point(float p, float x1, float y1, float cx1, float cy1, float cx2, float cy2, float x2, float y2, float *out, bool tangent) {
	if (p < PATH_EPS || std::isnan(p)) {
		out[0] = x1;
		out[1] = y1;
		out[2] = std::atan2(cy1 - y1, cx1 - x1);
		return;
	}
	const float tt = p * p, ttt = tt * p, u = 1 - p, uu = u * u, uuu = uu * u;
	const float ut = u * p, ut3 = ut * 3, uut3 = u * ut3, utt3 = ut3 * p;
	const float x = x1 * uuu + cx1 * uut3 + cx2 * utt3 + x2 * ttt;
	const float y = y1 * uuu + cy1 * uut3 + cy2 * utt3 + y2 * ttt;
	out[0] = x;
	out[1] = y;
	if (tangent) {
		if (p < 0.001f) {
			out[2] = std::atan2(cy1 - y1, cx1 - x1);
		} else {
			out[2] = std::atan2(y - (y1 * uu + cy1 * ut * 2 + cy2 * tt), x - (x1 * uu + cx1 * ut * 2 + cx2 * tt));
		}
	}
}

// A point past either end of an open path continues straight along the end segment.
void extend_point(float dist, const float *seg, bool at_end, float *out) {
	float px, py, dx, dy;
	if (at_end) {
		px = seg[2];
		py = seg[3];
		dx = px - seg[0];
		dy = py - seg[1];
	} else {
		px = seg[0];
		py = seg[1];
		dx = seg[2] - px;
		dy = seg[3] - py;
	}
	const float r = std::atan2(dy, dx);
	out[0] = px + dist * std::cos(r);
	out[1] = py + dist * std::sin(r);
	out[2] = r;
}

} // namespace

void Skeleton::world_from(Bone &b, float x, float y, float rot, float scx, float scy, float shx, float shy) {
	b.ax = x;
	b.ay = y;
	b.arotation = rot;
	b.ascale_x = scx;
	b.ascale_y = scy;
	b.ashear_x = shx;
	b.ashear_y = shy;
	if (b.data->parent < 0) {
		const float rx = (rot + shx) * DEG, ry = (rot + 90 + shy) * DEG;
		b.a = std::cos(rx) * scx * scale_x;
		b.b = std::cos(ry) * scy * scale_x;
		b.c = std::sin(rx) * scx * scale_y;
		b.d = std::sin(ry) * scy * scale_y;
		b.world_x = x * scale_x + this->x;
		b.world_y = y * scale_y + this->y;
		return;
	}
	const Bone &par = bones[b.data->parent];
	float pa = par.a, pb = par.b, pc = par.c, pd = par.d;
	b.world_x = pa * x + pb * y + par.world_x;
	b.world_y = pc * x + pd * y + par.world_y;
	switch (b.inherit) {
		case Inherit::Normal: {
			const float rx = (rot + shx) * DEG, ry = (rot + 90 + shy) * DEG;
			const float la = std::cos(rx) * scx, lb = std::cos(ry) * scy;
			const float lc = std::sin(rx) * scx, ld = std::sin(ry) * scy;
			b.a = pa * la + pb * lc;
			b.b = pa * lb + pb * ld;
			b.c = pc * la + pd * lc;
			b.d = pc * lb + pd * ld;
			return; // the parent's matrix already carries the skeleton scale
		}
		case Inherit::OnlyTranslation: {
			const float rx = (rot + shx) * DEG, ry = (rot + 90 + shy) * DEG;
			b.a = std::cos(rx) * scx;
			b.b = std::cos(ry) * scy;
			b.c = std::sin(rx) * scx;
			b.d = std::sin(ry) * scy;
			break;
		}
		case Inherit::NoRotationOrReflection: {
			float s = pa * pa + pc * pc;
			float prx;
			if (s > 0.0001f) {
				s = std::fabs(pa * pd - pb * pc) / s;
				pa /= scale_x;
				pc /= scale_y;
				pb = pc * s;
				pd = pa * s;
				prx = std::atan2(pc, pa) * RAD;
			} else {
				pa = 0;
				pc = 0;
				prx = 90 - std::atan2(pd, pb) * RAD;
			}
			const float rx = (rot + shx - prx) * DEG, ry = (rot + shy - prx + 90) * DEG;
			const float la = std::cos(rx) * scx, lb = std::cos(ry) * scy;
			const float lc = std::sin(rx) * scx, ld = std::sin(ry) * scy;
			b.a = pa * la - pb * lc;
			b.b = pa * lb - pb * ld;
			b.c = pc * la + pd * lc;
			b.d = pc * lb + pd * ld;
			break;
		}
		case Inherit::NoScale:
		case Inherit::NoScaleOrReflection: {
			const float r = rot * DEG;
			const float cs = std::cos(r), sn = std::sin(r);
			float za = (pa * cs + pb * sn) / scale_x;
			float zc = (pc * cs + pd * sn) / scale_y;
			float s = std::sqrt(za * za + zc * zc);
			if (s > 0.00001f) {
				s = 1 / s;
			}
			za *= s;
			zc *= s;
			s = std::sqrt(za * za + zc * zc);
			if (b.inherit == Inherit::NoScale && ((pa * pd - pb * pc < 0) != ((scale_x < 0) != (scale_y < 0)))) {
				s = -s;
			}
			const float yaw = PI_F / 2 + std::atan2(zc, za);
			const float zb = std::cos(yaw) * s, zd = std::sin(yaw) * s;
			const float sxr = shx * DEG, syr = (90 + shy) * DEG;
			const float la = std::cos(sxr) * scx, lb = std::cos(syr) * scy;
			const float lc = std::sin(sxr) * scx, ld = std::sin(syr) * scy;
			b.a = za * la + zb * lc;
			b.b = za * lb + zb * ld;
			b.c = zc * la + zd * lc;
			b.d = zc * lb + zd * ld;
			break;
		}
	}
	b.a *= scale_x;
	b.b *= scale_x;
	b.c *= scale_y;
	b.d *= scale_y;
}

// Recomputes a bone's applied local values from its world matrix (after a constraint moved the world matrix).
// The game's skeleton is y-down (scale y -1), so its runtime does this on matrices with the y row negated, and a few
// of its formulas mix those with matrices that are not (a mirrored bone that is updated again, a no-scale bone
// whose parent turns it). To match it number for number the work is done on the negated copies here.
void Skeleton::update_applied(Bone &b) {
	const float sy = -scale_y; // the game's skeleton scale y
	const float wa = b.a, wb = b.b, wc = -b.c, wd = -b.d, wy = -b.world_y;
	if (b.data->parent < 0) {
		b.ax = b.world_x - x;
		b.ay = wy + y;
		b.arotation = std::atan2(wc, wa) * RAD;
		b.ascale_x = std::sqrt(wa * wa + wc * wc);
		b.ascale_y = std::sqrt(wb * wb + wd * wd);
		b.ashear_x = 0;
		b.ashear_y = std::atan2(wa * wb + wc * wd, wa * wd - wb * wc) * RAD;
		return;
	}
	const Bone &par = bones[b.data->parent];
	float pa = par.a, pb = par.b, pc = -par.c, pd = -par.d;
	float pid = 1 / (pa * pd - pb * pc);
	float ia = pd * pid, ib = pb * pid, ic = pc * pid, id = pa * pid;
	const float dx = b.world_x - par.world_x, dy = wy + par.world_y;
	b.ax = dx * ia - dy * ib;
	b.ay = dy * id - dx * ic;
	float ra, rb, rc, rd;
	if (b.inherit == Inherit::OnlyTranslation) {
		ra = wa;
		rb = wb;
		rc = wc;
		rd = wd;
	} else {
		switch (b.inherit) {
			case Inherit::NoRotationOrReflection: {
				const float s = std::fabs(pa * pd - pb * pc) / (pa * pa + pc * pc);
				const float sa = pa / scale_x, sc = pc / sy;
				pb = -sc * s * scale_x;
				pd = sa * s * sy;
				pid = 1 / (pa * pd - pb * pc);
				ia = pd * pid;
				ib = pb * pid;
				break;
			}
			case Inherit::NoScale:
			case Inherit::NoScaleOrReflection: {
				float r = b.rotation * DEG;
				const float cs = std::cos(r), sn = std::sin(r);
				pa = (pa * cs + pb * sn) / scale_x;
				pc = (pc * cs + pd * sn) / sy;
				float s = std::sqrt(pa * pa + pc * pc);
				if (s > 0.00001f) {
					s = 1 / s;
				}
				pa *= s;
				pc *= s;
				s = std::sqrt(pa * pa + pc * pc);
				if (b.inherit == Inherit::NoScale && ((pid < 0) != ((scale_x < 0) != (sy < 0)))) {
					s = -s;
				}
				r = PI_F / 2 + std::atan2(pc, pa);
				pb = std::cos(r) * s;
				pd = std::sin(r) * s;
				pid = 1 / (pa * pd - pb * pc);
				ia = pd * pid;
				ib = pb * pid;
				ic = pc * pid;
				id = pa * pid;
				break;
			}
			default:
				break;
		}
		ra = ia * wa - ib * wc;
		rb = ia * wb - ib * wd;
		rc = id * wc - ic * wa;
		rd = id * wd - ic * wb;
	}
	b.ashear_x = 0;
	b.ascale_x = std::sqrt(ra * ra + rc * rc);
	if (b.ascale_x > 0.0001f) {
		const float det = ra * rd - rb * rc;
		b.ascale_y = det / b.ascale_x;
		b.ashear_y = -std::atan2(ra * rb + rc * rd, det) * RAD;
		b.arotation = std::atan2(rc, ra) * RAD;
	} else {
		b.ascale_x = 0;
		b.ascale_y = std::sqrt(rb * rb + rd * rd);
		b.ashear_y = 0;
		b.arotation = 90 - std::atan2(rd, rb) * RAD;
	}
}

// ---- update cache

void Skeleton::sort_bone(int i) {
	if (sorted_[i]) {
		return;
	}
	const int parent = bones[i].data->parent;
	if (parent >= 0) {
		sort_bone(parent);
	}
	sorted_[i] = 1;
	cache_.push_back({ 0, i });
}

void Skeleton::sort_reset(int bone) {
	for (int c : children_[bone]) {
		if (!bones[c].active) {
			continue;
		}
		if (sorted_[c]) {
			sort_reset(c);
		}
		sorted_[c] = 0;
	}
}

bool Skeleton::skin_lists(int kind, int index) const {
	if (!skin) {
		return false;
	}
	const std::vector<int> &v = kind == IK ? skin->ik : kind == TRANSFORM ? skin->transforms : kind == PATH ? skin->paths : skin->physics;
	return std::find(v.begin(), v.end(), index) != v.end();
}

void Skeleton::sort_path_attachment(const Attachment *a, int slot_bone) {
	if (!a || a->type != AttachmentType::Path) {
		return;
	}
	if (a->bones.empty()) {
		sort_bone(slot_bone);
		return;
	}
	for (size_t i = 0; i < a->bones.size();) {
		const int n = a->bones[i++];
		for (int k = 0; k < n && i < a->bones.size(); k++) {
			sort_bone(a->bones[i++]);
		}
	}
}

void Skeleton::rebuild_cache() {
	cache_.clear();
	sorted_.assign(bones.size(), 0);
	for (size_t i = 0; i < bones.size(); i++) {
		sorted_[i] = bones[i].data->skin_required ? 1 : 0;
		bones[i].active = !sorted_[i];
	}
	if (skin) {
		for (int bi : skin->bones) {
			for (int b = bi; b >= 0; b = bones[b].data->parent) {
				sorted_[b] = 0;
				bones[b].active = true;
			}
		}
	}
	const int n_ik = int(ik.size()), n_tr = int(transforms.size()), n_pa = int(paths.size()), n_ph = int(physics.size());
	const int total = n_ik + n_tr + n_pa + n_ph;
	for (int order = 0; order < total; order++) {
		bool done = false;
		for (int i = 0; i < n_ik && !done; i++) {
			if (data->ik[i].order == order) {
				IkConstraint &k = ik[i];
				const IkData &d = *k.data;
				k.active = bones[d.target].active && (!d.skin_required || skin_lists(IK, i));
				done = true;
				if (!k.active) {
					break;
				}
				sort_bone(d.target);
				const int first = d.bones[0];
				sort_bone(first);
				if (d.bones.size() == 1) {
					cache_.push_back({ 1 + IK, i });
					sort_reset(first);
				} else {
					const int last = d.bones.back();
					sort_bone(last);
					cache_.push_back({ 1 + IK, i });
					sort_reset(first);
					sorted_[last] = 1;
				}
			}
		}
		for (int i = 0; i < n_tr && !done; i++) {
			if (data->transforms[i].order == order) {
				TransformConstraint &k = transforms[i];
				const TransformData &d = *k.data;
				k.active = bones[d.target].active && (!d.skin_required || skin_lists(TRANSFORM, i));
				done = true;
				if (!k.active) {
					break;
				}
				sort_bone(d.target);
				for (int b : d.bones) {
					if (d.local) {
						if (bones[b].data->parent >= 0) {
							sort_bone(bones[b].data->parent);
						}
					}
					sort_bone(b);
				}
				cache_.push_back({ 1 + TRANSFORM, i });
				for (int b : d.bones) {
					sort_reset(b);
				}
				for (int b : d.bones) {
					sorted_[b] = 1;
				}
			}
		}
		for (int i = 0; i < n_pa && !done; i++) {
			if (data->paths[i].order == order) {
				PathConstraint &k = paths[i];
				const PathData &d = *k.data;
				const int slot_bone = data->slots[d.target].bone;
				k.active = bones[slot_bone].active && (!d.skin_required || skin_lists(PATH, i));
				done = true;
				if (!k.active) {
					break;
				}
				if (skin) {
					for (auto &kv : skin->slots[d.target]) {
						sort_path_attachment(kv.second.get(), slot_bone);
					}
				}
				if (data->default_skin && data->default_skin != skin) {
					for (auto &kv : data->default_skin->slots[d.target]) {
						sort_path_attachment(kv.second.get(), slot_bone);
					}
				}
				for (auto &s : data->skins) {
					for (auto &kv : s->slots[d.target]) {
						sort_path_attachment(kv.second.get(), slot_bone);
					}
				}
				sort_path_attachment(slots[d.target].attachment, slot_bone);
				for (int b : d.bones) {
					sort_bone(b);
				}
				cache_.push_back({ 1 + PATH, i });
				for (int b : d.bones) {
					sort_reset(b);
				}
				for (int b : d.bones) {
					sorted_[b] = 1;
				}
			}
		}
		for (int i = 0; i < n_ph && !done; i++) {
			if (data->physics[i].order == order) {
				PhysicsConstraint &k = physics[i];
				const int b = k.data->bone;
				k.active = bones[b].active && (!k.data->skin_required || skin_lists(PHYSICS, i));
				done = true;
				if (!k.active) {
					break;
				}
				sort_bone(b);
				cache_.push_back({ 1 + PHYSICS, i });
				sort_reset(b);
				sorted_[b] = 1;
			}
		}
	}
	for (size_t i = 0; i < bones.size(); i++) {
		sort_bone(int(i));
	}
}

void Skeleton::update_world_transform() {
	for (auto &b : bones) {
		b.ax = b.x;
		b.ay = b.y;
		b.arotation = b.rotation;
		b.ascale_x = b.scale_x;
		b.ascale_y = b.scale_y;
		b.ashear_x = b.shear_x;
		b.ashear_y = b.shear_y;
	}
	for (const UpdateItem &u : cache_) {
		switch (u.kind) {
			case 0: {
				Bone &b = bones[u.index];
				world_from(b, b.ax, b.ay, b.arotation, b.ascale_x, b.ascale_y, b.ashear_x, b.ashear_y);
				break;
			}
			case 1 + IK:
				apply_ik(ik[u.index]);
				break;
			case 1 + TRANSFORM:
				apply_transform(transforms[u.index]);
				break;
			case 1 + PATH:
				apply_path(paths[u.index]);
				break;
			default:
				apply_physics(physics[u.index]);
				break;
		}
	}
}

// ---- inverse kinematics

// One bone turned toward a world point (and optionally stretched or squashed to reach it).
void Skeleton::ik_one(Bone &bone, float tx_world, float ty_world, bool compress, bool stretch, bool uniform, float alpha) {
	if (bone.data->parent < 0) {
		return;
	}
	const Bone &par = bones[bone.data->parent];
	float pa = par.a, pb = par.b, pc = par.c, pd = par.d;
	float turn = -bone.ashear_x - bone.arotation;
	float tx = 0, ty = 0;
	switch (bone.inherit) {
		case Inherit::OnlyTranslation:
			tx = (tx_world - bone.world_x) * sign_of(scale_x);
			ty = (ty_world - bone.world_y) * sign_of(scale_y);
			break;
		case Inherit::NoRotationOrReflection: {
			const float s = std::fabs(pa * pd - pb * pc) / std::max(0.0001f, pa * pa + pc * pc);
			const float sa = pa / scale_x, sc = pc / scale_y;
			pb = -sc * s * scale_x;
			pd = sa * s * scale_y;
			turn += std::atan2(sc, sa) * RAD;
		}
			[[fallthrough]];
		default: {
			const float x = tx_world - par.world_x, y = ty_world - par.world_y;
			const float det = pa * pd - pb * pc;
			if (std::fabs(det) <= 0.0001f) {
				tx = 0;
				ty = 0;
			} else {
				tx = (x * pd - y * pb) / det - bone.ax;
				ty = (y * pa - x * pc) / det - bone.ay;
			}
		}
	}
	turn += std::atan2(ty, tx) * RAD;
	if (bone.ascale_x < 0) {
		turn += 180;
	}
	turn = wrap_deg(turn);
	float sx = bone.ascale_x, sy = bone.ascale_y;
	if (compress || stretch) {
		if (bone.inherit == Inherit::NoScale || bone.inherit == Inherit::NoScaleOrReflection) {
			tx = tx_world - bone.world_x;
			ty = ty_world - bone.world_y;
		}
		const float len = bone.data->length * sx;
		if (len > 0.0001f) {
			const float dd = tx * tx + ty * ty;
			if ((compress && dd < len * len) || (stretch && dd > len * len)) {
				const float s = (std::sqrt(dd) / len - 1) * alpha + 1;
				sx *= s;
				if (uniform) {
					sy *= s;
				}
			}
		}
	}
	world_from(bone, bone.ax, bone.ay, bone.arotation + turn * alpha, sx, sy, bone.ashear_x, bone.ashear_y);
}

// Two bones: the parent and child are posed so the child's tip reaches the target (law of cosines, or the
// ellipse case when the parent's scale is non-uniform), with softness easing the final stretch.
void Skeleton::ik_two(Bone &parent, Bone &child, float target_x, float target_y, int bend, bool stretch, bool uniform, float softness, float alpha) {
	if (parent.inherit != Inherit::Normal || child.inherit != Inherit::Normal || parent.data->parent < 0) {
		return;
	}
	const Bone &gp = bones[parent.data->parent];
	const float px = parent.ax, py = parent.ay;
	float psx = parent.ascale_x, psy = parent.ascale_y;
	float sx = psx, sy = psy, csx = child.ascale_x;
	int o1, o2, s2;
	if (psx < 0) {
		psx = -psx;
		o1 = 180;
		s2 = -1;
	} else {
		o1 = 0;
		s2 = 1;
	}
	if (psy < 0) {
		psy = -psy;
		s2 = -s2;
	}
	if (csx < 0) {
		csx = -csx;
		o2 = 180;
	} else {
		o2 = 0;
	}
	const float diff = psx - psy;
	const float cx = child.ax;
	float cy, cwx, cwy;
	const bool uniform_parent = std::fabs(diff) <= 0.0001f;
	if (!uniform_parent || stretch) {
		cy = 0;
		cwx = parent.a * cx + parent.world_x;
		cwy = parent.c * cx + parent.world_y;
	} else {
		cy = child.ay;
		cwx = parent.a * cx + parent.b * cy + parent.world_x;
		cwy = parent.c * cx + parent.d * cy + parent.world_y;
	}
	const float ga = gp.a, gb = gp.b, gc = gp.c, gd = gp.d;
	float inv = ga * gd - gb * gc;
	inv = std::fabs(inv) <= 0.0001f ? 0 : 1 / inv;
	float x = cwx - gp.world_x, y = cwy - gp.world_y;
	const float dx = (x * gd - y * gb) * inv - px, dy = (y * ga - x * gc) * inv - py;
	const float l1 = std::sqrt(dx * dx + dy * dy);
	float l2 = child.data->length * csx;
	if (l1 < 0.0001f) {
		ik_one(parent, target_x, target_y, false, stretch, false, alpha);
		world_from(child, cx, cy, 0, child.ascale_x, child.ascale_y, child.ashear_x, child.ashear_y);
		return;
	}
	x = target_x - gp.world_x;
	y = target_y - gp.world_y;
	float tx = (x * gd - y * gb) * inv - px, ty = (y * ga - x * gc) * inv - py;
	float dd = tx * tx + ty * ty;
	if (softness != 0) {
		softness *= psx * (csx + 1) * 0.5f;
		const float td = std::sqrt(dd);
		const float sd = td - l1 - l2 * psx + softness;
		if (sd > 0) {
			float p = std::min(1.0f, sd / (softness * 2)) - 1;
			p = (sd - softness * (1 - p * p)) / td;
			tx -= p * tx;
			ty -= p * ty;
			dd = tx * tx + ty * ty;
		}
	}
	float a1, a2;
	bool solved = false;
	if (uniform_parent) {
		l2 *= psx;
		float cosine = (dd - l1 * l1 - l2 * l2) / (2 * l1 * l2);
		if (cosine < -1) {
			cosine = -1;
			a2 = PI_F * bend;
		} else if (cosine > 1) {
			cosine = 1;
			a2 = 0;
			if (stretch) {
				const float s = (std::sqrt(dd) / (l1 + l2) - 1) * alpha + 1;
				sx *= s;
				if (uniform) {
					sy *= s;
				}
			}
		} else {
			a2 = std::acos(cosine) * bend;
		}
		const float ra = l1 + l2 * cosine, rb = l2 * std::sin(a2);
		a1 = std::atan2(ty * ra - tx * rb, tx * ra + ty * rb);
		solved = true;
	} else {
		// Non-uniform parent scale: the child's tip circle becomes an ellipse.
		const float ea = psx * l2, eb = psy * l2;
		const float aa = ea * ea, bb = eb * eb, ll = l1 * l1, ta = std::atan2(ty, tx);
		float c0 = bb * ll + aa * dd - aa * bb, c1 = -2 * bb * l1, c2 = bb - aa;
		float disc = c1 * c1 - 4 * c2 * c0;
		a1 = 0;
		a2 = 0;
		if (disc >= 0) {
			float q = std::sqrt(disc);
			if (c1 < 0) {
				q = -q;
			}
			q = -(c1 + q) * 0.5f;
			const float r0 = q / c2, r1 = c0 / q;
			const float r = std::fabs(r0) < std::fabs(r1) ? r0 : r1;
			if (dd - r * r >= 0) {
				const float yy = std::sqrt(dd - r * r) * bend;
				a1 = ta - std::atan2(yy, r);
				a2 = std::atan2(yy / psy, (r - l1) / psx);
				solved = true;
			}
		}
		if (!solved) {
			float min_angle = PI_F, min_x = l1 - ea, min_dist = min_x * min_x, min_y = 0;
			float max_angle = 0, max_x = l1 + ea, max_dist = max_x * max_x, max_y = 0;
			c0 = -ea * l1 / (aa - bb);
			if (c0 >= -1 && c0 <= 1) {
				c0 = std::acos(c0);
				const float ex = ea * std::cos(c0) + l1, ey = eb * std::sin(c0);
				const float dist = ex * ex + ey * ey;
				if (dist < min_dist) {
					min_angle = c0;
					min_dist = dist;
					min_x = ex;
					min_y = ey;
				}
				if (dist > max_dist) {
					max_angle = c0;
					max_dist = dist;
					max_x = ex;
					max_y = ey;
				}
			}
			if (dd <= (min_dist + max_dist) * 0.5f) {
				a1 = ta - std::atan2(min_y * bend, min_x);
				a2 = min_angle * bend;
			} else {
				a1 = ta - std::atan2(max_y * bend, max_x);
				a2 = max_angle * bend;
			}
		}
	}
	const float os = std::atan2(cy, cx) * s2;
	a1 = wrap_deg((a1 - os) * RAD + o1 - parent.arotation);
	world_from(parent, px, py, parent.arotation + a1 * alpha, sx, sy, 0, 0);
	a2 = wrap_deg(((a2 + os) * RAD - child.ashear_x) * s2 + o2 - child.arotation);
	world_from(child, cx, cy, child.arotation + a2 * alpha, child.ascale_x, child.ascale_y, child.ashear_x, child.ashear_y);
}

void Skeleton::apply_ik(IkConstraint &k) {
	if (k.mix == 0) {
		return;
	}
	const IkData &d = *k.data;
	const Bone &target = bones[d.target];
	if (d.bones.size() == 1) {
		ik_one(bones[d.bones[0]], target.world_x, target.world_y, k.compress, k.stretch, d.uniform, k.mix);
	} else if (d.bones.size() == 2) {
		ik_two(bones[d.bones[0]], bones[d.bones[1]], target.world_x, target.world_y, k.bend_positive ? 1 : -1, k.stretch, d.uniform, k.softness, k.mix);
	}
}

// ---- transform constraints

void Skeleton::apply_transform(TransformConstraint &t) {
	if (t.mix_rotate == 0 && t.mix_x == 0 && t.mix_y == 0 && t.mix_scale_x == 0 && t.mix_scale_y == 0 && t.mix_shear_y == 0) {
		return;
	}
	const TransformData &d = *t.data;
	Bone &target = bones[d.target];
	const float mr = t.mix_rotate, mx = t.mix_x, my = t.mix_y, msx = t.mix_scale_x, msy = t.mix_scale_y, mshy = t.mix_shear_y;
	if (d.local) {
		for (int bi : d.bones) {
			Bone &b = bones[bi];
			if (d.relative) {
				world_from(b, b.ax + (target.ax + d.offset_x) * mx, b.ay + (target.ay + d.offset_y) * my,
						b.arotation + (target.arotation + d.offset_rotation) * mr,
						b.ascale_x * (((target.ascale_x - 1 + d.offset_scale_x) * msx) + 1),
						b.ascale_y * (((target.ascale_y - 1 + d.offset_scale_y) * msy) + 1), b.ashear_x,
						b.ashear_y + (target.ashear_y + d.offset_shear_y) * mshy);
				continue;
			}
			float rotation = b.arotation;
			if (mr != 0) {
				float r = target.arotation - rotation + d.offset_rotation;
				r -= std::ceil(r / 360 - 0.5f) * 360;
				rotation += r * mr;
			}
			float x = b.ax, y = b.ay;
			x += (target.ax - x + d.offset_x) * mx;
			y += (target.ay - y + d.offset_y) * my;
			float scx = b.ascale_x, scy = b.ascale_y;
			if (msx != 0 && scx != 0) {
				scx = (scx + (target.ascale_x - scx + d.offset_scale_x) * msx) / scx;
			}
			if (msy != 0 && scy != 0) {
				scy = (scy + (target.ascale_y - scy + d.offset_scale_y) * msy) / scy;
			}
			if (mshy != 0) {
				// The game's runtime writes this into the pose (so it shows next frame), not into the value
				// used for this frame's matrix; kept as is, the stock look is the reference.
				float r = target.ashear_y - b.ashear_y + d.offset_shear_y;
				r -= std::ceil(r / 360 - 0.5f) * 360;
				b.shear_y += r * mshy;
			}
			world_from(b, x, y, rotation, scx, scy, b.ashear_x, b.ashear_y);
		}
		return;
	}
	const float ta = target.a, tb = target.b, tc = target.c, td = target.d;
	const float reflect = ta * td - tb * tc > 0 ? DEG : -DEG;
	const float off_rot = d.offset_rotation * reflect, off_shear = d.offset_shear_y * reflect;
	const bool translate = mx != 0 || my != 0;
	for (int bi : d.bones) {
		Bone &b = bones[bi];
		if (mr != 0) {
			const float a = b.a, bb = b.b, c = b.c, dd = b.d;
			float r = d.relative ? std::atan2(tc, ta) + off_rot : std::atan2(tc, ta) - std::atan2(c, a) + off_rot;
			r = wrap_pi(r) * mr;
			const float cs = std::cos(r), sn = std::sin(r);
			b.a = cs * a - sn * c;
			b.b = cs * bb - sn * dd;
			b.c = sn * a + cs * c;
			b.d = sn * bb + cs * dd;
		}
		if (translate) {
			float tx, ty;
			target.local_to_world(d.offset_x, d.offset_y, tx, ty);
			if (d.relative) {
				b.world_x += tx * mx;
				b.world_y += ty * my;
			} else {
				b.world_x += (tx - b.world_x) * mx;
				b.world_y += (ty - b.world_y) * my;
			}
		}
		if (msx != 0) {
			float s;
			if (d.relative) {
				s = (std::sqrt(ta * ta + tc * tc) - 1 + d.offset_scale_x) * msx + 1;
			} else {
				s = std::sqrt(b.a * b.a + b.c * b.c);
				if (s != 0) {
					s = (s + (std::sqrt(ta * ta + tc * tc) - s + d.offset_scale_x) * msx) / s;
				}
			}
			b.a *= s;
			b.c *= s;
		}
		if (msy != 0) {
			float s;
			if (d.relative) {
				s = (std::sqrt(tb * tb + td * td) - 1 + d.offset_scale_y) * msy + 1;
			} else {
				s = std::sqrt(b.b * b.b + b.d * b.d);
				if (s != 0) {
					s = (s + (std::sqrt(tb * tb + td * td) - s + d.offset_scale_y) * msy) / s;
				}
			}
			b.b *= s;
			b.d *= s;
		}
		if (mshy > 0) {
			const float bb = b.b, dd = b.d;
			if (d.relative) {
				float r = wrap_pi(std::atan2(td, tb) - std::atan2(tc, ta));
				r = std::atan2(dd, bb) + (r - PI_F / 2 + off_shear) * mshy;
				const float s = std::sqrt(bb * bb + dd * dd);
				b.b = std::cos(r) * s;
				b.d = std::sin(r) * s;
			} else {
				const float by = std::atan2(dd, bb);
				float r = std::atan2(td, tb) - std::atan2(tc, ta) - (by - std::atan2(b.c, b.a));
				r = wrap_pi(r);
				r = by + (r + off_shear) * mshy;
				const float s = std::sqrt(bb * bb + dd * dd);
				b.b = std::cos(r) * s;
				b.d = std::sin(r) * s;
			}
		}
		update_applied(b);
	}
}

// ---- path constraints

// Fills path_out_ with (x, y, tangent angle) for each of spaces_ along the path, in world space.
void Skeleton::path_positions(const Attachment &path, const PathData &d, const PathConstraint &pc, int spaces_count, bool tangents) {
	const std::vector<float> &full = path_full_;
	const int full_len = int(full.size());
	path_out_.assign(size_t(spaces_count) * 3 + 2, 0.0f);
	float *out = path_out_.data();
	const bool closed = path.closed;
	int verts = full_len;
	int curve_count = verts / 6;
	float position = pc.position;
	float multiplier;
	auto get_multiplier = [&](float path_length) {
		switch (d.spacing_mode) {
			case 2: return path_length;
			case 3: return path_length / float(spaces_count);
			default: return 1.0f;
		}
	};
	constexpr int NONE = -1, BEFORE = -2, AFTER = -3;
	int prev_curve = NONE;
	std::vector<float> &world = path_world_;
	if (!path.constant_speed) {
		const std::vector<float> &lengths = path.lengths;
		curve_count -= closed ? 1 : 2;
		if (curve_count < 0 || size_t(curve_count) >= lengths.size()) {
			return;
		}
		const float path_length = lengths[curve_count];
		if (d.position_mode == 1) {
			position *= path_length;
		}
		multiplier = get_multiplier(path_length);
		world.assign(8, 0.0f);
		auto copy_world = [&](int start, int count, int dst) {
			for (int k = 0; k < count && start + k < full_len; k++) {
				world[size_t(dst + k)] = full[size_t(start + k)];
			}
		};
		int curve = 0;
		for (int i = 0, o = 0; i < spaces_count; i++, o += 3) {
			const float space = spaces_[i] * multiplier;
			position += space;
			float p = position;
			if (closed) {
				p = std::fmod(p, path_length);
				if (p < 0) {
					p += path_length;
				}
				curve = 0;
			} else if (p < 0) {
				if (prev_curve != BEFORE) {
					prev_curve = BEFORE;
					copy_world(2, 4, 0);
				}
				extend_point(p, world.data(), false, out + o);
				continue;
			} else if (p > path_length) {
				if (prev_curve != AFTER) {
					prev_curve = AFTER;
					copy_world(verts - 6, 4, 0);
				}
				extend_point(p - path_length, world.data(), true, out + o);
				continue;
			}
			// The stored lengths run one past the curve count (the last one is the whole path).
			while (curve < curve_count && p > lengths[curve]) {
				curve++;
			}
			if (curve == 0) {
				p /= lengths[0];
			} else {
				const float prev = lengths[curve - 1];
				p = (p - prev) / (lengths[curve] - prev);
			}
			if (curve != prev_curve) {
				prev_curve = curve;
				if (closed && curve == curve_count) {
					copy_world(verts - 4, 4, 0);
					copy_world(0, 4, 4);
				} else {
					copy_world(curve * 6 + 2, 8, 0);
				}
			}
			curve_point(p, world[0], world[1], world[2], world[3], world[4], world[5], world[6], world[7], out + o, tangents || (i > 0 && space < PATH_EPS));
		}
		return;
	}
	// Constant speed: world vertices without the end handles, then the length of each curve from 10 samples.
	if (closed) {
		verts += 2;
		world.assign(size_t(verts), 0.0f);
		for (int k = 0; k < verts - 4; k++) {
			world[size_t(k)] = full[size_t(k + 2)];
		}
		world[size_t(verts - 4)] = full[0];
		world[size_t(verts - 3)] = full[1];
		world[size_t(verts - 2)] = world[0];
		world[size_t(verts - 1)] = world[1];
	} else {
		curve_count--;
		verts -= 4;
		world.assign(size_t(verts), 0.0f);
		for (int k = 0; k < verts; k++) {
			world[size_t(k)] = full[size_t(k + 2)];
		}
	}
	if (curve_count < 1 || verts < 2) {
		return;
	}
	path_curves_.assign(size_t(curve_count), 0.0f);
	float path_length = 0;
	float x1 = world[0], y1 = world[1], cx1 = 0, cy1 = 0, cx2 = 0, cy2 = 0, x2 = 0, y2 = 0;
	for (int i = 0, w = 2; i < curve_count; i++, w += 6) {
		cx1 = world[size_t(w)];
		cy1 = world[size_t(w + 1)];
		cx2 = world[size_t(w + 2)];
		cy2 = world[size_t(w + 3)];
		x2 = world[size_t(w + 4)];
		y2 = world[size_t(w + 5)];
		const float tmpx = (x1 - cx1 * 2 + cx2) * 0.1875f, tmpy = (y1 - cy1 * 2 + cy2) * 0.1875f;
		const float dddfx = ((cx1 - cx2) * 3 - x1 + x2) * 0.09375f, dddfy = ((cy1 - cy2) * 3 - y1 + y2) * 0.09375f;
		float ddfx = tmpx * 2 + dddfx, ddfy = tmpy * 2 + dddfy;
		float dfx = (cx1 - x1) * 0.75f + tmpx + dddfx * 0.16666667f, dfy = (cy1 - y1) * 0.75f + tmpy + dddfy * 0.16666667f;
		path_length += std::sqrt(dfx * dfx + dfy * dfy);
		dfx += ddfx;
		dfy += ddfy;
		ddfx += dddfx;
		ddfy += dddfy;
		path_length += std::sqrt(dfx * dfx + dfy * dfy);
		dfx += ddfx;
		dfy += ddfy;
		path_length += std::sqrt(dfx * dfx + dfy * dfy);
		dfx += ddfx + dddfx;
		dfy += ddfy + dddfy;
		path_length += std::sqrt(dfx * dfx + dfy * dfy);
		path_curves_[size_t(i)] = path_length;
		x1 = x2;
		y1 = y2;
	}
	if (d.position_mode == 1) {
		position *= path_length;
	}
	multiplier = get_multiplier(path_length);
	float segs[10] = {};
	float curve_length = 0;
	int curve = 0, segment = 0;
	for (int i = 0, o = 0; i < spaces_count; i++, o += 3) {
		const float space = spaces_[i] * multiplier;
		position += space;
		float p = position;
		if (closed) {
			p = std::fmod(p, path_length);
			if (p < 0) {
				p += path_length;
			}
			curve = 0;
		} else if (p < 0) {
			extend_point(p, world.data(), false, out + o);
			continue;
		} else if (p > path_length) {
			extend_point(p - path_length, world.data() + (verts - 4), true, out + o);
			continue;
		}
		while (curve < curve_count - 1 && p > path_curves_[size_t(curve)]) {
			curve++;
		}
		if (curve == 0) {
			p /= path_curves_[0];
		} else {
			const float prev = path_curves_[size_t(curve - 1)];
			p = (p - prev) / (path_curves_[size_t(curve)] - prev);
		}
		if (curve != prev_curve) {
			prev_curve = curve;
			const size_t ii = size_t(curve) * 6;
			x1 = world[ii];
			y1 = world[ii + 1];
			cx1 = world[ii + 2];
			cy1 = world[ii + 3];
			cx2 = world[ii + 4];
			cy2 = world[ii + 5];
			x2 = world[ii + 6];
			y2 = world[ii + 7];
			const float tmpx = (x1 - cx1 * 2 + cx2) * 0.03f, tmpy = (y1 - cy1 * 2 + cy2) * 0.03f;
			const float dddfx = ((cx1 - cx2) * 3 - x1 + x2) * 0.006f, dddfy = ((cy1 - cy2) * 3 - y1 + y2) * 0.006f;
			float ddfx = tmpx * 2 + dddfx, ddfy = tmpy * 2 + dddfy;
			float dfx = (cx1 - x1) * 0.3f + tmpx + dddfx * 0.16666667f, dfy = (cy1 - y1) * 0.3f + tmpy + dddfy * 0.16666667f;
			curve_length = std::sqrt(dfx * dfx + dfy * dfy);
			segs[0] = curve_length;
			for (int k = 1; k < 8; k++) {
				dfx += ddfx;
				dfy += ddfy;
				ddfx += dddfx;
				ddfy += dddfy;
				curve_length += std::sqrt(dfx * dfx + dfy * dfy);
				segs[k] = curve_length;
			}
			dfx += ddfx;
			dfy += ddfy;
			curve_length += std::sqrt(dfx * dfx + dfy * dfy);
			segs[8] = curve_length;
			dfx += ddfx + dddfx;
			dfy += ddfy + dddfy;
			curve_length += std::sqrt(dfx * dfx + dfy * dfy);
			segs[9] = curve_length;
			segment = 0;
		}
		p *= curve_length;
		while (segment < 9 && p > segs[segment]) {
			segment++;
		}
		if (segment == 0) {
			p /= segs[0];
		} else {
			const float prev = segs[segment - 1];
			p = float(segment) + (p - prev) / (segs[segment] - prev);
		}
		curve_point(p * 0.1f, x1, y1, cx1, cy1, cx2, cy2, x2, y2, out + o, tangents || (i > 0 && space < PATH_EPS));
	}
}

void Skeleton::apply_path(PathConstraint &pc) {
	const PathData &d = *pc.data;
	const Attachment *att = slots[d.target].attachment;
	if (!att || att->type != AttachmentType::Path) {
		return;
	}
	const float mix_r = pc.mix_rotate, mix_x = pc.mix_x, mix_y = pc.mix_y;
	if (mix_r == 0 && mix_x == 0 && mix_y == 0) {
		return;
	}
	const bool tangents = d.rotate_mode == 0, scale = d.rotate_mode == 2;
	const size_t nb = d.bones.size();
	const size_t ns = tangents ? nb : nb + 1;
	spaces_.assign(ns, 0.0f);
	if (scale) {
		lengths_.assign(nb, 0.0f);
	}
	const float spacing = pc.spacing;
	switch (d.spacing_mode) {
		case 2: { // percent
			if (scale) {
				for (size_t i = 0; i + 1 < ns; i++) {
					const Bone &b = bones[d.bones[i]];
					const float setup = b.data->length;
					const float x = setup * b.a, y = setup * b.c;
					lengths_[i] = std::sqrt(x * x + y * y);
				}
			}
			for (size_t i = 1; i < ns; i++) {
				spaces_[i] = spacing;
			}
			break;
		}
		case 3: { // proportional
			float sum = 0;
			for (size_t i = 0; i + 1 < ns;) {
				const Bone &b = bones[d.bones[i]];
				const float setup = b.data->length;
				if (setup < PATH_EPS) {
					if (scale) {
						lengths_[i] = 0;
					}
					spaces_[++i] = spacing;
				} else {
					const float x = setup * b.a, y = setup * b.c;
					const float len = std::sqrt(x * x + y * y);
					if (scale) {
						lengths_[i] = len;
					}
					spaces_[++i] = len;
					sum += len;
				}
			}
			if (sum > 0) {
				sum = float(ns) / sum * spacing;
				for (size_t i = 1; i < ns; i++) {
					spaces_[i] *= sum;
				}
			}
			break;
		}
		default: { // length (0) and fixed (1)
			const bool by_length = d.spacing_mode == 0;
			for (size_t i = 0; i + 1 < ns;) {
				const Bone &b = bones[d.bones[i]];
				const float setup = b.data->length;
				if (setup < PATH_EPS) {
					if (scale) {
						lengths_[i] = 0;
					}
					spaces_[++i] = spacing;
				} else {
					const float x = setup * b.a, y = setup * b.c;
					const float len = std::sqrt(x * x + y * y);
					if (scale) {
						lengths_[i] = len;
					}
					spaces_[++i] = (by_length ? setup + spacing : spacing) * len / setup;
				}
			}
		}
	}
	world_vertices(d.target, path_full_);
	if (path_full_.size() < 8) {
		return;
	}
	path_positions(*att, d, pc, int(ns), tangents);
	const std::vector<float> &pos = path_out_;
	float bx = pos[0], by = pos[1];
	float offset_rot = d.offset_rotation;
	bool tip;
	if (offset_rot == 0) {
		tip = d.rotate_mode == 1;
	} else {
		tip = false;
		const Bone &sb = bones[slots[d.target].data->bone];
		offset_rot *= (sb.a * sb.d - sb.b * sb.c > 0) ? DEG : -DEG;
	}
	for (size_t i = 0, p = 3; i < nb; i++, p += 3) {
		Bone &b = bones[d.bones[i]];
		b.world_x += (bx - b.world_x) * mix_x;
		b.world_y += (by - b.world_y) * mix_y;
		const float x = pos[p], y = pos[p + 1];
		const float dx = x - bx, dy = y - by;
		if (scale) {
			const float len = lengths_[i];
			if (len >= PATH_EPS) {
				const float s = (std::sqrt(dx * dx + dy * dy) / len - 1) * mix_r + 1;
				b.a *= s;
				b.c *= s;
			}
		}
		bx = x;
		by = y;
		if (mix_r > 0) {
			const float a = b.a, bb = b.b, c = b.c, dd = b.d;
			float r;
			if (tangents) {
				r = pos[p - 1];
			} else if (spaces_[i + 1] < PATH_EPS) {
				r = pos[p + 2];
			} else {
				r = std::atan2(dy, dx);
			}
			r -= std::atan2(c, a);
			if (tip) {
				const float cs = std::cos(r), sn = std::sin(r);
				const float len = b.data->length;
				bx += (len * (cs * a - sn * c) - dx) * mix_r;
				by += (len * (sn * a + cs * c) - dy) * mix_r;
			} else {
				r += offset_rot;
			}
			r = wrap_pi(r) * mix_r;
			const float cs = std::cos(r), sn = std::sin(r);
			b.a = cs * a - sn * c;
			b.b = cs * bb - sn * dd;
			b.c = sn * a + cs * c;
			b.d = sn * bb + cs * dd;
		}
		update_applied(b);
	}
}

// ---- physics constraints

void PhysicsConstraint::reset(float skeleton_time) {
	remaining = 0;
	last_time = skeleton_time;
	reset_pending = true;
	x_offset = x_velocity = y_offset = y_velocity = 0;
	rotate_offset = rotate_velocity = scale_offset = scale_velocity = 0;
}

void Skeleton::reset_physics() {
	for (auto &p : physics) {
		p.reset(time);
	}
}

void Skeleton::physics_translate(float dx, float dy) {
	for (auto &p : physics) {
		p.ux -= dx;
		p.uy -= dy;
		p.cx -= dx;
		p.cy -= dy;
	}
}

void Skeleton::apply_physics(PhysicsConstraint &pc) {
	const float mix = pc.mix;
	if (mix == 0) {
		return;
	}
	const PhysicsData &d = *pc.data;
	const bool use_x = d.x > 0, use_y = d.y > 0;
	const bool rot_or_shear = d.rotate > 0 || d.shear_x > 0;
	const bool use_scale = d.scale_x > 0;
	Bone &b = bones[d.bone];
	const float len = b.data->length;
	const int pass = physics_pass;
	if (pass == 0) {
		return;
	}
	if (pass == 1 || pass == 2) {
		if (pass == 1) {
			pc.reset(time);
		}
		const float delta = std::max(time - pc.last_time, 0.0f);
		pc.remaining += delta;
		pc.last_time = time;
		const float bx = b.world_x, by = b.world_y;
		if (pc.reset_pending) {
			pc.reset_pending = false;
			pc.ux = bx;
			pc.uy = by;
		} else {
			float a = pc.remaining;
			const float inertia = pc.inertia, step = 1.0f / d.fps, ref = data->reference_scale;
			float qx = d.limit * delta, qy = qx * std::fabs(scale_x);
			qx *= std::fabs(scale_y);
			if (use_x || use_y) {
				if (use_x) {
					const float u = (pc.ux - bx) * inertia;
					pc.x_offset += u > qx ? qx : (u < -qx ? -qx : u);
					pc.ux = bx;
				}
				if (use_y) {
					const float u = (pc.uy - by) * inertia;
					pc.y_offset += u > qy ? qy : (u < -qy ? -qy : u);
					pc.uy = by;
				}
				if (a >= step) {
					const float damp = std::pow(pc.damping, 60 * step);
					const float m = pc.mass_inverse * step, e = pc.strength, w = pc.wind * ref * scale_x, g = pc.gravity * ref * scale_y;
					do {
						if (use_x) {
							pc.x_velocity += (w - pc.x_offset * e) * m;
							pc.x_offset += pc.x_velocity * step;
							pc.x_velocity *= damp;
						}
						if (use_y) {
							pc.y_velocity -= (g + pc.y_offset * e) * m;
							pc.y_offset += pc.y_velocity * step;
							pc.y_velocity *= damp;
						}
						a -= step;
					} while (a >= step);
				}
				if (use_x) {
					b.world_x += pc.x_offset * mix * d.x;
				}
				if (use_y) {
					b.world_y += pc.y_offset * mix * d.y;
				}
			}
			if (rot_or_shear || use_scale) {
				const float ca = std::atan2(b.c, b.a);
				float c = 0, s = 0, mr = 0;
				float dx = pc.cx - b.world_x, dy = pc.cy - b.world_y;
				dx = dx > qx ? qx : (dx < -qx ? -qx : dx);
				dy = dy > qy ? qy : (dy < -qy ? -qy : dy);
				if (rot_or_shear) {
					mr = (d.rotate + d.shear_x) * mix;
					float r = std::atan2(dy + pc.ty, dx + pc.tx) - ca - pc.rotate_offset * mr;
					pc.rotate_offset += (r - std::ceil(r * (1.0f / PI2_F) - 0.5f) * PI2_F) * inertia;
					r = pc.rotate_offset * mr + ca;
					c = std::cos(r);
					s = std::sin(r);
					if (use_scale) {
						r = len * b.world_scale_x();
						if (r > 0) {
							pc.scale_offset += (dx * c + dy * s) * inertia / r;
						}
					}
				} else {
					c = std::cos(ca);
					s = std::sin(ca);
					const float r = len * b.world_scale_x();
					if (r > 0) {
						pc.scale_offset += (dx * c + dy * s) * inertia / r;
					}
				}
				a = pc.remaining;
				if (a >= step) {
					const float m = pc.mass_inverse * step, e = pc.strength, w = pc.wind, g = pc.gravity, h = len / ref;
					const float damp = std::pow(pc.damping, 60 * step);
					while (true) {
						a -= step;
						if (use_scale) {
							pc.scale_velocity += (w * c - g * s - pc.scale_offset * e) * m;
							pc.scale_offset += pc.scale_velocity * step;
							pc.scale_velocity *= damp;
						}
						if (rot_or_shear) {
							pc.rotate_velocity -= ((w * s + g * c) * h + pc.rotate_offset * e) * m;
							pc.rotate_offset += pc.rotate_velocity * step;
							pc.rotate_velocity *= damp;
							if (a < step) {
								break;
							}
							const float r = pc.rotate_offset * mr + ca;
							c = std::cos(r);
							s = std::sin(r);
						} else if (a < step) {
							break;
						}
					}
				}
			}
			pc.remaining = a;
		}
		pc.cx = b.world_x;
		pc.cy = b.world_y;
	} else {
		if (use_x) {
			b.world_x += pc.x_offset * mix * d.x;
		}
		if (use_y) {
			b.world_y += pc.y_offset * mix * d.y;
		}
	}
	if (rot_or_shear) {
		float o = pc.rotate_offset * mix, s, c, a;
		if (d.shear_x > 0) {
			float r = 0;
			if (d.rotate > 0) {
				r = o * d.rotate;
				s = std::sin(r);
				c = std::cos(r);
				a = b.b;
				b.b = c * a - s * b.d;
				b.d = s * a + c * b.d;
			}
			r += o * d.shear_x;
			s = std::sin(r);
			c = std::cos(r);
			a = b.a;
			b.a = c * a - s * b.c;
			b.c = s * a + c * b.c;
		} else {
			o *= d.rotate;
			s = std::sin(o);
			c = std::cos(o);
			a = b.a;
			b.a = c * a - s * b.c;
			b.c = s * a + c * b.c;
			a = b.b;
			b.b = c * a - s * b.d;
			b.d = s * a + c * b.d;
		}
	}
	if (use_scale) {
		const float s = 1 + pc.scale_offset * mix * d.scale_x;
		b.a *= s;
		b.c *= s;
	}
	if (pass != 3) {
		pc.tx = len * b.a;
		pc.ty = len * b.c;
	}
	update_applied(b);
}



int Skeleton::world_vertices(int slot_index, std::vector<float> &out) const {
	const Slot &slot = slots[slot_index];
	const Attachment *a = slot.drawn();
	out.clear();
	if (!a) {
		return 0;
	}
	const Bone &bone = bones[slot.data->bone];
	if (a->type == AttachmentType::Region) {
		out.resize(8);
		for (int i = 0; i < 4; i++) {
			bone.local_to_world(a->offset[i * 2], a->offset[i * 2 + 1], out[i * 2], out[i * 2 + 1]);
		}
		return 4;
	}
	if (a->type == AttachmentType::Point) {
		out.resize(2);
		bone.local_to_world(a->x, a->y, out[0], out[1]);
		return 1;
	}
	const std::vector<float> &def = slot.deform;
	out.resize(a->vertex_count * 2);
	if (!a->weighted()) {
		bool has = def.size() == a->vertices.size();
		for (int v = 0; v < a->vertex_count; v++) {
			float lx = a->vertices[v * 2] + (has ? def[v * 2] : 0);
			float ly = a->vertices[v * 2 + 1] + (has ? def[v * 2 + 1] : 0);
			bone.local_to_world(lx, ly, out[v * 2], out[v * 2 + 1]);
		}
		return a->vertex_count;
	}
	bool has = def.size() == a->vertices.size() / 3 * 2;
	size_t bi = 0, vi = 0;
	for (int v = 0; v < a->vertex_count; v++) {
		int count = a->bones[bi++];
		float wx = 0, wy = 0;
		for (int k = 0; k < count; k++, bi++, vi++) {
			const Bone &inf = bones[a->bones[bi]];
			float lx = a->vertices[vi * 3] + (has ? def[vi * 2] : 0);
			float ly = a->vertices[vi * 3 + 1] + (has ? def[vi * 2 + 1] : 0);
			float w = a->vertices[vi * 3 + 2];
			float px, py;
			inf.local_to_world(lx, ly, px, py);
			wx += px * w;
			wy += py * w;
		}
		out[v * 2] = wx;
		out[v * 2 + 1] = wy;
	}
	return a->vertex_count;
}

// ---------------------------------------------------------------- applying animations

namespace {

void mix_value(float &value, float setup, float key, float alpha, MixBlend blend) {
	if (blend != MixBlend::Add) {
		value += (key - value) * alpha;
	} else {
		value += (key - setup) * alpha;
	}
}

inline void clamp_color(Color &c) {
	if (c.r < 0 || c.r > 1 || c.g < 0 || c.g > 1 || c.b < 0 || c.b > 1 || c.a < 0 || c.a > 1) {
		c.r = std::min(std::max(c.r, 0.0f), 1.0f);
		c.g = std::min(std::max(c.g, 0.0f), 1.0f);
		c.b = std::min(std::max(c.b, 0.0f), 1.0f);
		c.a = std::min(std::max(c.a, 0.0f), 1.0f);
	}
}

void mix_color(Color &c, const Color &setup, float r, float g, float b, float a, bool rgb, bool alpha_channel,
		float alpha, MixBlend blend) {
	if (rgb) {
		mix_value(c.r, setup.r, r, alpha, blend);
		mix_value(c.g, setup.g, g, alpha, blend);
		mix_value(c.b, setup.b, b, alpha, blend);
	}
	if (alpha_channel) {
		mix_value(c.a, setup.a, a, alpha, blend);
	}
}

void fire_events(const Timeline &tl, float last, float time, float duration, bool loop, std::vector<Event> *out) {
	if (!out || tl.events.empty()) {
		return;
	}
	auto range = [&](float from, float to, bool inclusive_from) {
		for (const Event &e : tl.events) {
			if ((inclusive_from ? e.time >= from : e.time > from) && e.time <= to) {
				out->push_back(e);
			}
		}
	};
	if (last < 0) {
		range(0, time, true);
	} else if (loop && time < last) {
		range(last, duration, false);
		range(0, time, true);
	} else if (time > last) {
		range(last, time, false);
	}
}

} // namespace

void apply_animation(const Animation &anim, Skeleton &sk, float last_time, float time, bool loop,
		std::vector<Event> *events, float alpha, MixBlend blend, bool discrete) {
	for (const Timeline &tl : anim.timelines) {
		if (tl.type == TimelineType::Event) {
			fire_events(tl, last_time, time, anim.duration, loop, events);
			continue;
		}
		if (tl.type == TimelineType::PhysicsReset) {
			// Keys that reset a physics constraint (every active one when the target is -1) as the animation crosses them.
			const Curve &cv = tl.curve;
			const int n = cv.frame_count();
			if (n == 0 || (tl.target >= 0 && !sk.physics[tl.target].active)) {
				continue;
			}
			float from = last_time;
			if (from > time) {
				from = -1; // a loop wrapped: the keys after the old time were crossed too, then those up to the new time
				if (cv.time(n - 1) > last_time) {
					if (tl.target >= 0) {
						sk.physics[tl.target].reset(sk.time);
					} else {
						for (auto &p : sk.physics) {
							if (p.active) {
								p.reset(sk.time);
							}
						}
					}
				}
			} else if (from >= cv.time(n - 1)) {
				continue;
			}
			if (time < cv.time(0)) {
				continue;
			}
			const int at = cv.search(from);
			if (from < cv.time(0) || (at + 1 < n && time >= cv.time(at + 1))) {
				if (tl.target >= 0) {
					sk.physics[tl.target].reset(sk.time);
				} else {
					for (auto &p : sk.physics) {
						if (p.active) {
							p.reset(sk.time);
						}
					}
				}
			}
			continue;
		}
		if (tl.type == TimelineType::DrawOrder) {
			if (!discrete || tl.draw_orders.empty()) {
				continue;
			}
			int i = tl.curve.search(time);
			if (time < tl.curve.time(0)) {
				continue;
			}
			const auto &order = tl.draw_orders[i];
			sk.draw_order_animated = true;
			if (order.empty()) {
				for (size_t s = 0; s < sk.draw_order.size(); s++) {
					sk.draw_order[s] = int(s);
				}
			} else {
				sk.draw_order = order;
			}
			continue;
		}
		if (tl.curve.frame_count() > 0 && time < tl.curve.time(0)) {
			if (tl.type == TimelineType::Attachment && discrete && blend == MixBlend::First) {
				// Before the first key the lowest track shows the slot's setup attachment, whatever an earlier
				// frame or a script put there (the game's runtime does the same at a loop wrap).
				Slot &s = sk.slots[tl.target];
				if (sk.bones[s.data->bone].active) {
					const Attachment *a = s.data->attachment.empty() ? nullptr : sk.attachment(s.data->index, s.data->attachment);
					if (a != s.attachment) {
						s.deform.clear();
						s.sequence_index = -1;
					}
					s.attachment = a;
				}
			}
			continue;
		}
		if (tl.curve.frame_count() == 0) {
			continue;
		}
		const Curve &cv = tl.curve;
		switch (tl.type) {
			case TimelineType::Rotate: {
				Bone &b = sk.bones[tl.target];
				if (!b.active) {
					break;
				}
				float key = b.data->rotation + cv.evaluate(time, 0);
				if (blend != MixBlend::Add) {
					// A full-weight key lands as keyed (the game's engine reads back -206 where a wrapped mix
					// gave 153); partial weights still take the short way round. DROIDDECK_NATIVE_SPINE_RAW_ROTATE=0
					// wraps every key as before.
					static const bool raw_key = [] {
						const char *v = getenv("DROIDDECK_NATIVE_SPINE_RAW_ROTATE");
						return !(v && v[0] == '0');
					}();
					if (raw_key && alpha >= 1) {
						b.rotation = key;
						break;
					}
					b.rotation += wrap180(key - b.rotation) * alpha;
				} else {
					b.rotation += (key - b.data->rotation) * alpha;
				}
				break;
			}
			case TimelineType::Translate:
			case TimelineType::TranslateX:
			case TimelineType::TranslateY:
			case TimelineType::Shear:
			case TimelineType::ShearX:
			case TimelineType::ShearY: {
				Bone &b = sk.bones[tl.target];
				if (!b.active) {
					break;
				}
				bool shear = tl.type == TimelineType::Shear || tl.type == TimelineType::ShearX || tl.type == TimelineType::ShearY;
				float &vx = shear ? b.shear_x : b.x;
				float &vy = shear ? b.shear_y : b.y;
				float sx = shear ? b.data->shear_x : b.data->x;
				float sy = shear ? b.data->shear_y : b.data->y;
				bool both = tl.type == TimelineType::Translate || tl.type == TimelineType::Shear;
				bool only_y = tl.type == TimelineType::TranslateY || tl.type == TimelineType::ShearY;
				if (both || !only_y) {
					mix_value(vx, sx, sx + cv.evaluate(time, 0), alpha, blend);
				}
				if (both) {
					mix_value(vy, sy, sy + cv.evaluate(time, 1), alpha, blend);
				} else if (only_y) {
					mix_value(vy, sy, sy + cv.evaluate(time, 0), alpha, blend);
				}
				break;
			}
			case TimelineType::Scale:
			case TimelineType::ScaleX:
			case TimelineType::ScaleY: {
				Bone &b = sk.bones[tl.target];
				if (!b.active) {
					break;
				}
				if (tl.type != TimelineType::ScaleY) {
					mix_value(b.scale_x, b.data->scale_x, b.data->scale_x * cv.evaluate(time, 0), alpha, blend);
				}
				if (tl.type == TimelineType::Scale) {
					mix_value(b.scale_y, b.data->scale_y, b.data->scale_y * cv.evaluate(time, 1), alpha, blend);
				} else if (tl.type == TimelineType::ScaleY) {
					mix_value(b.scale_y, b.data->scale_y, b.data->scale_y * cv.evaluate(time, 0), alpha, blend);
				}
				break;
			}
			case TimelineType::Attachment: {
				if (!discrete) {
					break;
				}
				Slot &s = sk.slots[tl.target];
				if (!sk.bones[s.data->bone].active) {
					break;
				}
				const Attachment *a = sk.attachment(tl.target, tl.names[cv.search(time)]);
				if (a != s.attachment) {
					s.deform.clear();
					s.sequence_index = -1;
				}
				s.attachment = a;
				s.animated = true;
				break;
			}
			case TimelineType::RGBA:
			case TimelineType::RGB:
			case TimelineType::Alpha:
			case TimelineType::RGBA2:
			case TimelineType::RGB2: {
				Slot &s = sk.slots[tl.target];
				if (!sk.bones[s.data->bone].active) {
					break;
				}
				const SlotData &sd = *s.data;
				float v[7];
				for (int c = 0; c < cv.channels && c < 7; c++) {
					v[c] = cv.evaluate(time, c);
				}
				if (tl.type == TimelineType::Alpha) {
					mix_color(s.color, sd.color, 0, 0, 0, v[0], false, true, alpha, blend);
				} else if (tl.type == TimelineType::RGB) {
					mix_color(s.color, sd.color, v[0], v[1], v[2], 1, true, false, alpha, blend);
				} else if (tl.type == TimelineType::RGBA) {
					mix_color(s.color, sd.color, v[0], v[1], v[2], v[3], true, true, alpha, blend);
				} else if (tl.type == TimelineType::RGBA2) {
					mix_color(s.color, sd.color, v[0], v[1], v[2], v[3], true, true, alpha, blend);
					mix_color(s.dark, sd.dark, v[4], v[5], v[6], 1, true, false, alpha, blend);
				} else {
					mix_color(s.color, sd.color, v[0], v[1], v[2], 1, true, false, alpha, blend);
					mix_color(s.dark, sd.dark, v[3], v[4], v[5], 1, true, false, alpha, blend);
				}
				// A colour the game's runtime sets or adds to is clamped to 0..1 (a bezier overshoots).
				clamp_color(s.color);
				if (tl.type == TimelineType::RGBA2 || tl.type == TimelineType::RGB2) {
					clamp_color(s.dark);
				}
				break;
			}
			case TimelineType::Deform: {
				Slot &s = sk.slots[tl.target];
				if (!s.attachment || s.attachment->timeline_attachment != tl.attachment || !sk.bones[s.data->bone].active) {
					break;
				}
				// The curve's single channel holds the frame index, so it yields frame + eased fraction.
				float f = cv.evaluate(time, 0);
				int i = std::min(int(f), int(tl.deforms.size()) - 1);
				float p = f - float(i);
				const std::vector<float> &d0 = tl.deforms[i];
				const std::vector<float> &d1 = tl.deforms[std::min(i + 1, int(tl.deforms.size()) - 1)];
				size_t n = d0.size();
				if (s.deform.size() != n) {
					s.deform.assign(n, 0.0f);
				}
				for (size_t k = 0; k < n; k++) {
					float key = d0[k] + (d1[k] - d0[k]) * p;
					mix_value(s.deform[k], 0, key, alpha, blend);
				}
				break;
			}
			case TimelineType::Ik: {
				IkConstraint &k = sk.ik[tl.target];
				if (!k.active) {
					break;
				}
				mix_value(k.mix, k.data->mix, cv.evaluate(time, 0), alpha, blend);
				mix_value(k.softness, k.data->softness, cv.evaluate(time, 1), alpha, blend);
				if (discrete) {
					uint8_t fl = tl.flags[cv.search(time)];
					k.bend_positive = fl & 1;
					k.compress = fl & 2;
					k.stretch = fl & 4;
				}
				break;
			}
			case TimelineType::Transform: {
				TransformConstraint &k = sk.transforms[tl.target];
				if (!k.active) {
					break;
				}
				const TransformData &d = *k.data;
				mix_value(k.mix_rotate, d.mix_rotate, cv.evaluate(time, 0), alpha, blend);
				mix_value(k.mix_x, d.mix_x, cv.evaluate(time, 1), alpha, blend);
				mix_value(k.mix_y, d.mix_y, cv.evaluate(time, 2), alpha, blend);
				mix_value(k.mix_scale_x, d.mix_scale_x, cv.evaluate(time, 3), alpha, blend);
				mix_value(k.mix_scale_y, d.mix_scale_y, cv.evaluate(time, 4), alpha, blend);
				mix_value(k.mix_shear_y, d.mix_shear_y, cv.evaluate(time, 5), alpha, blend);
				break;
			}
			case TimelineType::PathPosition: {
				PathConstraint &k = sk.paths[tl.target];
				if (!k.active) {
					break;
				}
				mix_value(k.position, k.data->position, cv.evaluate(time, 0), alpha, blend);
				break;
			}
			case TimelineType::PathSpacing: {
				PathConstraint &k = sk.paths[tl.target];
				if (!k.active) {
					break;
				}
				mix_value(k.spacing, k.data->spacing, cv.evaluate(time, 0), alpha, blend);
				break;
			}
			case TimelineType::PathMix: {
				PathConstraint &k = sk.paths[tl.target];
				if (!k.active) {
					break;
				}
				mix_value(k.mix_rotate, k.data->mix_rotate, cv.evaluate(time, 0), alpha, blend);
				mix_value(k.mix_x, k.data->mix_x, cv.evaluate(time, 1), alpha, blend);
				mix_value(k.mix_y, k.data->mix_y, cv.evaluate(time, 2), alpha, blend);
				break;
			}
			case TimelineType::PhysicsMix: {
				const float v = cv.evaluate(time, 0);
				for (size_t i = 0; i < sk.physics.size(); i++) {
					PhysicsConstraint &p = sk.physics[i];
					if (p.active && (tl.target < 0 ? (p.data->global_flags & 64) != 0 : int(i) == tl.target)) {
						mix_value(p.mix, p.data->mix, v, alpha, blend);
					}
				}
				break;
			}
			case TimelineType::PhysicsSetting: {
				const float v = cv.evaluate(time, 0);
				// The skeleton-wide timeline drives the constraints whose global flags carry this setting's
				// bit (inertia 1, strength 2, damping 4, mass 8, wind 16, gravity 32).
				const int bit = 1 << (tl.setting > 3 ? tl.setting - 1 : tl.setting);
				for (size_t i = 0; i < sk.physics.size(); i++) {
					PhysicsConstraint &p = sk.physics[i];
					if (!p.active || (tl.target < 0 ? !(p.data->global_flags & bit) : int(i) != tl.target)) {
						continue;
					}
					const PhysicsData &d = *p.data;
					switch (tl.setting) {
						case 0: mix_value(p.inertia, d.inertia, v, alpha, blend); break;
						case 1: mix_value(p.strength, d.strength, v, alpha, blend); break;
						case 2: mix_value(p.damping, d.damping, v, alpha, blend); break;
						case 4: {
							float mass = 1 / std::max(p.mass_inverse, 1e-6f);
							mix_value(mass, 1 / std::max(d.mass_inverse, 1e-6f), v, alpha, blend);
							p.mass_inverse = 1 / std::max(mass, 1e-6f);
							break;
						}
						case 5: mix_value(p.wind, d.wind, v, alpha, blend); break;
						case 6: mix_value(p.gravity, d.gravity, v, alpha, blend); break;
						default: break;
					}
				}
				break;
			}
			case TimelineType::Sequence: {
				Slot &s = sk.slots[tl.target];
				if (!s.attachment || s.attachment->timeline_attachment != tl.attachment || !s.attachment->has_sequence || !sk.bones[s.data->bone].active) {
					break;
				}
				int i = cv.search(time);
				int key = tl.sequence_keys[i];
				int mode = key & 15, index = key >> 4;
				int count = s.attachment->sequence.count;
				if (count <= 0) {
					break;
				}
				float delay = tl.sequence_delays[i];
				if (mode != int(SequenceMode::Hold) && delay > 0) {
					index += int((time - cv.time(i)) / delay + 1e-4f);
				}
				int bounce = 2 * count - 2;
				switch (SequenceMode(mode)) {
					case SequenceMode::Hold:
						break;
					case SequenceMode::Once:
						index = std::min(index, count - 1);
						break;
					case SequenceMode::Loop:
						index %= count;
						break;
					case SequenceMode::PingPong:
						index = bounce ? index % bounce : 0;
						if (index >= count) index = bounce - index;
						break;
					case SequenceMode::OnceReverse:
						index = std::max(count - 1 - index, 0);
						break;
					case SequenceMode::LoopReverse:
						index = count - 1 - index % count;
						break;
					case SequenceMode::PingPongReverse:
						index = bounce ? (index + count - 1) % bounce : 0;
						if (index >= count) index = bounce - index;
						break;
				}
				s.sequence_index = std::max(0, std::min(index, count - 1));
				s.animated = true;
				break;
			}
			case TimelineType::Inherit: {
				if (discrete) {
					sk.bones[tl.target].inherit = Inherit(tl.flags[cv.search(time)]);
				}
				break;
			}
			default:
				break;
		}
	}
}

// ---------------------------------------------------------------- animation state

float TrackEntry::animation_time() const {
	float duration = animation ? animation->duration : 0;
	if (duration <= 0) {
		return 0;
	}
	if (loop) {
		return std::fmod(track_time, duration);
	}
	return std::min(track_time, duration);
}

float AnimationStateData::mix(const Animation *from, const Animation *to) const {
	if (from && to) {
		auto it = mixes.find(from->name + "\n" + to->name);
		if (it != mixes.end()) {
			return it->second;
		}
	}
	return default_mix;
}

void AnimationStateData::set_mix(const std::string &from, const std::string &to, float duration) {
	mixes[from + "\n" + to] = duration;
}

std::shared_ptr<TrackEntry> AnimationState::current(int track) const {
	return track >= 0 && track < int(tracks.size()) ? tracks[track] : nullptr;
}

std::shared_ptr<TrackEntry> AnimationState::start(int track, const Animation *animation, bool loop) {
	if (track >= int(tracks.size())) {
		tracks.resize(track + 1);
	}
	auto e = std::make_shared<TrackEntry>();
	e->animation = animation;
	e->loop = loop;
	auto prev = tracks[track];
	if (prev) {
		e->from = prev;
		prev->next.reset();
		e->mix_duration = data->mix(prev->animation, animation);
		pending.push_back({ StateEvent::Interrupt, track, prev->animation, {}, prev });
		if (e->mix_duration <= 0) {
			e->from.reset();
			pending.push_back({ StateEvent::End, track, prev->animation, {}, prev });
		}
	}
	tracks[track] = e;
	pending.push_back({ StateEvent::Start, track, animation, {}, e });
	return e;
}

std::shared_ptr<TrackEntry> AnimationState::set_animation(int track, const std::string &name, bool loop) {
	const Animation *a = data->skeleton->find_animation(name);
	if (!a) {
		return nullptr;
	}
	return start(track, a, loop);
}

std::shared_ptr<TrackEntry> AnimationState::add_animation(int track, const std::string &name, bool loop, float delay) {
	const Animation *a = data->skeleton->find_animation(name);
	if (!a) {
		return nullptr;
	}
	auto last = current(track);
	if (!last) {
		auto e = start(track, a, loop);
		e->delay = delay > 0 ? delay : 0;
		return e;
	}
	while (last->next) {
		last = last->next;
	}
	auto e = std::make_shared<TrackEntry>();
	e->animation = a;
	e->loop = loop;
	e->mix_duration = data->mix(last->animation, a);
	// A non-positive delay queues relative to the end of the previous animation.
	e->delay = delay > 0 ? delay : std::max(0.0f, (last->animation ? last->animation->duration : 0) + delay - e->mix_duration);
	last->next = e;
	return e;
}

std::shared_ptr<TrackEntry> AnimationState::set_empty(int track, float mix_duration) {
	auto e = start(track, nullptr, false);
	e->mix_duration = mix_duration;
	if (mix_duration > 0 && !e->from && track < int(tracks.size())) {
		// nothing to fade from
	}
	return e;
}

void AnimationState::clear_track(int track) {
	if (track < int(tracks.size()) && tracks[track]) {
		for (auto f = tracks[track]->from; f; f = f->from) {
			pending.push_back({ StateEvent::End, track, f->animation, {}, f });
		}
		pending.push_back({ StateEvent::End, track, tracks[track]->animation, {}, tracks[track] });
		tracks[track].reset();
	}
}

void AnimationState::clear_tracks() {
	for (size_t i = 0; i < tracks.size(); i++) {
		clear_track(int(i));
	}
}

void AnimationState::update(float dt) {
	dt *= time_scale;
	for (size_t t = 0; t < tracks.size(); t++) {
		auto e = tracks[t];
		if (!e) {
			continue;
		}
		float step = dt * e->time_scale;
		if (e->delay > 0) {
			e->delay -= step;
			if (e->delay > 0) {
				continue;
			}
			step = -e->delay;
			e->delay = 0;
		}
		float before = e->track_time;
		e->track_time += step;
		float duration = e->animation ? e->animation->duration : 0;
		if (duration > 0 && std::floor(e->track_time / duration) > std::floor(before / duration) && (e->loop || !e->complete_fired)) {
			e->complete_fired = true;
			pending.push_back({ StateEvent::Complete, int(t), e->animation, {}, e });
		} else if (duration <= 0 && !e->complete_fired && e->animation) {
			e->complete_fired = true;
			pending.push_back({ StateEvent::Complete, int(t), e->animation, {}, e });
		}
		if (e->from) {
			e->mix_time += dt;
			for (auto f = e->from; f; f = f->from) {
				f->last_time = f->track_time;
				f->track_time += dt * f->time_scale;
			}
			if (e->mix_time >= e->mix_duration) {
				for (auto f = e->from; f; f = f->from) {
					pending.push_back({ StateEvent::End, int(t), f->animation, {}, f });
				}
				e->from.reset();
			}
		}
		if (e->next && e->track_time - e->delay >= e->next->delay) {
			auto n = e->next;
			float over = e->track_time - n->delay;
			n->delay = 0;
			n->from = n->mix_duration > 0 ? e : nullptr;
			pending.push_back({ StateEvent::Interrupt, int(t), e->animation, {}, e });
			if (!n->from) {
				pending.push_back({ StateEvent::End, int(t), e->animation, {}, e });
			}
			e->next.reset();
			n->track_time = std::max(0.0f, over);
			tracks[t] = n;
			pending.push_back({ StateEvent::Start, int(t), n->animation, {}, n });
		}
	}
}

namespace {

float wrapped(const TrackEntry &e, float track_time) {
	float duration = e.animation ? e.animation->duration : 0;
	if (track_time < 0) {
		return -1;
	}
	if (duration <= 0) {
		return 0;
	}
	return e.loop ? std::fmod(track_time, duration) : std::min(track_time, duration);
}

void apply_entry(const std::shared_ptr<TrackEntry> &entry, Skeleton &sk, float alpha, MixBlend blend, bool discrete, int track,
		std::vector<StateEvent> &pending) {
	const TrackEntry &e = *entry;
	if (e.from) {
		float m = e.mix_duration > 0 ? std::min(1.0f, e.mix_time / e.mix_duration) : 1;
		apply_entry(e.from, sk, alpha * (1 - m), blend, false, track, pending);
		alpha *= m;
		blend = MixBlend::Add;
	}
	if (!e.animation || alpha <= 0) {
		return;
	}
	std::vector<Event> fired;
	apply_animation(*e.animation, sk, wrapped(e, e.last_time), wrapped(e, e.track_time), e.loop, &fired, alpha * e.alpha, blend, discrete);
	for (const Event &ev : fired) {
		pending.push_back({ StateEvent::Fire, track, e.animation, ev, entry });
	}
}

} // namespace

void AnimationState::apply(Skeleton &sk) {
	if (reset_to_setup) {
		sk.setup_bones();
		for (auto &s : sk.slots) {
			s.color = s.data->color;
			s.dark = s.data->dark;
			s.deform.clear();
			if (s.animated) {
				s.attachment = s.data->attachment.empty() ? nullptr : sk.attachment(s.data->index, s.data->attachment);
				s.sequence_index = -1;
				s.animated = false;
			}
		}
		if (sk.draw_order_animated) {
			for (size_t i = 0; i < sk.draw_order.size(); i++) {
				sk.draw_order[i] = int(i);
			}
			sk.draw_order_animated = false;
		}
	}
	for (size_t t = 0; t < tracks.size(); t++) {
		auto e = tracks[t];
		if (!e || e->delay > 0) {
			continue;
		}
		apply_entry(e, sk, 1, t == 0 ? MixBlend::First : MixBlend::Replace, true, int(t), pending);
		e->last_time = e->track_time;
	}
}

} // namespace skel

// Times the per-frame skeleton update (animation apply plus world transforms with constraints) on files you pass.
// Usage: bench_update skeleton.skel|.spskel [animation] [frames]   Reads only the file given; nothing is bundled.
#include "../skel.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

using namespace skel;

int main(int argc, char **argv) {
	if (argc < 2) {
		std::printf("usage: bench_update skeleton [animation] [frames]\n");
		return 2;
	}
	std::vector<uint8_t> d;
	if (FILE *f = fopen(argv[1], "rb")) {
		uint8_t b[65536];
		size_t n;
		while ((n = fread(b, 1, sizeof(b), f)) > 0) {
			d.insert(d.end(), b, b + n);
		}
		fclose(f);
	}
	std::string err;
	auto sd = load_binary(d.data(), d.size(), 1, err);
	if (!sd) {
		std::printf("load: %s\n", err.c_str());
		return 1;
	}
	const std::string anim = argc > 2 && std::strcmp(argv[2], "-") ? argv[2] : (sd->animations.empty() ? "" : sd->animations[0].name);
	const int frames = argc > 3 ? std::atoi(argv[3]) : 3000;
	Skeleton sk(sd.get());
	AnimationStateData sdat;
	sdat.skeleton = sd.get();
	AnimationState st(&sdat);
	st.set_animation(0, anim, true);
	auto run = [&](int n, double &apply_s, double &world_s) {
		using clock = std::chrono::steady_clock;
		for (int i = 0; i < n; i++) {
			const auto t0 = clock::now();
			st.update(1.0f / 60);
			st.apply(sk);
			sk.update(1.0f / 60);
			const auto t1 = clock::now();
			sk.update_world_transform();
			const auto t2 = clock::now();
			apply_s += std::chrono::duration<double>(t1 - t0).count();
			world_s += std::chrono::duration<double>(t2 - t1).count();
		}
	};
	double a = 0, w = 0;
	run(300, a, w); // warm up
	a = w = 0;
	run(frames, a, w);
	std::printf("%s: %zu bones, %zu ik, %zu transform, %zu path, %zu physics: animation %.2f us, world transform %.2f us per frame (%d frames)\n", anim.c_str(),
			sd->bones.size(), sd->ik.size(), sd->transforms.size(), sd->paths.size(), sd->physics.size(), a / frames * 1e6, w / frames * 1e6, frames);
	return 0;
}

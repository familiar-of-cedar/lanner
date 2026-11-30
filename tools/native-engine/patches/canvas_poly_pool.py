#!/usr/bin/env python3
"""Give the 2D renderer's polygons room in shared buffers instead of two Vulkan buffers each.

    canvas_poly_pool.py GODOT_SRC

Stock Godot 4.5.1 (RendererCanvasRenderRD::request_polygon) makes a vertex buffer, and for an indexed polygon an
index buffer, for every polygon a canvas item adds, and free_polygon destroys them when the item is cleared. An
item that redraws every frame (Spine skeletons, Line2D and Polygon2D that change, draw_polygon in _draw) therefore
creates and destroys two GPU buffers per polygon per frame. On the phone each vkCreateBuffer is a synchronous round
trip over the bridge socket (about 18 us) plus a driver allocation, and the frees and memory binds add traffic.
The vertex array and index array objects are plain CPU records and cost no Vulkan call.

This patch adds, off by default:

    DROIDDECK_NATIVE_CANVAS_POLY_POOL=1   polygons are written into 256 KiB vertex chunks and 64 KiB index chunks

request_polygon bump-allocates the polygon's bytes from the active chunk (16-byte aligned), copies them into the
chunk's CPU shadow, and builds the vertex array with that offset (vertex_array_create takes one per buffer) and the
index array with the index offset (index_array_create already does). canvas_render_items uploads each chunk's
dirty range once, with one buffer_update, before anything is drawn; a buffer_update per polygon would add a graph
node and a barrier each (18 extra barriers a frame in the test scene). free_polygon only releases the arrays and
counts the chunk's live polygons down. A full chunk is retired; once none of its polygons is alive, and RenderingDevice's frame
delay plus two frames have passed since the last one was freed, it is reused from its start. A polygon that outlives
many frames (a static draw_polygon) keeps only its own chunk busy. Polygons over half a chunk, a pool that would pass
64 chunks, and any failed upload take the stock path, so nothing is ever drawn from a buffer that was not written.
Chunks are created with no initial data, so they carry RenderingDevice's draw tracker and the render graph orders
each upload against earlier draws of the same chunk, the way it does for the buffers of a mesh that changes.

The census reports pooled and stock polygons per frame (droiddeck_canvas_poly_pool_take). Independent of
canvas_poly_batch.py: apply in either order. Fails unless every anchor is found exactly once.
"""
import os
import sys

REQUEST = "RendererCanvasRender::PolygonID RendererCanvasRenderRD::request_polygon("

CREATE = """	PolygonBuffers pb;
	pb.vertex_buffer = RD::get_singleton()->vertex_buffer_create(polygon_buffer.size(), polygon_buffer);
"""
CREATE_NEW = """	PolygonBuffers pb;
	// Kestrel (canvas_poly_pool.py): the polygon's bytes go into shared chunks when DROIDDECK_NATIVE_CANVAS_POLY_POOL=1.
	DroiddeckPolySlot pool_slot;
	const bool pooled = droiddeck_poly_pool_alloc(polygon_buffer, p_indices, p_count, pool_slot);
	if (pooled) {
		Vector<uint64_t> offsets;
		offsets.resize(buffers.size());
		for (int i = 0; i < buffers.size(); i++) {
			offsets.write[i] = 0;
			if (buffers[i] == RID()) {
				buffers.write[i] = pool_slot.vertex_buffer;
				offsets.write[i] = pool_slot.vertex_offset;
			}
		}
		pb.vertex_array = RD::get_singleton()->vertex_array_create(p_points.size(), vertex_id, buffers, offsets);
		pb.primitive_count = vertex_count;
		if (p_indices.size()) {
			pb.indices = RD::get_singleton()->index_array_create(pool_slot.index_buffer, pool_slot.index_first, p_count);
			pb.primitive_count = p_count;
		}
	} else {
	pb.vertex_buffer = RD::get_singleton()->vertex_buffer_create(polygon_buffer.size(), polygon_buffer);
"""

CREATED = """	pb.vertex_format_id = vertex_id;

	PolygonID id = polygon_buffers.last_id++;
"""
CREATED_NEW = """	}
	pb.vertex_format_id = vertex_id;

	PolygonID id = polygon_buffers.last_id++;
	if (pooled) {
		droiddeck_poly_slots.insert(id, pool_slot);
	}
"""

FREE_ARRAYS = """	RD::get_singleton()->free(pb.vertex_array);
	RD::get_singleton()->free(pb.vertex_buffer);
"""
FREE_ARRAYS_NEW = """	RD::get_singleton()->free(pb.vertex_array);
	if (pb.vertex_buffer.is_valid()) {
		RD::get_singleton()->free(pb.vertex_buffer);
	}
	droiddeck_poly_pool_release(p_polygon);
"""

RENDER = "void RendererCanvasRenderRD::canvas_render_items(RID p_to_render_target, Item *p_item_list, const Color &p_modulate, Light *p_light_list, Light *p_directional_light_list, const Transform2D &p_canvas_transform, RenderingServer::CanvasItemTextureFilter p_default_filter, RenderingServer::CanvasItemTextureRepeat p_default_repeat, bool p_snap_2d_vertices_to_pixel, bool &r_sdf_used, RenderingMethod::RenderInfo *r_render_info) {\n"
RENDER_NEW = RENDER + "	droiddeck_poly_pool_flush(); // Kestrel (canvas_poly_pool.py): this frame's new polygons reach their chunks before any draw\n"

DESTRUCTOR = """RendererCanvasRenderRD::~RendererCanvasRenderRD() {
"""
DESTRUCTOR_NEW = DESTRUCTOR + "	droiddeck_poly_pool_free_all();\n"

HELPERS = r"""
// Kestrel: polygons share buffers (canvas_poly_pool.py). On only with DROIDDECK_NATIVE_CANVAS_POLY_POOL=1.
#include "core/config/engine.h"
#include "core/os/os.h"
#include <stdlib.h>
#include <atomic>
struct DroiddeckPolyChunk {
	RID buffer;
	uint32_t capacity = 0; // bytes for a vertex chunk, indices for an index chunk
	uint32_t used = 0;
	uint32_t live = 0; // polygons that still point into it
	bool retired = false; // full: nothing more is written until it is reused
	uint64_t idle_since = 0; // the frame its last polygon was freed
	LocalVector<uint8_t> shadow; // what the chunk holds, written here first
	uint32_t dirty_begin = 0xFFFFFFFF; // bytes of the shadow not uploaded yet
	uint32_t dirty_end = 0;
};
struct DroiddeckPolyPool {
	bool indices = false;
	uint32_t capacity = 0; // bytes for a vertex pool, indices for an index pool
	LocalVector<DroiddeckPolyChunk> chunks;
	int active = -1;
};
struct DroiddeckPolySlot {
	RID vertex_buffer;
	uint64_t vertex_offset = 0;
	int vertex_chunk = -1;
	RID index_buffer;
	uint32_t index_first = 0;
	int index_chunk = -1;
};
static const uint32_t DROIDDECK_POLY_POOL_MAX_CHUNKS = 64;
static DroiddeckPolyPool droiddeck_poly_vertex_pool = { false, 256 * 1024 };
static DroiddeckPolyPool droiddeck_poly_index_pool = { true, 16 * 1024 };
static HashMap<RendererCanvasRender::PolygonID, DroiddeckPolySlot> droiddeck_poly_slots;
static std::atomic<uint32_t> droiddeck_poly_pooled_count{ 0 };
static std::atomic<uint32_t> droiddeck_poly_stock_count{ 0 };

bool droiddeck_canvas_poly_pool_on() {
	static const bool on = [] {
		const char *v = getenv("DROIDDECK_NATIVE_CANVAS_POLY_POOL");
		return v && v[0] == '1';
	}();
	return on;
}
// Polygons that went into a chunk and polygons that took the stock path since the last call (the census).
void droiddeck_canvas_poly_pool_take(uint32_t *r_pooled, uint32_t *r_stock) {
	*r_pooled = droiddeck_poly_pooled_count.exchange(0, std::memory_order_relaxed);
	*r_stock = droiddeck_poly_stock_count.exchange(0, std::memory_order_relaxed);
}
uint32_t droiddeck_canvas_poly_pool_chunks() {
	return droiddeck_poly_vertex_pool.chunks.size() + droiddeck_poly_index_pool.chunks.size();
}

static void droiddeck_poly_pool_unref(DroiddeckPolyPool &p_pool, int p_chunk) {
	DroiddeckPolyChunk &c = p_pool.chunks[p_chunk];
	if (c.live > 0) {
		c.live--;
	}
	if (c.live == 0 && c.retired) {
		c.idle_since = Engine::get_singleton()->get_frames_drawn();
	}
}

static void droiddeck_poly_mark_dirty(DroiddeckPolyChunk &p_chunk, uint32_t p_from, uint32_t p_bytes) {
	p_chunk.dirty_begin = MIN(p_chunk.dirty_begin, p_from);
	p_chunk.dirty_end = MAX(p_chunk.dirty_end, p_from + p_bytes);
}

// One buffer_update per chunk that took polygons since the last call.
static void droiddeck_poly_pool_flush() {
	if (!droiddeck_canvas_poly_pool_on()) {
		return;
	}
	for (DroiddeckPolyPool *pool : { &droiddeck_poly_vertex_pool, &droiddeck_poly_index_pool }) {
		for (DroiddeckPolyChunk &c : pool->chunks) {
			if (c.dirty_end > c.dirty_begin) {
				const uint32_t from = c.dirty_begin & ~15u;
				const uint32_t to = MIN(uint32_t(c.shadow.size()), (c.dirty_end + 15) & ~15u);
				if (RD::get_singleton()->buffer_update(c.buffer, from, to - from, c.shadow.ptr() + from) != OK) {
					ERR_PRINT_ONCE("canvas polygon pool: uploading a chunk failed; its polygons draw stale data");
				}
				c.dirty_begin = 0xFFFFFFFF;
				c.dirty_end = 0;
			}
		}
	}
}

// Room for p_units (bytes, or indices) in the pool: a chunk index and the offset in units, or -1.
static int droiddeck_poly_pool_take(DroiddeckPolyPool &p_pool, uint32_t p_units, uint32_t &r_offset) {
	if (p_units == 0 || p_units > p_pool.capacity / 2) {
		return -1;
	}
	RenderingDevice *rd = RD::get_singleton();
	if (p_pool.active >= 0) {
		DroiddeckPolyChunk &c = p_pool.chunks[p_pool.active];
		if (c.used + p_units <= c.capacity) {
			r_offset = c.used;
			c.used += p_units;
			c.live++;
			return p_pool.active;
		}
		c.retired = true;
		if (c.live == 0) {
			c.idle_since = Engine::get_singleton()->get_frames_drawn();
		}
		p_pool.active = -1;
	}
	const uint64_t frame = Engine::get_singleton()->get_frames_drawn();
	const uint64_t wait = uint64_t(rd->get_frame_delay()) + 2;
	int pick = -1;
	for (uint32_t i = 0; i < p_pool.chunks.size(); i++) {
		const DroiddeckPolyChunk &c = p_pool.chunks[i];
		if (c.retired && c.live == 0 && frame >= c.idle_since + wait) {
			pick = int(i);
			break;
		}
	}
	if (pick < 0) {
		if (p_pool.chunks.size() >= DROIDDECK_POLY_POOL_MAX_CHUNKS) {
			return -1;
		}
		DroiddeckPolyChunk c;
		c.capacity = p_pool.capacity;
		c.buffer = p_pool.indices ? rd->index_buffer_create(p_pool.capacity, RD::INDEX_BUFFER_FORMAT_UINT32) : rd->vertex_buffer_create(p_pool.capacity);
		if (!c.buffer.is_valid()) {
			return -1;
		}
		c.shadow.resize(p_pool.indices ? p_pool.capacity * sizeof(int32_t) : p_pool.capacity);
		p_pool.chunks.push_back(c);
		pick = int(p_pool.chunks.size()) - 1;
	}
	DroiddeckPolyChunk &c = p_pool.chunks[pick];
	c.used = p_units;
	c.live = 1;
	c.retired = false;
	c.dirty_begin = 0xFFFFFFFF;
	c.dirty_end = 0;
	p_pool.active = pick;
	r_offset = 0;
	return pick;
}

static bool droiddeck_poly_pool_alloc(const Vector<uint8_t> &p_vertices, const Vector<int> &p_indices, int p_count, DroiddeckPolySlot &r_slot) {
	if (!droiddeck_canvas_poly_pool_on()) {
		return false;
	}
	bool done = false;
	do {
		if (p_vertices.is_empty() || (p_indices.size() && p_count <= 0)) {
			break;
		}
		const uint32_t vertex_bytes = p_vertices.size();
		uint32_t vertex_at = 0;
		r_slot.vertex_chunk = droiddeck_poly_pool_take(droiddeck_poly_vertex_pool, (vertex_bytes + 15) & ~15u, vertex_at);
		if (r_slot.vertex_chunk < 0) {
			break;
		}
		DroiddeckPolyChunk &vc = droiddeck_poly_vertex_pool.chunks[r_slot.vertex_chunk];
		r_slot.vertex_buffer = vc.buffer;
		r_slot.vertex_offset = vertex_at;
		if (p_indices.size()) {
			uint32_t index_at = 0;
			r_slot.index_chunk = droiddeck_poly_pool_take(droiddeck_poly_index_pool, (uint32_t(p_count) + 3) & ~3u, index_at);
			if (r_slot.index_chunk < 0) {
				droiddeck_poly_pool_unref(droiddeck_poly_vertex_pool, r_slot.vertex_chunk);
				break;
			}
			r_slot.index_buffer = droiddeck_poly_index_pool.chunks[r_slot.index_chunk].buffer;
			r_slot.index_first = index_at;
			DroiddeckPolyChunk &ic = droiddeck_poly_index_pool.chunks[r_slot.index_chunk];
			const uint32_t index_bytes = uint32_t(p_count) * sizeof(int32_t);
			uint8_t *at = ic.shadow.ptr() + index_at * sizeof(int32_t);
			memset(at, 0, index_bytes);
			memcpy(at, p_indices.ptr(), sizeof(int32_t) * MIN(p_count, p_indices.size()));
			droiddeck_poly_mark_dirty(ic, index_at * sizeof(int32_t), index_bytes);
		}
		memcpy(vc.shadow.ptr() + vertex_at, p_vertices.ptr(), vertex_bytes);
		droiddeck_poly_mark_dirty(vc, vertex_at, vertex_bytes);
		done = true;
	} while (false);
	(done ? droiddeck_poly_pooled_count : droiddeck_poly_stock_count).fetch_add(1, std::memory_order_relaxed);
	static uint64_t log_ms = 0;
	static uint32_t log_pooled = 0, log_stock = 0;
	(done ? log_pooled : log_stock)++;
	const uint64_t now_ms = OS::get_singleton()->get_ticks_msec();
	if (log_ms == 0) {
		log_ms = now_ms;
		print_line("native_compat: canvas polygon pool on: polygons share 256 KiB vertex and 64 KiB index chunks");
	} else if (now_ms - log_ms >= 10000) {
		print_line(vformat("native_compat: canvas polygon pool: %d pooled, %d stock polygons in %d s, %d chunks", log_pooled, log_stock, int((now_ms - log_ms) / 1000), int(droiddeck_canvas_poly_pool_chunks())));
		log_ms = now_ms;
		log_pooled = log_stock = 0;
	}
	return done;
}

static void droiddeck_poly_pool_release(RendererCanvasRender::PolygonID p_id) {
	const DroiddeckPolySlot *slot = droiddeck_poly_slots.getptr(p_id);
	if (!slot) {
		return;
	}
	droiddeck_poly_pool_unref(droiddeck_poly_vertex_pool, slot->vertex_chunk);
	if (slot->index_chunk >= 0) {
		droiddeck_poly_pool_unref(droiddeck_poly_index_pool, slot->index_chunk);
	}
	droiddeck_poly_slots.erase(p_id);
}

static void droiddeck_poly_pool_free_all() {
	for (DroiddeckPolyPool *pool : { &droiddeck_poly_vertex_pool, &droiddeck_poly_index_pool }) {
		for (const DroiddeckPolyChunk &c : pool->chunks) {
			RD::get_singleton()->free(c.buffer);
		}
		pool->chunks.clear();
		pool->active = -1;
	}
	droiddeck_poly_slots.clear();
}

"""


def patch_source(text):
    for anchor in (REQUEST, CREATE, CREATED, FREE_ARRAYS, DESTRUCTOR, RENDER):
        if text.count(anchor) != 1:
            raise SystemExit("canvas_poly_pool: expected exactly one %r" % anchor.strip().splitlines()[0])
    at = text.index(REQUEST)
    line_start = text.rindex("\n", 0, at) + 1
    out = text[:line_start] + HELPERS.lstrip("\n") + "\n" + text[line_start:]
    out = out.replace(CREATE, CREATE_NEW)
    out = out.replace(CREATED, CREATED_NEW)
    out = out.replace(FREE_ARRAYS, FREE_ARRAYS_NEW)
    out = out.replace(DESTRUCTOR, DESTRUCTOR_NEW)
    out = out.replace(RENDER, RENDER_NEW)
    return out


def main(argv):
    (godot,) = argv
    path = os.path.join(godot, "servers", "rendering", "renderer_rd", "renderer_canvas_render_rd.cpp")
    with open(path) as f:
        source = f.read()
    with open(path, "w") as f:
        f.write(patch_source(source))
    print("canvas_poly_pool: patched", path)


if __name__ == "__main__":
    main(sys.argv[1:])

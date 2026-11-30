// Path translation between the container's view of a file and the Android process's view of the same file.
// Steam runs in the container (proot) and answers with, and expects, paths as the container sees them
// ("/root/.local/share/Steam/steamapps/workshop/content/2868840/1"); the game is an Android process, which sees the
// container's root directory under the app's files folder ("<files>/linuxfs/root/.local/share/..."). Pure
// string logic, no I/O: the shim applies it to the functions listed in annotations.py (PATH_IN/PATH_OUT/PATH_RET).
//
// Configuration (the Direct host sets it, docs/direct/steam-3.md):
//   LANNER_STEAM_ROOT_PREFIX=/data/user/0/chat.comb.lanner/files/linuxfs      the container's "/" as Android sees it
//   LANNER_STEAM_PATH_MAP=/mnt/droiddeck-lib/1=/storage/emulated/0/Games:/x=/y    more rules, "container=android",
//                                                                               separated by ':' (longest prefix wins)
// With neither set, nothing is translated.
#pragma once
#include <string>
#include <vector>

namespace lanner {

class PathMap {
public:
    // rules: "guest=android:guest=android"; root: the Android directory holding the container's "/".
    // Returns the rules it refused (not absolute, or no '='), each as written, in `bad`.
    void configure(const char *root, const char *rules, std::vector<std::string> *bad = nullptr)
    {
        rules_.clear();
        if (rules && *rules) {
            std::string all = rules;
            size_t at = 0;
            while (at <= all.size()) {
                size_t end = all.find(':', at);
                if (end == std::string::npos)
                    end = all.size();
                std::string one = all.substr(at, end - at);
                at = end + 1;
                if (one.empty())
                    continue;
                size_t eq = one.find('=');
                std::string g = eq == std::string::npos ? "" : trim(one.substr(0, eq));
                std::string a = eq == std::string::npos ? "" : trim(one.substr(eq + 1));
                if (g.empty() || a.empty() || g[0] != '/' || a[0] != '/') {
                    if (bad)
                        bad->push_back(one);
                    continue;
                }
                rules_.push_back({g, a});
            }
        }
        if (root && *root) {
            std::string r = trim(root);
            if (r[0] == '/')
                rules_.push_back({"/", r});
            else if (bad)
                bad->push_back(std::string("root ") + root);
        }
    }
    bool active() const { return !rules_.empty(); }

    // container -> Android. False: no rule covers the path (out is left empty).
    bool to_android(const std::string &guest, std::string *out) const { return map(guest, out, true); }
    // Android -> container.
    bool to_guest(const std::string &android, std::string *out) const { return map(android, out, false); }

private:
    struct Rule {
        std::string guest, android;
    };
    std::vector<Rule> rules_;

    static std::string trim(std::string s)
    {
        while (s.size() > 1 && s.back() == '/')
            s.pop_back();
        return s;
    }
    static bool under(const std::string &path, const std::string &prefix)
    {
        if (prefix == "/")
            return !path.empty() && path[0] == '/';
        return path.compare(0, prefix.size(), prefix) == 0 && (path.size() == prefix.size() || path[prefix.size()] == '/');
    }
    bool map(const std::string &path, std::string *out, bool to_android) const
    {
        const Rule *best = nullptr;
        for (const Rule &r : rules_) {
            const std::string &from = to_android ? r.guest : r.android;
            if (!under(path, from))
                continue;
            if (!best || from.size() > (to_android ? best->guest : best->android).size())
                best = &r;
        }
        out->clear();
        if (!best)
            return false;
        const std::string &from = to_android ? best->guest : best->android;
        const std::string &to = to_android ? best->android : best->guest;
        std::string rest = path.substr(from == "/" ? 0 : from.size());
        if (to == "/")
            *out = rest.empty() ? "/" : rest;
        else
            *out = to + rest;
        return true;
    }
};

}  // namespace lanner

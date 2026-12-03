#include <jni.h>
#include <dlfcn.h>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <mutex>
#include <memory>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

// Compiles the AGPL-3.0 license text into this library. Exactly one
// translation unit per shared library may include it; see license_notice.h.
#include "license_notice.h"

namespace {
using RunFn = int (*)(int, int, int, const char*, volatile int*);
std::mutex cancel_mutex;
std::unordered_map<long long, std::shared_ptr<int>> cancellations;
std::unordered_set<long long> pending_cancellations;

void throw_runtime(JNIEnv* env, const std::string& message) {
    jclass type = env->FindClass("java/lang/RuntimeException");
    if (type != nullptr) env->ThrowNew(type, message.c_str());
}

bool valid_library(const std::string& value) {
    if (value.empty() || value.size() > 128 || value.rfind("blutter_", 0) != 0) return false;
    for (char ch : value) if (!std::isalnum(static_cast<unsigned char>(ch)) && ch != '_') return false;
    return true;
}

// 【新增】本地 runner 的绝对路径校验。
//
// 内置 runner 是 `lib<name>.so`、由 linker 在 namespace 里搜索（即 APK 的
// native lib 目录）。而按 Dart 版本拆分的 runner 是**运行时按需下载**到应用
// 私有目录的，必须用绝对路径 dlopen —— 这条路在 Android 10+ 上是允许的
// （受限的是外部存储等"其他方可能篡改"的位置；应用自己的 files/ 目录可加载）。
//
// 这里只做**形式**校验。真正的边界由 Kotlin 侧保证：只有位于
// `filesDir/blutter-engines/` 之下的路径才会被传下来。
bool valid_runner_path(const std::string& value) {
    if (value.size() < 5 || value.size() > 512) return false;
    if (value.front() != '/') return false;
    if (value.compare(value.size() - 3, 3, ".so") != 0) return false;
    if (value.find("..") != std::string::npos) return false;
    for (char ch : value) {
        if (!std::isalnum(static_cast<unsigned char>(ch)) && ch != '_' && ch != '-' &&
            ch != '.' && ch != '/') {
            return false;
        }
    }
    return true;
}

// ── fler 引擎（dartvm_<ver>.so）适配 ────────────────────────────────────────
//
// fler 的引擎导出的是
//     int blutter_analyze(const char* libapp, const char* db, const char* outDir)
// 而本项目的 runner 约定是 `blutter_run_fd(fd, fd, fd, json, cancel)`。
// 两者内部跑的是同一份 blutter（DartApp + CodeAnalyzer），差别只在输入输出：
// 我们用文件描述符，它用路径 + 一个产物落地目录（pp.txt / objs.txt / asm /
// ida_script / blutter_frida.js）。
//
// 适配思路：把 fd 换成 /proc/self/fd/N（内核保证可读），在 libapp 同目录下
// 准备 blutter-artifacts/ 作为产物目录，跑完把「产物清单 + 规模」写成本项目
// 约定的 JSON。Kotlin 侧再把这批产物搬去可下载的位置。
using FlerAnalyzeFn = int (*)(const char*, const char*, const char*);

constexpr const char* kFlerArtifactDir = "blutter-artifacts";
constexpr size_t kMaxArtifactEntries = 64;

std::string fd_path(int fd) {
    return "/proc/self/fd/" + std::to_string(fd);
}

std::string parent_dir(const std::string& path) {
    const size_t slash = path.find_last_of('/');
    if (slash == std::string::npos) return ".";
    if (slash == 0) return "/";
    return path.substr(0, slash);
}

std::string join_path(const std::string& dir, const std::string& name) {
    if (dir.empty()) return name;
    if (dir.back() == '/') return dir + name;
    return dir + "/" + name;
}

void remove_tree(const std::string& path) {
    struct stat info {};
    if (lstat(path.c_str(), &info) != 0) return;
    if (!S_ISDIR(info.st_mode)) {
        unlink(path.c_str());
        return;
    }
    if (DIR* dir = opendir(path.c_str())) {
        while (dirent* entry = readdir(dir)) {
            const std::string name(entry->d_name);
            if (name == "." || name == "..") continue;
            remove_tree(join_path(path, name));
        }
        closedir(dir);
    }
    rmdir(path.c_str());
}

bool write_all(int fd, const std::string& value) {
    const char* data = value.data();
    size_t remaining = value.size();
    while (remaining > 0) {
        const ssize_t written = write(fd, data, remaining);
        if (written < 0 && errno == EINTR) continue;
        if (written <= 0) return false;
        data += written;
        remaining -= static_cast<size_t>(written);
    }
    return true;
}

std::string json_escape(const std::string& value) {
    std::ostringstream out;
    out << '"';
    for (const unsigned char ch : value) {
        switch (ch) {
            case '"': out << "\\\""; break;
            case '\\': out << "\\\\"; break;
            case '\n': out << "\\n"; break;
            case '\r': out << "\\r"; break;
            case '\t': out << "\\t"; break;
            default:
                if (ch < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", ch);
                    out << buf;
                } else {
                    out << static_cast<char>(ch);
                }
        }
    }
    out << '"';
    return out.str();
}

struct ArtifactEntry {
    std::string name;
    long long size;
    bool directory;
};

// 只统计两层（顶层文件 + 子目录的总大小），够给用户一个"产物有哪些"的全貌，
// 又不至于把 asm 目录里成千上万个文件全列出来。
void collect_artifacts(const std::string& dir, std::string display, std::vector<ArtifactEntry>& out, int depth) {
    if (out.size() >= kMaxArtifactEntries) return;
    DIR* handle = opendir(dir.c_str());
    if (handle == nullptr) return;
    while (dirent* entry = readdir(handle)) {
        const std::string name(entry->d_name);
        if (name == "." || name == "..") continue;
        const std::string full = join_path(dir, name);
        const std::string shown = display.empty() ? name : display + "/" + name;
        struct stat info {};
        if (stat(full.c_str(), &info) != 0) continue;
        if (S_ISDIR(info.st_mode)) {
            if (depth >= 2) {
                out.push_back({shown, 0, true});
                continue;
            }
            size_t before = out.size();
            collect_artifacts(full, shown, out, depth + 1);
            if (out.size() == before) out.push_back({shown + "/", 0, true});
        } else {
            out.push_back({shown, static_cast<long long>(info.st_size), false});
        }
    }
    closedir(handle);
}

int run_fler_engine(FlerAnalyzeFn analyze, int libapp_fd, int result_fd, const char* options_json) {
    if (analyze == nullptr || libapp_fd < 0 || result_fd < 0) return 2;
    const std::string libapp = fd_path(libapp_fd);
    char resolved[4096];
    std::string base = parent_dir(libapp);
    const ssize_t length = readlink(libapp.c_str(), resolved, sizeof(resolved) - 1);
    if (length > 0) {
        resolved[length] = '\0';
        base = parent_dir(std::string(resolved));
    }
    const std::string artifacts = join_path(base, kFlerArtifactDir);
    remove_tree(artifacts);
    if (mkdir(artifacts.c_str(), 0700) != 0 && errno != EEXIST) return 4;
    const std::string database = join_path(artifacts, "analysis.db");

    const int code = analyze(libapp.c_str(), database.c_str(), artifacts.c_str());

    std::vector<ArtifactEntry> entries;
    collect_artifacts(artifacts, std::string(), entries, 0);
    long long total = 0;
    bool has_pp = false;
    bool has_objs = false;
    bool has_frida = false;
    std::ostringstream listed;
    for (size_t index = 0; index < entries.size(); ++index) {
        const ArtifactEntry& entry = entries[index];
        total += entry.size;
        if (entry.name == "pp.txt") has_pp = true;
        if (entry.name == "objs.txt") has_objs = true;
        if (entry.name == "blutter_frida.js") has_frida = true;
        if (index > 0) listed << ',';
        listed << "{\"name\":" << json_escape(entry.name) << ",\"size\":" << entry.size
               << ",\"directory\":" << (entry.directory ? "true" : "false") << '}';
    }

    // 产物目录里没有 pp.txt，通常意味着 analyze 在解析阶段就失败了（版本不符、
    // 快照损坏、或 snapshots 不是 release 模式）。用非 0 返回码让上层报失败，
    // 而不是假装成功给出一份空结果。
    if (code != 0 || (!has_pp && !has_objs)) return 6;

    std::ostringstream warnings;
    warnings << '[';
    if (!has_frida) warnings << "{\"code\":\"NO_FRIDA_SCRIPT\",\"message\":" << json_escape("引擎没有产出 blutter_frida.js") << '}';
    warnings << ']';

    std::ostringstream json;
    json << "{\"schemaVersion\":1,\"jobId\":\"blutter-fler\",\"status\":\"succeeded\","
         << "\"backend\":\"fler-engine\","
         << "\"summary\":{\"libraries\":0,\"classes\":0,\"functions\":0,\"objects\":0,\"artifacts\":"
         << entries.size() << ",\"warnings\":0,\"artifactBytes\":" << total << "},"
         << "\"libraries\":{\"items\":[],\"total\":0,\"hasMore\":false,\"nextCursor\":null},"
         << "\"classes\":{\"items\":[],\"total\":0,\"hasMore\":false,\"nextCursor\":null},"
         << "\"functions\":{\"items\":[],\"total\":0,\"hasMore\":false,\"nextCursor\":null},"
         << "\"objects\":{\"items\":[],\"total\":0,\"hasMore\":false,\"nextCursor\":null},"
         << "\"artifacts\":[" << listed.str() << "],"
         << "\"warnings\":" << warnings.str() << ","
         << "\"engine\":{\"exitCode\":" << code << ",\"options\":"
         << json_escape(options_json == nullptr ? "" : options_json) << "}}";

    return write_all(result_fd, json.str()) ? 0 : 5;
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_soreverse_mcp_blutter_NativeBlutterBridge_nativeRun(JNIEnv* env, jobject, jstring library_name, jint libapp_fd, jint libflutter_fd, jint result_fd, jstring options_json, jlong token) {
    auto cancelled = std::make_shared<int>(0);
    {
        std::lock_guard<std::mutex> lock(cancel_mutex);
        if (pending_cancellations.erase(token) > 0) __atomic_store_n(cancelled.get(), 1, __ATOMIC_RELEASE);
        cancellations[token] = cancelled;
    }
    struct Registration {
        long long token;
        ~Registration() {
            std::lock_guard<std::mutex> lock(cancel_mutex);
            cancellations.erase(token);
            pending_cancellations.erase(token);
        }
    } registration{token};
    if (library_name == nullptr || options_json == nullptr || libapp_fd < 0 || libflutter_fd < 0 || result_fd < 0) {
        throw_runtime(env, "Invalid Blutter runner arguments");
        return -1;
    }
    const char* raw_library = env->GetStringUTFChars(library_name, nullptr);
    const char* raw_options = env->GetStringUTFChars(options_json, nullptr);
    if (raw_library == nullptr || raw_options == nullptr) return -1;
    std::string library(raw_library);
    env->ReleaseStringUTFChars(library_name, raw_library);
    // 两种 runner 形态：
    //   1. 内置：库名（如 blutter_5e4949e6…）-> dlopen("lib<name>.so") 走 namespace 搜索
    //   2. 本地：应用私有目录下的绝对路径（按 Dart 版本下载的 runner）-> 直接 dlopen
    std::string soname;
    if (!library.empty() && library.front() == '/') {
        if (!valid_runner_path(library)) {
            env->ReleaseStringUTFChars(options_json, raw_options);
            throw_runtime(env, "Rejected Blutter runner path");
            return -1;
        }
        soname = library;
    } else {
        if (!valid_library(library)) {
            env->ReleaseStringUTFChars(options_json, raw_options);
            throw_runtime(env, "Rejected Blutter runner library name");
            return -1;
        }
        soname = "lib" + library + ".so";
    }
    void* handle = dlopen(soname.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        env->ReleaseStringUTFChars(options_json, raw_options);
        const char* error = dlerror();
        throw_runtime(env, error == nullptr ? "Cannot load Blutter runner" : error);
        return -1;
    }
    int result;
    auto run = reinterpret_cast<RunFn>(dlsym(handle, "blutter_run_fd"));
    if (run != nullptr) {
        result = run(libapp_fd, libflutter_fd, result_fd, raw_options, cancelled.get());
    } else {
        // 兼容 fler 打包的引擎：它们只导出 blutter_analyze，走适配路径。
        auto analyze = reinterpret_cast<FlerAnalyzeFn>(dlsym(handle, "blutter_analyze"));
        if (analyze == nullptr) {
            env->ReleaseStringUTFChars(options_json, raw_options);
            dlclose(handle);
            throw_runtime(env, "Blutter runner exports neither blutter_run_fd nor blutter_analyze");
            return -1;
        }
        result = run_fler_engine(analyze, libapp_fd, result_fd, raw_options);
    }
    env->ReleaseStringUTFChars(options_json, raw_options);
    dlclose(handle);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_soreverse_mcp_blutter_NativeBlutterBridge_nativeCancel(JNIEnv*, jobject, jlong token) {
    std::lock_guard<std::mutex> lock(cancel_mutex);
    auto found = cancellations.find(token);
    if (found != cancellations.end()) {
        __atomic_store_n(found->second.get(), 1, __ATOMIC_RELEASE);
    } else {
        pending_cancellations.insert(token);
    }
}

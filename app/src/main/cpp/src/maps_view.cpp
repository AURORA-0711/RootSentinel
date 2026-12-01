// maps_view.cpp — /proc/self/maps 双视角比对（纯函数部分）
//
// v2.23.1 新增。背景见 weekly-2026-12-01-verification.md：全仓 maps
// 读取此前只有一条 raw-syscall 通道，十几个检查共用同一份数据却被
// 当作多项独立证据。这里把「同一份 maps 经第二条独立通道（libc）
// 再读一遍、归一化后比对」做成纯函数：
//   · parseMapsView  maps 文本 → 归一化集合
//   · diffMapsTexts  两份文本 → 差异（ok 标志先置 true，
//     readMapsDiff 会按真实读取结果覆盖）
// 读取（readMapsDiff）在 util.cpp 里，复用 readFile3 的 raw/libc
// 两个实现。本文件只做文本处理，不碰 IO，可在主机侧单测
// （tools/native-tests/maps_view_test.cpp）。
#include "rs_util.h"

#include "rs_str.h"

namespace rs {

namespace {

// 本文件刻意不依赖 util.cpp 的字符串助手（trim / startsWith /
// contains），保证纯函数部分能脱离 Android 运行时在主机侧单测；
// 三个小工具在本文件内自带实现，语义与 rs_util.h 的同名函数一致。
bool startsWith_(const std::string& s, const std::string& p) {
    return s.size() >= p.size() && s.compare(0, p.size(), p) == 0;
}

bool contains_(const std::string& s, const std::string& p) {
    return s.find(p) != std::string::npos;
}

std::string trim_(const std::string& s) {
    size_t b = 0, e = s.size();
    while (b < e && (s[b] == ' ' || s[b] == '\t' || s[b] == '\r' || s[b] == '\n')) ++b;
    while (e > b && (s[e - 1] == ' ' || s[e - 1] == '\t' ||
                     s[e - 1] == '\r' || s[e - 1] == '\n')) --e;
    return s.substr(b, e - b);
}

// 解析一行 maps。成功返回 true 并填 perms / path。
// 格式: start-end perms offset dev inode [pathname]
// 前 5 个字段以空格分隔（允许多空格对齐），第 6 段起是路径（可含空格）。
bool parseMapsLine(const std::string& line, std::string& perms, std::string& path) {
    size_t pos = 0;
    auto nextTok = [&line, &pos](std::string& out) -> bool {
        while (pos < line.size() && line[pos] == ' ') ++pos;
        if (pos >= line.size()) return false;
        const size_t sp = line.find(' ', pos);
        if (sp == std::string::npos) {
            out = line.substr(pos);
            pos = line.size();
            return true;
        }
        out = line.substr(pos, sp - pos);
        pos = sp + 1;
        return !out.empty();
    };

    std::string range, off, dev, ino;
    if (!nextTok(range) || !nextTok(perms) || !nextTok(off) ||
        !nextTok(dev) || !nextTok(ino)) {
        return false;
    }
    if (range.find('-') == std::string::npos) return false;

    while (pos < line.size() && line[pos] == ' ') ++pos;
    path = (pos < line.size()) ? trim_(line.substr(pos)) : "";
    return true;
}

// 线程栈：[stack] / [stack:tid] / [anon:stack_and_tls:...]。
// 随线程生灭增减，是两次读取之间最常见的正常差异，不作比对材料。
bool isStackPath(const std::string& path) {
    return startsWith_(path, RSs("[stack")) || contains_(path, RSs("stack_and_tls"));
}

}  // namespace

MapsViewData parseMapsView(const std::string& text) {
    MapsViewData v;
    size_t start = 0;
    while (start <= text.size()) {
        const size_t nl = text.find('\n', start);
        const std::string line = (nl == std::string::npos)
            ? text.substr(start)
            : text.substr(start, nl - start);
        if (!line.empty()) {
            std::string perms, path;
            if (parseMapsLine(line, perms, path)) {
                ++v.entries;
                if (startsWith_(path, "/") || startsWith_(path, RSs("memfd:"))) {
                    v.filePaths.insert(path);
                }
                if (perms.find('x') != std::string::npos && !isStackPath(path)) {
                    if (path.empty()) {
                        ++v.anonExec;
                        v.execKeys.insert(RSs("<anon>"));
                    } else {
                        v.execKeys.insert(path);
                    }
                }
            }
        }
        if (nl == std::string::npos) break;
        start = nl + 1;
    }
    return v;
}

MapsDiff diffMapsTexts(const std::string& rawText, const std::string& libcText) {
    MapsDiff d;
    d.okRaw = true;    // 纯文本比对先置 true；readMapsDiff 按真实
    d.okLibc = true;   // 读取结果覆盖
    d.raw = parseMapsView(rawText);
    d.libc = parseMapsView(libcText);
    // std::set 迭代序即字典序，样本输出稳定
    for (const auto& p : d.raw.filePaths) {
        if (!d.libc.filePaths.count(p)) d.pathsOnlyRaw.push_back(p);
    }
    for (const auto& p : d.libc.filePaths) {
        if (!d.raw.filePaths.count(p)) d.pathsOnlyLibc.push_back(p);
    }
    for (const auto& p : d.raw.execKeys) {
        if (!d.libc.execKeys.count(p)) d.execOnlyRaw.push_back(p);
    }
    for (const auto& p : d.libc.execKeys) {
        if (!d.raw.execKeys.count(p)) d.execOnlyLibc.push_back(p);
    }
    return d;
}

bool MapsDiff::material() const {
    if (!pathsOnlyRaw.empty() || !pathsOnlyLibc.empty()) return true;
    if (!execOnlyRaw.empty() || !execOnlyLibc.empty()) return true;
    int delta = raw.anonExec - libc.anonExec;
    if (delta < 0) delta = -delta;
    return delta >= 2;
}

}  // namespace rs

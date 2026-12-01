// rs_util.h — 通用工具：多视角读文件、目录、属性、字符串
#ifndef RS_UTIL_H
#define RS_UTIL_H

#include <cstdint>
#include <set>
#include <string>
#include <vector>

#include "rs_types.h"

namespace rs {

// ---------------------------------------------------------------- 三视角读文件
struct Read3 {
    bool        ok_raw     = false;
    bool        ok_libc    = false;
    bool        ok_stream  = false;
    std::string data_raw;
    std::string data_libc;
    std::string data_stream;
    bool        consistent = true;
    std::string note;

    // ---- v2.4.1 新增 ----
    /** 成功读到内容的视角数量（0~3） */
    int  readableViews = 0;
    /**
     * 是否真的完成了交叉验证（≥2 个视角都读到了内容）。
     *
     * 之前只有 consistent 一个布尔：单个视角能读时 consistent 保持默认 true，
     * 调用方就会把它当成「三个视角一致」——那只是「没比过」。
     * 需要「确认一致」语义的地方应该同时检查 crossVerified。
     */
    bool crossVerified = false;

    bool anyOk() const { return ok_raw || ok_libc || ok_stream; }
    const std::string& best() const {
        if (ok_raw) return data_raw;
        if (ok_libc) return data_libc;
        return data_stream;
    }
};

Read3 readFile3(const std::string& path, size_t maxBytes = (1u << 20));

std::string readFile(const std::string& path, size_t maxBytes = (1u << 20));
std::vector<std::string> readLines(const std::string& path, size_t maxLines = 20000);

// ---------------------------------------------------------------- maps 双视角比对
// v2.23.1：此前全仓 maps 只走一条 raw-syscall 通道（readRawImpl），
// 十几个检查共用同一份数据、却被当作多项独立证据。这里把同一份
// /proc/self/maps 再经 libc 通道读一遍，归一化成集合后比对：
//   · 文件路径集（以 '/' 开头或 memfd: 的路径）
//   · 可执行区键集（路径；匿名可执行记 "<anon>"）
// 地址、偏移、inode、行序全部丢弃；线程栈不作材料（随线程生灭增减，
// 是两次读取之间最常见的正常差异）。归一化与比对是纯函数
// （maps_view.cpp，可主机单测）；读取在 util.cpp 的 readMapsDiff，
// 复用 readFile3 的 raw / libc 两个实现。
struct MapsViewData {
    std::set<std::string> filePaths;
    std::set<std::string> execKeys;
    int    anonExec = 0;   // 匿名可执行条目数（路径为空、perms 含 x）
    size_t entries  = 0;   // 成功解析的条目数
};

struct MapsDiff {
    bool okRaw  = false;
    bool okLibc = false;
    MapsViewData raw;
    MapsViewData libc;
    std::vector<std::string> pathsOnlyRaw;
    std::vector<std::string> pathsOnlyLibc;
    std::vector<std::string> execOnlyRaw;
    std::vector<std::string> execOnlyLibc;
    /**
     * 是否存在材料差异：文件路径 / 可执行键任一侧独有，或匿名
     * 可执行条目计数差 ≥ 2（单段增减按瞬时噪声处理，口径同
     * D.MINCORE 的 ≥3 阈值思路）。
     */
    bool material() const;
};

MapsViewData parseMapsView(const std::string& text);
MapsDiff     diffMapsTexts(const std::string& rawText, const std::string& libcText);
MapsDiff     readMapsDiff(const std::string& path, size_t maxBytes = (4u << 20));

// ---------------------------------------------------------------- 存在性
bool fileExistsRaw(const std::string& path);
int  fileStateRaw(const std::string& path);   // 0 存在 / 1 ENOENT / 2 不可验
// 0 = 可访问；1 = EACCES/EPERM；2 = 其余任何错误（ENOENT 也在
// 其中，不可区分——需要精确区分不存在/不可验时用 accessErrnoRaw
// 或 fileStateRaw，不要把 2 当作「不存在」）
int  accessState(const std::string& path, int mode = 4);
// v2.22.41：带 errno 的访问探测。成功返回 0，失败返回原始 errno。
// accessState 把失败压成 1/2 两档，调用方分不清 ENOENT（真不存在）
// 与 EIO/ENOSYS（状态不明）——需要精确区分时用这个。
int  accessErrnoRaw(const std::string& path, int mode = 4);

// ---------------------------------------------------------------- 链接
std::string readLink(const std::string& path);

// ---------------------------------------------------------------- 目录
struct DirEntry {
    std::string name;
    uint8_t     type = 0;
};

std::vector<DirEntry>    listDirRaw(const std::string& path);
std::vector<std::string> listDirLibc(const std::string& path);
bool                     dirConsistent(const std::string& path,
                                       std::string* note = nullptr);

// ---------------------------------------------------------------- 属性
std::string getProp(const std::string& name);

// ---------------------------------------------------------------- 系统
size_t      pageSize();
uint64_t    nowMs();
uint64_t    nowNs();
std::string errnoName(int e);

// ---------------------------------------------------------------- 字符串
bool startsWith(const std::string& s, const std::string& p);
bool endsWith(const std::string& s, const std::string& p);
bool contains(const std::string& s, const std::string& p);
bool containsAny(const std::string& s, const std::vector<std::string>& keys);
std::string toLower(const std::string& s);
std::string trim(const std::string& s);
std::vector<std::string> split(const std::string& s, char sep);
std::string hex64(uint64_t v);
std::string join(const std::vector<std::string>& v, const std::string& sep);

// ---------------------------------------------------------------- 证据辅助
Evidence makeHit(const std::string& id, Category cat, Severity sev,
                 Confidence conf, const std::string& title,
                 const std::string& detail = "");

Evidence makePass(const std::string& id, Category cat,
                  const std::string& title);

Evidence makeUnknown(const std::string& id, Category cat, Severity sev,
                     const std::string& title, const std::string& detail = "");

void addCrossCheck(ScanReport& report, const CrossCheck& cc);

}  // namespace rs

#endif  // RS_UTIL_H
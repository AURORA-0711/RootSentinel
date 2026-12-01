// maps_view_test.cpp — maps 双视角归一化/比对纯函数的主机侧单测
//
// maps_view.cpp 只做文本处理、不碰 IO，所以可以在构建机上直接用
// 主机 g++ 编译运行（不需要 Android 运行时）：
//   g++ -std=c++20 -I app/src/main/cpp/include \
//       tools/native-tests/maps_view_test.cpp \
//       app/src/main/cpp/src/maps_view.cpp -o /tmp/maps_view_test
//   /tmp/maps_view_test
//
// 覆盖口径：
//   · 同内容不同地址/行序 → 无差异（归一化丢地址与行序）
//   · 文件路径单侧独有 → 材料差异
//   · 某路径的可执行段单侧独有（路径本身两侧都有）→ 材料差异
//   · 匿名可执行计数差 1 → 噪声；差 ≥2 → 材料差异
//   · 线程栈条目增减 → 不作材料
//   · 畸形行被忽略，不影响解析计数之外的结论
#include <cstdio>
#include <string>

#include "rs_util.h"

static int failures = 0;

#define CHECK(cond)                                                     \
    do {                                                                \
        if (!(cond)) {                                                  \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            ++failures;                                                 \
        }                                                               \
    } while (0)

using rs::diffMapsTexts;
using rs::parseMapsView;

static const char* kBase =
    "7f10000000-7f10021000 r-xp 00000000 fd:00 1001 /system/lib64/libc.so\n"
    "7f10021000-7f10025000 r--p 00021000 fd:00 1001 /system/lib64/libc.so\n"
    "7f20000000-7f20001000 r-xp 00000000 00:00 0 [vdso]\n"
    "7f30000000-7f30080000 rw-p 00000000 00:00 0 [heap]\n"
    "7f40000000-7f40021000 r-xp 00000000 00:05 4242 /memfd:jit-cache (deleted)\n"
    "7f50000000-7f50001000 r-xp 00000000 00:00 0\n";

int main() {
    // 1) 完全相同 → 无差异
    {
        auto d = diffMapsTexts(kBase, kBase);
        CHECK(d.okRaw && d.okLibc);
        CHECK(!d.material());
        CHECK(d.pathsOnlyRaw.empty() && d.pathsOnlyLibc.empty());
        CHECK(d.execOnlyRaw.empty() && d.execOnlyLibc.empty());
        CHECK(d.raw.entries == 6);
        CHECK(d.raw.anonExec == 1);
    }

    // 2) 地址全变 + 行序打乱 → 仍无差异（归一化丢地址与行序）
    {
        const char* shuffled =
            "7aaa000000-7aaa001000 r-xp 00000000 00:00 0\n"
            "7bbb000000-7bbb021000 r-xp 00000000 00:05 9999 /memfd:jit-cache (deleted)\n"
            "7ccc000000-7ccc080000 rw-p 00000000 00:00 0 [heap]\n"
            "7ddd000000-7ddd001000 r-xp 00000000 00:00 0 [vdso]\n"
            "7eee021000-7eee025000 r--p 00021000 fd:00 777 /system/lib64/libc.so\n"
            "7eee000000-7eee021000 r-xp 00000000 fd:00 777 /system/lib64/libc.so\n";
        auto d = diffMapsTexts(kBase, shuffled);
        CHECK(!d.material());
    }

    // 3) 一个 .so 只在 raw 视角出现（libc 视角被过滤）→ 材料差异
    {
        std::string filtered = kBase;
        const std::string extra =
            "7f60000000-7f60021000 r-xp 00000000 fd:00 2002 /data/app/libhidden.so\n";
        auto d = diffMapsTexts(kBase + extra, kBase);
        CHECK(d.material());
        CHECK(d.pathsOnlyRaw.size() == 1);
        CHECK(d.pathsOnlyRaw[0] == "/data/app/libhidden.so");
        CHECK(d.execOnlyRaw.size() == 1);
    }

    // 4) 路径两侧都有，但可执行段只在一侧 → exec 键差异，材料差异
    {
        const char* noExec =
            "7f10000000-7f10021000 r--p 00000000 fd:00 1001 /system/lib64/libc.so\n"
            "7f10021000-7f10025000 r--p 00021000 fd:00 1001 /system/lib64/libc.so\n"
            "7f20000000-7f20001000 r-xp 00000000 00:00 0 [vdso]\n"
            "7f30000000-7f30080000 rw-p 00000000 00:00 0 [heap]\n"
            "7f40000000-7f40021000 r-xp 00000000 00:05 4242 /memfd:jit-cache (deleted)\n"
            "7f50000000-7f50001000 r-xp 00000000 00:00 0\n";
        auto d = diffMapsTexts(kBase, noExec);
        CHECK(d.material());
        CHECK(d.pathsOnlyRaw.empty() && d.pathsOnlyLibc.empty());
        CHECK(d.execOnlyRaw.size() == 1);
        CHECK(d.execOnlyRaw[0] == "/system/lib64/libc.so");
    }

    // 5) 匿名可执行计数差 1 → 噪声，不算材料差异
    {
        const std::string oneMore = std::string(kBase) +
            "7f51000000-7f51001000 r-xp 00000000 00:00 0\n";
        auto d = diffMapsTexts(kBase, oneMore);
        CHECK(d.raw.anonExec == 1 && d.libc.anonExec == 2);
        CHECK(!d.material());
    }

    // 6) 匿名可执行计数差 2 → 材料差异
    {
        const std::string twoMore = std::string(kBase) +
            "7f51000000-7f51001000 r-xp 00000000 00:00 0\n"
            "7f52000000-7f52001000 r-xp 00000000 00:00 0\n";
        auto d = diffMapsTexts(kBase, twoMore);
        CHECK(d.material());
    }

    // 7) 线程栈条目单侧独有 → 不作材料
    {
        const std::string withStack = std::string(kBase) +
            "7f60000000-7f60021000 rw-p 00000000 00:00 0 [stack:1234]\n"
            "7f61000000-7f61021000 r-xp 00000000 00:00 0 [anon:stack_and_tls:1234]\n";
        auto d = diffMapsTexts(kBase, withStack);
        CHECK(!d.material());
    }

    // 8) 畸形行被忽略
    {
        auto v = parseMapsView("garbage line\n\n7f1-7f2 r-xp 0 00:00 0 /a.so\nshort\n");
        CHECK(v.entries == 1);
        CHECK(v.filePaths.count("/a.so") == 1);
    }

    // 9) 空文本 → 0 条目（调用方据此判 UNKNOWN）
    {
        auto v = parseMapsView("");
        CHECK(v.entries == 0);
    }

    if (failures == 0) {
        std::printf("maps_view_test: ALL PASS\n");
        return 0;
    }
    std::printf("maps_view_test: %d FAILURES\n", failures);
    return 1;
}

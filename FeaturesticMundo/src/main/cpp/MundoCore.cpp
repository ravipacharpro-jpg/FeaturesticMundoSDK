#include <jni.h>
#include <string>
#include <vector>
#include <atomic>
#include <thread>
#include <cstring>
#include <cstdlib>
#include <cstdio>
#include <cstdarg>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <android/dlext.h>
#include <link.h>
#include <elf.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <errno.h>
#include <dirent.h>
#include <signal.h>
#include <pthread.h>
#include <time.h>
#include <cstdint>
#include <chrono>
#include <android/log.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <openssl/x509.h>

#define TAG "MundoEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifndef __NR_memfd_create
#if defined(__aarch64__)
#define __NR_memfd_create 279
#elif defined(__arm__)
#define __NR_memfd_create 385
#endif
#endif
#ifndef __NR_getrandom
#define __NR_getrandom 318
#endif

static long long nowMs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

// The virtualized game process has no usable /dev/urandom, so C++ plugins that
// call std::random_device throw and abort. Hand them a kernel-seeded memfd
// instead; each open gets its own file offset.
static bool isRandomPath(const char *p) {
    return p && (strcmp(p, "/dev/urandom") == 0 || strcmp(p, "/dev/random") == 0
                 || strcmp(p, "/dev/arandom") == 0);
}

static int makeRandomFd() {
    unsigned char buf[4096];
    size_t filled = 0;
    while (filled < sizeof(buf)) {
        ssize_t n = syscall(__NR_getrandom, buf + filled, sizeof(buf) - filled, 0);
        if (n > 0) { filled += (size_t)n; continue; }
        if (n < 0 && errno == EINTR) continue;
        break;
    }
    if (filled == 0) {
        struct timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        uint64_t seed = ((uint64_t)ts.tv_sec << 32) ^ (uint64_t)ts.tv_nsec
                        ^ (uintptr_t)buf ^ (uintptr_t)&ts;
        for (size_t i = 0; i < sizeof(buf); ++i) {
            seed = seed * 6364136223846793005ULL + 1442695040888963407ULL;
            buf[i] = (unsigned char)(seed >> 33);
        }
        filled = sizeof(buf);
    }
    int fd = static_cast<int>(syscall(__NR_memfd_create, "mundo_urandom", 1U));
    if (fd < 0) return -1;
    if (write(fd, buf, filled) != (ssize_t)filled) { close(fd); return -1; }
    lseek(fd, 0, SEEK_SET);
    return fd;
}

static std::string gHostPkg;
static std::string gActivePkg;
static std::string gSandboxDataDir;
static std::string gHostObbDir;
static std::atomic<bool> gStreamproofEnabled{false};
static std::atomic<bool> gVfsHooked{false};

static std::string jstrToStr(JNIEnv *env, jstring jstr) {
    if (!jstr) return "";
    const char *chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return "";
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

// ---------------------------------------------------------------------------
// VFS Path Redirector
// ---------------------------------------------------------------------------
static std::string redirectPath(const char *path) {
    if (!path || gActivePkg.empty() || gSandboxDataDir.empty()) return "";
    std::string p(path);

    std::string dataPrefix1 = "/data/data/" + gActivePkg;
    std::string dataPrefix2 = "/data/user/0/" + gActivePkg;

    if (p.rfind(dataPrefix1, 0) == 0) {
        return gSandboxDataDir + p.substr(dataPrefix1.length());
    }
    if (p.rfind(dataPrefix2, 0) == 0) {
        return gSandboxDataDir + p.substr(dataPrefix2.length());
    }

    if (!gHostPkg.empty()) {
        std::string obb1 = "/storage/emulated/0/Android/obb/" + gActivePkg;
        std::string obb2 = "/sdcard/Android/obb/" + gActivePkg;
        if (p.rfind(obb1, 0) == 0) {
            std::string hostObb = "/storage/emulated/0/Android/obb/" + gHostPkg + p.substr(obb1.length());
            if (syscall(__NR_faccessat, AT_FDCWD, path, R_OK, 0) != 0 &&
                syscall(__NR_faccessat, AT_FDCWD, hostObb.c_str(), F_OK, 0) == 0) {
                return hostObb;
            }
        } else if (p.rfind(obb2, 0) == 0) {
            std::string hostObb = "/sdcard/Android/obb/" + gHostPkg + p.substr(obb2.length());
            if (syscall(__NR_faccessat, AT_FDCWD, path, R_OK, 0) != 0 &&
                syscall(__NR_faccessat, AT_FDCWD, hostObb.c_str(), F_OK, 0) == 0) {
                return hostObb;
            }
        }
        std::string extData1 = "/storage/emulated/0/Android/data/" + gActivePkg;
        std::string extData2 = "/sdcard/Android/data/" + gActivePkg;
        if (p.rfind(extData1, 0) == 0) {
            return "/storage/emulated/0/Android/data/" + gHostPkg + p.substr(extData1.length());
        }
        if (p.rfind(extData2, 0) == 0) {
            return "/sdcard/Android/data/" + gHostPkg + p.substr(extData2.length());
        }
    }
    return "";
}

static int (*orig_openat)(int dirfd, const char *pathname, int flags, ...) = nullptr;
static int (*orig_openat_2)(int dirfd, const char *pathname, int flags) = nullptr;
static int (*orig_open)(const char *pathname, int flags, ...) = nullptr;
static int (*orig_open_2)(const char *pathname, int flags) = nullptr;
static int (*orig_access)(const char *pathname, int mode) = nullptr;
static int (*orig_faccessat)(int dirfd, const char *pathname, int mode, int flags) = nullptr;
static int (*orig_stat)(const char *pathname, struct stat *statbuf) = nullptr;
static int (*orig_lstat)(const char *pathname, struct stat *statbuf) = nullptr;
static int (*orig_fstatat)(int dirfd, const char *pathname, struct stat *statbuf, int flags) = nullptr;
static int (*orig_mkdir)(const char *pathname, mode_t mode) = nullptr;
static int (*orig_mkdirat)(int dirfd, const char *pathname, mode_t mode) = nullptr;
static int (*orig_unlink)(const char *pathname) = nullptr;
static int (*orig_unlinkat)(int dirfd, const char *pathname, int flags) = nullptr;
static int (*orig_rename)(const char *oldpath, const char *newpath) = nullptr;
static int (*orig_renameat)(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) = nullptr;
static FILE *(*orig_fopen)(const char *pathname, const char *mode) = nullptr;
static DIR *(*orig_opendir)(const char *name) = nullptr;
static int (*orig_remove)(const char *pathname) = nullptr;
static int (*orig_rmdir)(const char *pathname) = nullptr;
static int (*orig_statfs)(const char *path, struct statfs *buf) = nullptr;
static int (*orig_statfs64)(const char *path, struct statfs64 *buf) = nullptr;
static int (*orig_statvfs)(const char *path, struct statvfs *buf) = nullptr;
static int (*orig_statvfs64)(const char *path, struct statvfs64 *buf) = nullptr;
static void *(*orig_dlopen)(const char *filename, int flags) = nullptr;
static void *(*orig_android_dlopen_ext)(const char *filename, int flags, const void *extinfo) = nullptr;

static int phdrPltCallback(struct dl_phdr_info *info, size_t, void *);
static int mundoAnogsCrashFixCallback(struct dl_phdr_info *info, size_t, void *);
static void runThrottledSdkHookPass();

static int hook_openat(int dirfd, const char *pathname, int flags, ...) {
    if (isRandomPath(pathname)) {
        int rfd = makeRandomFd();
        if (rfd >= 0) return rfd;
    }
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_openat) {
        return (flags & (O_CREAT | O_TMPFILE))
               ? orig_openat(dirfd, target, flags, mode)
               : orig_openat(dirfd, target, flags);
    }
    return static_cast<int>(syscall(__NR_openat, dirfd, target, flags, mode));
}

static int hook_openat_2(int dirfd, const char *pathname, int flags) {
    if (isRandomPath(pathname)) {
        int rfd = makeRandomFd();
        if (rfd >= 0) return rfd;
    }
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_openat_2) return orig_openat_2(dirfd, target, flags);
    return static_cast<int>(syscall(__NR_openat, dirfd, target, flags, 0));
}

static int hook_open(const char *pathname, int flags, ...) {
    if (isRandomPath(pathname)) {
        int rfd = makeRandomFd();
        if (rfd >= 0) return rfd;
    }
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_open) {
        return (flags & (O_CREAT | O_TMPFILE))
               ? orig_open(target, flags, mode)
               : orig_open(target, flags);
    }
    return static_cast<int>(syscall(__NR_openat, AT_FDCWD, target, flags, mode));
}

static int hook_open_2(const char *pathname, int flags) {
    if (isRandomPath(pathname)) {
        int rfd = makeRandomFd();
        if (rfd >= 0) return rfd;
    }
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_open_2) return orig_open_2(target, flags);
    return static_cast<int>(syscall(__NR_openat, AT_FDCWD, target, flags, 0));
}

static int hook_access(const char *pathname, int mode) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_access) return orig_access(target, mode);
    return static_cast<int>(syscall(__NR_faccessat, AT_FDCWD, target, mode, 0));
}

static int hook_faccessat(int dirfd, const char *pathname, int mode, int flags) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_faccessat) return orig_faccessat(dirfd, target, mode, flags);
    return static_cast<int>(syscall(__NR_faccessat, dirfd, target, mode, flags));
}

static int hook_stat(const char *pathname, struct stat *statbuf) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_stat) return orig_stat(target, statbuf);
    return static_cast<int>(syscall(__NR_newfstatat, AT_FDCWD, target, statbuf, 0));
}

static int hook_lstat(const char *pathname, struct stat *statbuf) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_lstat) return orig_lstat(target, statbuf);
    return static_cast<int>(syscall(__NR_newfstatat, AT_FDCWD, target, statbuf, AT_SYMLINK_NOFOLLOW));
}

static int hook_fstatat(int dirfd, const char *pathname, struct stat *statbuf, int flags) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_fstatat) return orig_fstatat(dirfd, target, statbuf, flags);
    return static_cast<int>(syscall(__NR_newfstatat, dirfd, target, statbuf, flags));
}

static int hook_mkdir(const char *pathname, mode_t mode) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_mkdir) return orig_mkdir(target, mode);
    return static_cast<int>(syscall(__NR_mkdirat, AT_FDCWD, target, mode));
}

static int hook_mkdirat(int dirfd, const char *pathname, mode_t mode) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_mkdirat) return orig_mkdirat(dirfd, target, mode);
    return static_cast<int>(syscall(__NR_mkdirat, dirfd, target, mode));
}

static int hook_unlink(const char *pathname) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_unlink) return orig_unlink(target);
    return static_cast<int>(syscall(__NR_unlinkat, AT_FDCWD, target, 0));
}

static int hook_unlinkat(int dirfd, const char *pathname, int flags) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_unlinkat) return orig_unlinkat(dirfd, target, flags);
    return static_cast<int>(syscall(__NR_unlinkat, dirfd, target, flags));
}

static int hook_rename(const char *oldpath, const char *newpath) {
    std::string rOld = redirectPath(oldpath);
    std::string rNew = redirectPath(newpath);
    const char *tOld = rOld.empty() ? oldpath : rOld.c_str();
    const char *tNew = rNew.empty() ? newpath : rNew.c_str();
    if (orig_rename) return orig_rename(tOld, tNew);
    return static_cast<int>(syscall(__NR_renameat2, AT_FDCWD, tOld, AT_FDCWD, tNew, 0));
}

static int hook_renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    std::string rOld = redirectPath(oldpath);
    std::string rNew = redirectPath(newpath);
    const char *tOld = rOld.empty() ? oldpath : rOld.c_str();
    const char *tNew = rNew.empty() ? newpath : rNew.c_str();
    if (orig_renameat) return orig_renameat(olddirfd, tOld, newdirfd, tNew);
    return static_cast<int>(syscall(__NR_renameat2, olddirfd, tOld, newdirfd, tNew, 0));
}

static FILE *hook_fopen(const char *pathname, const char *mode) {
    if (isRandomPath(pathname)) {
        int rfd = makeRandomFd();
        if (rfd >= 0) {
            FILE *f = fdopen(rfd, "rb");
            if (f) return f;
            close(rfd);
        }
    }
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_fopen) return orig_fopen(target, mode);
    return fopen(target, mode);
}

static DIR *hook_opendir(const char *name) {
    std::string redir = redirectPath(name);
    const char *target = redir.empty() ? name : redir.c_str();
    if (orig_opendir) return orig_opendir(target);
    return opendir(target);
}

static int hook_remove(const char *pathname) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_remove) return orig_remove(target);
    return remove(target);
}

static int hook_rmdir(const char *pathname) {
    std::string redir = redirectPath(pathname);
    const char *target = redir.empty() ? pathname : redir.c_str();
    if (orig_rmdir) return orig_rmdir(target);
    return rmdir(target);
}

static int hook_statfs(const char *path, struct statfs *buf) {
    std::string redir = redirectPath(path);
    const char *target = redir.empty() ? path : redir.c_str();
    int rc = orig_statfs ? orig_statfs(target, buf) : statfs(target, buf);
    if (rc != 0 && !redir.empty() && buf) {
        rc = orig_statfs ? orig_statfs("/storage/emulated/0", buf) : statfs("/storage/emulated/0", buf);
    }
    return rc;
}

static int hook_statfs64(const char *path, struct statfs64 *buf) {
    std::string redir = redirectPath(path);
    const char *target = redir.empty() ? path : redir.c_str();
    int rc = orig_statfs64 ? orig_statfs64(target, buf) : statfs64(target, buf);
    if (rc != 0 && !redir.empty() && buf) {
        rc = orig_statfs64 ? orig_statfs64("/storage/emulated/0", buf) : statfs64("/storage/emulated/0", buf);
    }
    return rc;
}

static int hook_statvfs(const char *path, struct statvfs *buf) {
    std::string redir = redirectPath(path);
    const char *target = redir.empty() ? path : redir.c_str();
    int rc = orig_statvfs ? orig_statvfs(target, buf) : statvfs(target, buf);
    if (rc != 0 && !redir.empty() && buf) {
        rc = orig_statvfs ? orig_statvfs("/storage/emulated/0", buf) : statvfs("/storage/emulated/0", buf);
    }
    return rc;
}

static int hook_statvfs64(const char *path, struct statvfs64 *buf) {
    std::string redir = redirectPath(path);
    const char *target = redir.empty() ? path : redir.c_str();
    int rc = orig_statvfs64 ? orig_statvfs64(target, buf) : statvfs64(target, buf);
    if (rc != 0 && !redir.empty() && buf) {
        rc = orig_statvfs64 ? orig_statvfs64("/storage/emulated/0", buf) : statvfs64("/storage/emulated/0", buf);
    }
    return rc;
}

struct MundoModulePathCtx {
    const char *wanted;
    std::string *out;
};

static int collectModulePath(struct dl_phdr_info *info, size_t, void *data) {
    MundoModulePathCtx *ctx = reinterpret_cast<MundoModulePathCtx *>(data);
    if (info == nullptr || info->dlpi_name == nullptr || ctx == nullptr || !ctx->out->empty()) return 0;
    std::string path(info->dlpi_name);
    size_t slash = path.find_last_of('/');
    std::string base = (slash == std::string::npos) ? path : path.substr(slash + 1);
    if (base == ctx->wanted) {
        *ctx->out = path;
        return 1;
    }
    return 0;
}

/** Find the full mapped path of an already-loaded library by basename. */
static std::string findLoadedModulePath(const char *basename) {
    if (basename == nullptr || basename[0] == '\0' || strchr(basename, '/') != nullptr) return "";
    std::string out;
    MundoModulePathCtx ctx{basename, &out};
    dl_iterate_phdr(collectModulePath, &ctx);
    return out;
}

static void *hook_dlopen(const char *filename, int flags) {
    void *h = orig_dlopen ? orig_dlopen(filename, flags) : dlopen(filename, flags);
    if (!h && filename != nullptr) {
        // Plugins often ask for "libUE4.so" / "libanogs.so" by basename from a
        // different linker namespace. Retry with the real mapped path.
        std::string full = findLoadedModulePath(filename);
        if (!full.empty()) {
            LOGI("MundoDl: resolved %s -> %s", filename, full.c_str());
            h = orig_dlopen ? orig_dlopen(full.c_str(), flags) : dlopen(full.c_str(), flags);
        }
    }
    if (h) {
        runThrottledSdkHookPass();
    }
    return h;
}

static void *hook_android_dlopen_ext(const char *filename, int flags, const void *extinfo) {
    if (!orig_android_dlopen_ext) {
        orig_android_dlopen_ext = reinterpret_cast<void *(*)(const char *, int, const void *)>(
                dlsym(RTLD_NEXT, "android_dlopen_ext"));
    }
    void *h = orig_android_dlopen_ext
              ? orig_android_dlopen_ext(filename, flags, extinfo)
              : dlopen(filename, flags);
    if (!h && filename != nullptr) {
        std::string full = findLoadedModulePath(filename);
        if (!full.empty()) {
            LOGI("MundoDl: resolved %s -> %s", filename, full.c_str());
            h = orig_android_dlopen_ext
                ? orig_android_dlopen_ext(full.c_str(), flags, extinfo)
                : dlopen(full.c_str(), flags);
        }
    }
    if (h) {
        runThrottledSdkHookPass();
    }
    return h;
}

// ---------------------------------------------------------------------------
// Self-contained ARM64 ELF64 GOT/PLT Hook Engine
// ---------------------------------------------------------------------------
struct PltHookEntry {
    const char *symName;
    void *newFunc;
    void **origOut;
};

static void patchDynamicRelocs(ElfW(Addr) loadBias, const ElfW(Rela) *relas, size_t count,
                               const ElfW(Sym) *symtab, const char *strtab,
                               const PltHookEntry *entries, size_t entryCount, long pageSize) {
    if (!relas || !symtab || !strtab) return;
    for (size_t i = 0; i < count; ++i) {
        const ElfW(Rela) &r = relas[i];
        uint32_t symIdx = ELF64_R_SYM(r.r_info);
        if (symIdx == 0) continue;
        const char *name = strtab + symtab[symIdx].st_name;
        if (!name) continue;
        for (size_t k = 0; k < entryCount; ++k) {
            if (strcmp(name, entries[k].symName) == 0) {
                void **gotSlot = reinterpret_cast<void **>(loadBias + r.r_offset);
                if (*gotSlot == entries[k].newFunc) continue;
                uintptr_t pageStart = reinterpret_cast<uintptr_t>(gotSlot) & ~(static_cast<uintptr_t>(pageSize) - 1);
                if (mprotect(reinterpret_cast<void *>(pageStart), static_cast<size_t>(pageSize), PROT_READ | PROT_WRITE) == 0) {
                    if (entries[k].origOut && !(*entries[k].origOut)) {
                        *entries[k].origOut = *gotSlot;
                    }
                    *gotSlot = entries[k].newFunc;
                    __builtin___clear_cache(reinterpret_cast<char *>(gotSlot),
                                            reinterpret_cast<char *>(gotSlot) + sizeof(void *));
                    mprotect(reinterpret_cast<void *>(pageStart), static_cast<size_t>(pageSize), PROT_READ);
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Self-kill guard: the plugin/anti-cheat calls kill/tgkill(SIGSEGV) on its own
// thread when it detects the virtualized environment. Neutralise those calls.
// ---------------------------------------------------------------------------
static int (*sOrigKill)(pid_t, int) = nullptr;
static int (*sOrigTgkill)(pid_t, pid_t, int) = nullptr;
static int (*sOrigRaise)(int) = nullptr;
static int (*sOrigPthreadKill)(pthread_t, int) = nullptr;
static long (*sOrigSyscall)(long, ...) = nullptr;
static std::atomic<bool> sProcessFnsReady{false};

static void initMundoProcessFns() {
    if (sProcessFnsReady.exchange(true)) return;
    sOrigKill = reinterpret_cast<int (*)(pid_t, int)>(dlsym(RTLD_DEFAULT, "kill"));
    sOrigTgkill = reinterpret_cast<int (*)(pid_t, pid_t, int)>(dlsym(RTLD_DEFAULT, "tgkill"));
    sOrigRaise = reinterpret_cast<int (*)(int)>(dlsym(RTLD_DEFAULT, "raise"));
    sOrigPthreadKill = reinterpret_cast<int (*)(pthread_t, int)>(dlsym(RTLD_DEFAULT, "pthread_kill"));
    sOrigSyscall = reinterpret_cast<long (*)(long, ...)>(dlsym(RTLD_DEFAULT, "syscall"));
}

static bool isFatalSelfSignal(int sig) {
    return sig == SIGSEGV || sig == SIGBUS || sig == SIGABRT || sig == SIGKILL ||
           sig == SIGSYS || sig == SIGILL || sig == SIGTERM || sig == SIGQUIT;
}

static int mundoSafeKill(pid_t pid, int sig) {
    initMundoProcessFns();
    if (isFatalSelfSignal(sig) && (pid == getpid() || pid == 0 || pid == -1)) {
        LOGI("MundoGuard: suppressed kill(pid=%d, sig=%d)", static_cast<int>(pid), sig);
        return 0;
    }
    return sOrigKill ? sOrigKill(pid, sig) : 0;
}

static int mundoSafeTgkill(pid_t tgid, pid_t tid, int sig) {
    initMundoProcessFns();
    if (isFatalSelfSignal(sig) && (tgid == getpid() || tgid == 0 || tgid == -1)) {
        LOGI("MundoGuard: suppressed tgkill(tgid=%d, tid=%d, sig=%d)",
             static_cast<int>(tgid), static_cast<int>(tid), sig);
        return 0;
    }
    return sOrigTgkill ? sOrigTgkill(tgid, tid, sig) : 0;
}

static int mundoSafeTkill(pid_t tid, int sig) {
    return mundoSafeTgkill(getpid(), tid, sig);
}

static int mundoSafeRaise(int sig) {
    initMundoProcessFns();
    if (isFatalSelfSignal(sig)) {
        LOGI("MundoGuard: suppressed raise(sig=%d)", sig);
        return 0;
    }
    return sOrigRaise ? sOrigRaise(sig) : 0;
}

static int mundoSafePthreadKill(pthread_t thread, int sig) {
    initMundoProcessFns();
    if (isFatalSelfSignal(sig)) {
        LOGI("MundoGuard: suppressed pthread_kill(sig=%d)", sig);
        return 0;
    }
    return sOrigPthreadKill ? sOrigPthreadKill(thread, sig) : 0;
}

static void mundoSafeAbort() {
    LOGI("MundoGuard: suppressed abort()");
    pthread_exit(nullptr);
}

static long mundoSafeSyscall(long number, long a1, long a2, long a3, long a4, long a5, long a6) {
    initMundoProcessFns();
#if defined(__aarch64__)
    if (number == __NR_kill) return mundoSafeKill(static_cast<pid_t>(a1), static_cast<int>(a2));
    if (number == __NR_tgkill) return mundoSafeTgkill(static_cast<pid_t>(a1), static_cast<pid_t>(a2), static_cast<int>(a3));
    if (number == __NR_tkill) return mundoSafeTgkill(getpid(), static_cast<pid_t>(a1), static_cast<int>(a2));
#endif
    return ::syscall(number, a1, a2, a3, a4, a5, a6);
}

// ---------------------------------------------------------------------------
// Scoped HeapGuard (ported from BoxCore): prevents jemalloc abort on
// unallocated frees inside libanogs/libtersafe (never touches UE4/system).
// ---------------------------------------------------------------------------
static void (*sRealLibcFree)(void *) = nullptr;
static std::atomic<int> sSuppressedFreeCount{0};

static inline uintptr_t untagMundoPtr(const void *p) {
#if defined(__LP64__)
    return reinterpret_cast<uintptr_t>(p) & UINT64_C(0x00FFFFFFFFFFFFFF);
#else
    return reinterpret_cast<uintptr_t>(p);
#endif
}

static void mundoSafeFree(void *ptr) {
    if (ptr == nullptr) return;
#if defined(__LP64__)
    uintptr_t uptr = untagMundoPtr(ptr);
    if (uptr < 0x10000ULL || uptr >= UINT64_C(0x0001000000000000)) return;

    uintptr_t chunk = uptr & ~uintptr_t(0x1FFFFF);
    size_t pageind = (uptr - chunk) >> 12;
    if (pageind >= 13 && pageind < 512) {
        uintptr_t arenaPtr = untagMundoPtr(*reinterpret_cast<void *const volatile *>(chunk));
        if (arenaPtr >= 0x10000ULL && arenaPtr < UINT64_C(0x0001000000000000) && (arenaPtr & 0x7ULL) == 0) {
            uintptr_t mapSlot = chunk + 0x78 + (pageind - 13) * sizeof(size_t);
            size_t mapbits = *reinterpret_cast<const volatile size_t *>(mapSlot);
            if ((mapbits & 0x1ULL) == 0) {
                int cnt = ++sSuppressedFreeCount;
                if (cnt <= 16) {
                    LOGI("HeapGuard: suppressed unallocated jemalloc free(%p) [count=%d]", ptr, cnt);
                }
                return;
            }
        }
    }
#endif
    if (!sRealLibcFree) {
        sRealLibcFree = reinterpret_cast<void (*)(void *)>(dlsym(RTLD_DEFAULT, "free"));
    }
    if (sRealLibcFree) sRealLibcFree(ptr);
    else free(ptr);
}

static void mundoSafeDeleteSized(void *ptr, size_t) {
    mundoSafeFree(ptr);
}

static pthread_mutex_t sHookedGotMutex = PTHREAD_MUTEX_INITIALIZER;
static std::vector<uintptr_t> sHookedGotBases;

static bool shouldSkipSystemLib(const char *name) {
    if (!name || !name[0]) return true;
    if (strncmp(name, "/system/", 8) == 0 ||
        strncmp(name, "/vendor/", 8) == 0 ||
        strncmp(name, "/apex/", 6) == 0 ||
        strncmp(name, "/odm/", 5) == 0) {
        return true;
    }
    static const char *kSkipNames[] = {
        "libMundoEngine.so", "libc.so", "libm.so", "libdl.so", "linker",
        "libart.so", "libandroid_runtime.so", "libGLES", "libvulkan",
        "libhwui.so", "libskia.so", "libc++", "libcrypto", "libssl"
    };
    for (const char *skip : kSkipNames) {
        if (strstr(name, skip) != nullptr) return true;
    }
    return false;
}

static int phdrPltCallback(struct dl_phdr_info *info, size_t, void *) {
    if (!info || !info->dlpi_name) return 0;
    if (shouldSkipSystemLib(info->dlpi_name)) return 0;

    uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);
    pthread_mutex_lock(&sHookedGotMutex);
    for (uintptr_t b : sHookedGotBases) {
        if (b == base) {
            pthread_mutex_unlock(&sHookedGotMutex);
            return 0;
        }
    }
    sHookedGotBases.push_back(base);
    pthread_mutex_unlock(&sHookedGotMutex);

    const ElfW(Dyn) *dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const ElfW(Sym) *symtab = nullptr;
    const char *strtab = nullptr;
    const ElfW(Rela) *jmprel = nullptr;
    const ElfW(Rela) *rela = nullptr;
    size_t pltRelSz = 0;
    size_t relaSz = 0;
    bool isRela = true;

    for (; dyn->d_tag != DT_NULL; ++dyn) {
        switch (dyn->d_tag) {
            case DT_SYMTAB: symtab = reinterpret_cast<const ElfW(Sym) *>(info->dlpi_addr + dyn->d_un.d_ptr); break;
            case DT_STRTAB: strtab = reinterpret_cast<const char *>(info->dlpi_addr + dyn->d_un.d_ptr); break;
            case DT_JMPREL: jmprel = reinterpret_cast<const ElfW(Rela) *>(info->dlpi_addr + dyn->d_un.d_ptr); break;
            case DT_PLTRELSZ: pltRelSz = dyn->d_un.d_val; break;
            case DT_PLTREL: isRela = (dyn->d_un.d_val == DT_RELA); break;
            case DT_RELA: rela = reinterpret_cast<const ElfW(Rela) *>(info->dlpi_addr + dyn->d_un.d_ptr); break;
            case DT_RELASZ: relaSz = dyn->d_un.d_val; break;
            default: break;
        }
    }

    if (!symtab || !strtab || !isRela) return 0;

    PltHookEntry hooks[] = {
        {"openat", reinterpret_cast<void *>(hook_openat), reinterpret_cast<void **>(&orig_openat)},
        {"openat64", reinterpret_cast<void *>(hook_openat), reinterpret_cast<void **>(&orig_openat)},
        {"__openat_2", reinterpret_cast<void *>(hook_openat_2), reinterpret_cast<void **>(&orig_openat_2)},
        {"open", reinterpret_cast<void *>(hook_open), reinterpret_cast<void **>(&orig_open)},
        {"open64", reinterpret_cast<void *>(hook_open), reinterpret_cast<void **>(&orig_open)},
        {"__open_2", reinterpret_cast<void *>(hook_open_2), reinterpret_cast<void **>(&orig_open_2)},
        {"access", reinterpret_cast<void *>(hook_access), reinterpret_cast<void **>(&orig_access)},
        {"faccessat", reinterpret_cast<void *>(hook_faccessat), reinterpret_cast<void **>(&orig_faccessat)},
        {"stat", reinterpret_cast<void *>(hook_stat), reinterpret_cast<void **>(&orig_stat)},
        {"stat64", reinterpret_cast<void *>(hook_stat), reinterpret_cast<void **>(&orig_stat)},
        {"lstat", reinterpret_cast<void *>(hook_lstat), reinterpret_cast<void **>(&orig_lstat)},
        {"lstat64", reinterpret_cast<void *>(hook_lstat), reinterpret_cast<void **>(&orig_lstat)},
        {"fstatat", reinterpret_cast<void *>(hook_fstatat), reinterpret_cast<void **>(&orig_fstatat)},
        {"fstatat64", reinterpret_cast<void *>(hook_fstatat), reinterpret_cast<void **>(&orig_fstatat)},
        {"mkdir", reinterpret_cast<void *>(hook_mkdir), reinterpret_cast<void **>(&orig_mkdir)},
        {"mkdirat", reinterpret_cast<void *>(hook_mkdirat), reinterpret_cast<void **>(&orig_mkdirat)},
        {"unlink", reinterpret_cast<void *>(hook_unlink), reinterpret_cast<void **>(&orig_unlink)},
        {"unlinkat", reinterpret_cast<void *>(hook_unlinkat), reinterpret_cast<void **>(&orig_unlinkat)},
        {"rename", reinterpret_cast<void *>(hook_rename), reinterpret_cast<void **>(&orig_rename)},
        {"renameat", reinterpret_cast<void *>(hook_renameat), reinterpret_cast<void **>(&orig_renameat)},
        {"fopen", reinterpret_cast<void *>(hook_fopen), reinterpret_cast<void **>(&orig_fopen)},
        {"fopen64", reinterpret_cast<void *>(hook_fopen), reinterpret_cast<void **>(&orig_fopen)},
        {"opendir", reinterpret_cast<void *>(hook_opendir), reinterpret_cast<void **>(&orig_opendir)},
        {"remove", reinterpret_cast<void *>(hook_remove), reinterpret_cast<void **>(&orig_remove)},
        {"rmdir", reinterpret_cast<void *>(hook_rmdir), reinterpret_cast<void **>(&orig_rmdir)},
        {"statfs", reinterpret_cast<void *>(hook_statfs), reinterpret_cast<void **>(&orig_statfs)},
        {"statfs64", reinterpret_cast<void *>(hook_statfs64), reinterpret_cast<void **>(&orig_statfs64)},
        {"statvfs", reinterpret_cast<void *>(hook_statvfs), reinterpret_cast<void **>(&orig_statvfs)},
        {"statvfs64", reinterpret_cast<void *>(hook_statvfs64), reinterpret_cast<void **>(&orig_statvfs64)},
        {"dlopen", reinterpret_cast<void *>(hook_dlopen), reinterpret_cast<void **>(&orig_dlopen)},
        {"android_dlopen_ext", reinterpret_cast<void *>(hook_android_dlopen_ext), reinterpret_cast<void **>(&orig_android_dlopen_ext)},
        {"kill", reinterpret_cast<void *>(mundoSafeKill), reinterpret_cast<void **>(&sOrigKill)},
        {"tgkill", reinterpret_cast<void *>(mundoSafeTgkill), reinterpret_cast<void **>(&sOrigTgkill)},
        {"tkill", reinterpret_cast<void *>(mundoSafeTkill), nullptr},
        {"raise", reinterpret_cast<void *>(mundoSafeRaise), reinterpret_cast<void **>(&sOrigRaise)},
        {"pthread_kill", reinterpret_cast<void *>(mundoSafePthreadKill), reinterpret_cast<void **>(&sOrigPthreadKill)},
        {"abort", reinterpret_cast<void *>(mundoSafeAbort), nullptr},
        {"syscall", reinterpret_cast<void *>(mundoSafeSyscall), reinterpret_cast<void **>(&sOrigSyscall)}
        // NOTE: do NOT hook dl_iterate_phdr globally here. xdl-based plugins
        // need the real one to discover libUE4.so / libanogs.so. The safe
        // wrapper is applied only to libanogs.so's own GOT in the crash fixer.
    };
    size_t hookCount = sizeof(hooks) / sizeof(hooks[0]);
    long pageSize = sysconf(_SC_PAGESIZE);

    if (jmprel && pltRelSz > 0) {
        patchDynamicRelocs(info->dlpi_addr, jmprel, pltRelSz / sizeof(ElfW(Rela)), symtab, strtab, hooks, hookCount, pageSize);
    }
    if (rela && relaSz > 0) {
        patchDynamicRelocs(info->dlpi_addr, rela, relaSz / sizeof(ElfW(Rela)), symtab, strtab, hooks, hookCount, pageSize);
    }

    // Apply HeapGuard only to anti-cheat/protection libs (never libUE4.so)
    if (strstr(info->dlpi_name, "libanogs") != nullptr ||
        strstr(info->dlpi_name, "libtersafe") != nullptr) {
        PltHookEntry heapHooks[] = {
            {"free", reinterpret_cast<void *>(mundoSafeFree), nullptr},
            {"_ZdlPv", reinterpret_cast<void *>(mundoSafeFree), nullptr},
            {"_ZdaPv", reinterpret_cast<void *>(mundoSafeFree), nullptr},
            {"_ZdlPvm", reinterpret_cast<void *>(mundoSafeDeleteSized), nullptr},
            {"_ZdaPvm", reinterpret_cast<void *>(mundoSafeDeleteSized), nullptr},
        };
        size_t heapHookCount = sizeof(heapHooks) / sizeof(heapHooks[0]);
        if (jmprel && pltRelSz > 0) {
            patchDynamicRelocs(info->dlpi_addr, jmprel, pltRelSz / sizeof(ElfW(Rela)), symtab, strtab, heapHooks, heapHookCount, pageSize);
        }
        if (rela && relaSz > 0) {
            patchDynamicRelocs(info->dlpi_addr, rela, relaSz / sizeof(ElfW(Rela)), symtab, strtab, heapHooks, heapHookCount, pageSize);
        }
    }
    return 0;
}

// ---------------------------------------------------------------------------
// libanogs.so Auto-Discovery Crash Fixer
// ---------------------------------------------------------------------------
// Ported from the ParallaxBox zero-crash engine. No panel-supplied offsets and
// no hardcoded fallback offsets: crash-trap functions are discovered directly
// from the mapped ARM64 executable segments of libanogs.so at runtime.
struct MundoDlIterateProxy {
    int (*callback)(struct dl_phdr_info *, size_t, void *);
    void *data;
};

static int (*sOrigDlIteratePhdr)(int (*)(struct dl_phdr_info *, size_t, void *), void *) = nullptr;

static int mundoSafeDlIteratePhdrCb(struct dl_phdr_info *info, size_t size, void *data) {
    if (info == nullptr || info->dlpi_phdr == nullptr || info->dlpi_phnum == 0) return 0;

    // libanogs does memcpy(dst, dlpi_name, 0x400) on every entry. A null
    // dlpi_name (Android 16+) crashes there. Instead of dropping the module,
    // hand the caller a copy with a safe, non-null name so xdl-based plugins
    // can still discover libUE4.so / libanogs.so and initialise their menu.
    const char *name = info->dlpi_name != nullptr ? info->dlpi_name : "";
    static const char *kHiddenLibs[] = {
            "libMundoEngine.so", "frida", "gum-js-loop", "xposed", "edxp", "lspd",
            "substrate", "SandHook", "dobby", "inject"
    };
    for (const char *hidden : kHiddenLibs) {
        if (strstr(name, hidden) != nullptr) return 0;
    }
    struct dl_phdr_info safe = *info;
    safe.dlpi_name = name;
    MundoDlIterateProxy *proxy = reinterpret_cast<MundoDlIterateProxy *>(data);
    return (proxy != nullptr && proxy->callback != nullptr)
           ? proxy->callback(&safe, size, proxy->data) : 0;
}

static int mundoSafeDlIteratePhdr(int (*callback)(struct dl_phdr_info *, size_t, void *), void *data) {
    if (callback == nullptr) return 0;
    MundoDlIterateProxy proxy{callback, data};
    return sOrigDlIteratePhdr
           ? sOrigDlIteratePhdr(mundoSafeDlIteratePhdrCb, &proxy)
           : ::dl_iterate_phdr(mundoSafeDlIteratePhdrCb, &proxy);
}

static std::atomic<uintptr_t> sPatchedAnogsBase{0};
static std::atomic<int> sLastAnogsPatched{0};
// The game calls dlopen by basename many times per second. Running the full
// PLT + anogs scans on every call caused severe in-game lag; throttle them.
static std::atomic<long long> sLastSdkHookPassMs{0};
static void runThrottledSdkHookPass() {
    long long now = nowMs();
    long long last = sLastSdkHookPassMs.load(std::memory_order_acquire);
    if (last != 0 && now - last < 3000) return;
    sLastSdkHookPassMs.store(now, std::memory_order_release);
    dl_iterate_phdr(phdrPltCallback, nullptr);
    dl_iterate_phdr(mundoAnogsCrashFixCallback, nullptr);
}

static bool isArm64FnBoundaryInsn(uint32_t ins) {
    if (ins == 0xD65F03C0U || ins == 0xD65F0BFFU || ins == 0xD65F0FFFU) return true; // RET / RETAA / RETAB
    if (ins == 0xD503201FU) return true;                                              // NOP padding
    if ((ins & 0xFC000000U) == 0x14000000U) return true;                              // B #imm
    if ((ins & 0xFFFFFC1FU) == 0xD61F0000U) return true;                              // BR Xn
    return false;
}

static bool isArm64FnPrologueInsn(uint32_t ins) {
    if (ins == 0xD503233FU || ins == 0xD503237FU) return true;                        // PACIASP / PACIBSP
    if ((ins & 0xFF0003FFU) == 0xD10003FFU) return true;                              // SUB SP, SP, #imm
    if ((ins & 0xFFE07FFFU) == 0xA9007BFDU || (ins & 0xFFC07FFFU) == 0xA9807BFDU) return true; // STP X29, X30
    return false;
}

static bool resolveArm64FnStart(const uint32_t *insns, size_t segBaseIdx, size_t hitIdx,
                                size_t maxBack, size_t *outStart) {
    for (size_t back = 1; back <= maxBack && hitIdx >= segBaseIdx + back; ++back) {
        size_t cur = hitIdx - back;
        uint32_t ins = insns[cur];
        if (isArm64FnPrologueInsn(ins)) {
            *outStart = cur;
            return true;
        }
        if (isArm64FnBoundaryInsn(ins)) {
            *outStart = cur + 1;
            return (*outStart <= hitIdx);
        }
    }
    return false;
}

static void addUniqueOffset(std::vector<uintptr_t> &offsets, uintptr_t off, size_t limit) {
    if (off < 0x1000 || off >= 0x10000000ULL) return;
    for (uintptr_t o : offsets) if (o == off) return;
    if (offsets.size() < limit) offsets.push_back(off);
}

static std::string extractElfBuildIdHex(const struct dl_phdr_info *info) {
    if (info == nullptr || info->dlpi_phdr == nullptr) return "";
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr) &ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_NOTE || ph.p_memsz == 0 || ph.p_memsz > 65536) continue;
        uintptr_t start = static_cast<uintptr_t>(info->dlpi_addr) + ph.p_vaddr;
        uintptr_t end = start + ph.p_memsz;
        uintptr_t cur = start;
        while (cur + sizeof(ElfW(Nhdr)) <= end) {
            const ElfW(Nhdr) *nh = reinterpret_cast<const ElfW(Nhdr) *>(cur);
            uintptr_t nameOff = cur + sizeof(ElfW(Nhdr));
            uintptr_t nameAligned = (nameOff + nh->n_namesz + 3) & ~uintptr_t(3);
            uintptr_t descAligned = (nameAligned + nh->n_descsz + 3) & ~uintptr_t(3);
            if (descAligned > end) break;
            if (nh->n_type == 3 /* NT_GNU_BUILD_ID */ && nh->n_namesz == 4 &&
                memcmp(reinterpret_cast<const void *>(nameOff), "GNU", 4) == 0 &&
                nh->n_descsz > 0 && nh->n_descsz <= 64) {
                static const char hex[] = "0123456789abcdef";
                const uint8_t *desc = reinterpret_cast<const uint8_t *>(nameAligned);
                std::string out;
                out.reserve(nh->n_descsz * 2);
                for (ElfW(Word) j = 0; j < nh->n_descsz; ++j) {
                    out.push_back(hex[(desc[j] >> 4) & 0xF]);
                    out.push_back(hex[desc[j] & 0xF]);
                }
                return out;
            }
            if (descAligned <= cur) break;
            cur = descAligned;
        }
    }
    return "";
}

static int mundoAnogsCrashFixCallback(struct dl_phdr_info *info, size_t, void *) {
#if defined(__aarch64__)
    if (info == nullptr || info->dlpi_name == nullptr || info->dlpi_addr == 0) return 0;
    if (strstr(info->dlpi_name, "libanogs.so") == nullptr) return 0;

    const uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);
    if (sPatchedAnogsBase.load(std::memory_order_acquire) == base) return 1;

    static constexpr uint32_t kArm64RetInsn = 0xD65F03C0U;
    static constexpr uint32_t kArm64BrX8Insn = 0xD61F0100U;
    std::vector<uintptr_t> offsets;

    // Signature-based discovery of the known libanogs crash-trap functions.
    // These are byte patterns (not caller-supplied offsets): the SDK scans the
    // live image and patches the matched function starts itself.
    // Signatures are from the BGMI 4.7.0 libanogs build
    // a2800cfd55080c47b952b1cf7614c9980f981cf6; on other builds they simply
    // do not match and the generic scanner below is still attempted.
    static const uint8_t kSig1[] = {0xff,0x83,0x01,0xd1,0xfd,0x7b,0x02,0xa9,0xf7,0x1b,0x00,0xf9,0xf6,0x57,0x04,0xa9,0xf4,0x4f,0x05,0xa9,0xfd,0x83,0x00,0x91,0xb7,0x1a,0x00,0xb0,0x69,0x3f,0x98,0x52};
    static const uint8_t kSig2[] = {0xff,0x03,0x01,0xd1,0xfd,0x7b,0x03,0xa9,0xfd,0xc3,0x00,0x91,0xa0,0x83,0x1f,0xf8,0xa1,0x03,0x1f,0xf8,0xa0,0x83,0x35,0xff,0x8a,0x10,0x35,0xff,0x8a,0x80,0x35,0xff,0x8e,0x00,0xf0,0x0f,0x9e,0x00,0x30,0x8a,0xae,0x10,0xb0,0x0f,0x99,0xbe,0x7f,0xf9,0x97};
    static const uint8_t kSig3[] = {0xb1,0x9b,0x05,0x94,0x0e,0x00,0x00,0x14,0x68,0xd0,0x9b,0x52,0x68,0x63,0xa8,0x72};
    static const uint8_t kSig4[] = {0xff,0x43,0x03,0xd1,0xfd,0x7b,0x0c,0xa9,0xfd,0x03,0x03,0x91,0x48,0xd0,0x3b,0xd5,0x08,0x15,0x40,0xf9,0xa8,0x83,0x1f,0xf8,0xe0,0x02,0xf0,0x09,0xe1,0x57,0x00,0xb9};
    static const uint8_t kSig5[] = {0xff,0x03,0x01,0xd1,0xfd,0x7b,0x03,0xa9,0xfd,0xc3,0x00,0x91,0x28,0x00,0x80,0x52,0x29,0x00,0x80,0x52,0xa0,0x83,0x1f,0xf8};
    struct TrapSig { const uint8_t *bytes; size_t len; };
    static const TrapSig kKnownTrapSig[] = {
        {kSig1, sizeof(kSig1)}, {kSig2, sizeof(kSig2)}, {kSig3, sizeof(kSig3)},
        {kSig4, sizeof(kSig4)}, {kSig5, sizeof(kSig5)},
    };

    // Discover "MOVZ W8, #0..15 ... BR X8" crash traps in executable PT_LOAD segments.
    if (info->dlpi_phdr != nullptr) {
        for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
            const ElfW(Phdr) &ph = info->dlpi_phdr[i];
            if (ph.p_type != PT_LOAD || (ph.p_flags & PF_X) == 0 || ph.p_memsz < 64) continue;
            uintptr_t segStart = base + ph.p_vaddr;
            uintptr_t segEnd = segStart + ph.p_memsz;
            const uint32_t *insns = reinterpret_cast<const uint32_t *>(segStart);
            size_t count = (segEnd - segStart) / sizeof(uint32_t);

            // Byte-signature pass: find the anti-cheat trap functions in this
            // exact libanogs build and patch their starts to RET.
            const uint8_t *bytes = reinterpret_cast<const uint8_t *>(segStart);
            size_t byteCount = static_cast<size_t>(segEnd - segStart);
            for (size_t off = 0; off < byteCount; off += 4) {
                for (const auto &sig : kKnownTrapSig) {
                    if (off + sig.len <= byteCount && memcmp(bytes + off, sig.bytes, sig.len) == 0) {
                        addUniqueOffset(offsets, off, 24);
                        break;
                    }
                }
            }

            for (size_t idx = 8; idx + 1 < count; ++idx) {
                if (insns[idx] != kArm64BrX8Insn) continue;
                bool hasSmallMovW8 = false;
                for (size_t back = 1; back <= 3 && idx >= back; ++back) {
                    uint32_t ins = insns[idx - back];
                    if ((ins & 0xFFE0001FU) == 0x52800008U && ((ins >> 5) & 0xFFFFU) <= 15U) {
                        hasSmallMovW8 = true;
                        break;
                    }
                }
                if (!hasSmallMovW8) continue;

                size_t fnStart = 0;
                if (!resolveArm64FnStart(insns, 0, idx, 16, &fnStart)) continue;
                addUniqueOffset(offsets, (segStart + fnStart * sizeof(uint32_t)) - base, 24);

                // Small BL wrapper immediately preceding the trap (e.g. usleep wrapper).
                if (fnStart >= 6) {
                    size_t prevEnd = fnStart - 1;
                    while (prevEnd > 2 && insns[prevEnd] == 0xD503201FU) --prevEnd;
                    if (isArm64FnBoundaryInsn(insns[prevEnd])) {
                        bool hasBl = false;
                        for (size_t k = 1; k <= 28 && prevEnd >= k; ++k) {
                            uint32_t pins = insns[prevEnd - k];
                            if ((pins & 0xFC000000U) == 0x94000000U) hasBl = true;
                            if (isArm64FnPrologueInsn(pins)) {
                                if (hasBl) addUniqueOffset(offsets, (segStart + (prevEnd - k) * sizeof(uint32_t)) - base, 24);
                                break;
                            }
                            if (isArm64FnBoundaryInsn(pins)) {
                                if (hasBl && k >= 3) addUniqueOffset(offsets, (segStart + (prevEnd - k + 1) * sizeof(uint32_t)) - base, 24);
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    int patched = 0;
    if (!offsets.empty()) {
        long pageSize = sysconf(_SC_PAGESIZE);
        if (pageSize <= 0) pageSize = 4096;
        uintptr_t pageMask = ~static_cast<uintptr_t>(pageSize - 1);
        for (uintptr_t off : offsets) {
            uintptr_t target = base + off;
            uintptr_t page = target & pageMask;
            if (mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(pageSize),
                         PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
                volatile uint32_t *insn = reinterpret_cast<volatile uint32_t *>(target);
                if (*insn != kArm64RetInsn) {
                    *insn = kArm64RetInsn;
                    __builtin___clear_cache(reinterpret_cast<char *>(target),
                                            reinterpret_cast<char *>(target + sizeof(uint32_t)));
                }
                mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(pageSize), PROT_READ | PROT_EXEC);
                ++patched;
            } else {
                LOGE("anogs auto-fix mprotect failed for %p (errno=%d)",
                     reinterpret_cast<void *>(target), errno);
            }
        }
    }

    // Always neutralise libanogs' dl_iterate_phdr GOT calls: null dlpi_name
    // entries crash there on Android 16+, regardless of the offset patches.
    const ElfW(Dyn) *dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn) *>(base + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (dyn != nullptr) {
        const ElfW(Sym) *symtab = nullptr;
        const char *strtab = nullptr;
        const ElfW(Rela) *jmprel = nullptr;
        const ElfW(Rela) *rela = nullptr;
        size_t jmprelSz = 0, relaSz = 0;
        for (; dyn->d_tag != DT_NULL; ++dyn) {
            switch (dyn->d_tag) {
                case DT_SYMTAB: symtab = reinterpret_cast<const ElfW(Sym) *>(base + dyn->d_un.d_ptr); break;
                case DT_STRTAB: strtab = reinterpret_cast<const char *>(base + dyn->d_un.d_ptr); break;
                case DT_JMPREL: jmprel = reinterpret_cast<const ElfW(Rela) *>(base + dyn->d_un.d_ptr); break;
                case DT_PLTRELSZ: jmprelSz = dyn->d_un.d_val; break;
                case DT_RELA: rela = reinterpret_cast<const ElfW(Rela) *>(base + dyn->d_un.d_ptr); break;
                case DT_RELASZ: relaSz = dyn->d_un.d_val; break;
                default: break;
            }
        }
        PltHookEntry gotHooks[] = {
                {"dl_iterate_phdr", reinterpret_cast<void *>(mundoSafeDlIteratePhdr), nullptr}
        };
        long pageSize = sysconf(_SC_PAGESIZE);
        if (pageSize <= 0) pageSize = 4096;
        if (jmprel != nullptr && jmprelSz >= sizeof(ElfW(Rela)))
            patchDynamicRelocs(base, jmprel, jmprelSz / sizeof(ElfW(Rela)), symtab, strtab, gotHooks, 1, pageSize);
        if (rela != nullptr && relaSz >= sizeof(ElfW(Rela)))
            patchDynamicRelocs(base, rela, relaSz / sizeof(ElfW(Rela)), symtab, strtab, gotHooks, 1, pageSize);
    }

    sPatchedAnogsBase.store(base, std::memory_order_release);
    sLastAnogsPatched.store(patched, std::memory_order_release);
    LOGI("anogs auto-fix: %d crash traps patched on %s (buildId=%s)",
         patched, info->dlpi_name, extractElfBuildIdHex(info).c_str());
#endif
    return 1;
}

static int triggerAnogsAutoFix() {
    sLastAnogsPatched.store(0, std::memory_order_release);
    dl_iterate_phdr(mundoAnogsCrashFixCallback, nullptr);
    return sLastAnogsPatched.load(std::memory_order_acquire);
}

extern "C" JNIEXPORT void JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeInit(
        JNIEnv *env, jclass,
        jstring hostPkg, jstring activePkg,
        jstring sandboxDataDir, jstring hostObbDir) {
    gHostPkg = jstrToStr(env, hostPkg);
    gActivePkg = jstrToStr(env, activePkg);
    gSandboxDataDir = jstrToStr(env, sandboxDataDir);
    gHostObbDir = jstrToStr(env, hostObbDir);
    LOGI("MundoEngine initialized: host=%s active=%s", gHostPkg.c_str(), gActivePkg.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeInstallVfsHooks(JNIEnv *, jclass) {
    dl_iterate_phdr(phdrPltCallback, nullptr);
    if (!gVfsHooked.exchange(true)) {
        LOGI("Installed native ARM64 PLT/GOT VFS hooks (anogs scan offloaded)");
    }
    return JNI_TRUE;
}

// v2 SDK config gate. Only set when the panel-unlocked config is validated.
// Old callers never touch this, so their plugin load path is unchanged.
static std::string gSdkConfig;
static bool gRequireConfig = false;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeSetSdkConfig(
        JNIEnv *env, jclass, jbyteArray cfg) {
    if (cfg == nullptr) return JNI_FALSE;
    jsize n = env->GetArrayLength(cfg);
    if (n < 24 || n > 65536) return JNI_FALSE;
    std::vector<char> buf(static_cast<size_t>(n));
    env->GetByteArrayRegion(cfg, 0, n, reinterpret_cast<jbyte *>(buf.data()));
    std::string s(buf.data(), static_cast<size_t>(n));
    if (s.compare(0, 15, "MUNDO-CONFIG-V2") != 0) return JNI_FALSE;
    gSdkConfig = s;
    gRequireConfig = true;
    LOGI("SDK config unlocked by panel (%d bytes)", static_cast<int>(n));
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeLoadMemfdSo(
        JNIEnv *env, jclass, jbyteArray soBytes, jstring soname) {
    const long long tStart = nowMs();
    LOGI("memfd plugin load begin");
    if (gRequireConfig && gSdkConfig.empty()) {
        LOGE("plugin load blocked: SDK config not unlocked by panel");
        return JNI_FALSE;
    }
    if (!soBytes) return JNI_FALSE;
    jsize len = env->GetArrayLength(soBytes);
    if (len <= 0) return JNI_FALSE;

    std::string name = jstrToStr(env, soname);
    if (name.empty()) name = "plugin.so";
    size_t slash = name.find_last_of('/');
    if (slash != std::string::npos) name = name.substr(slash + 1);
    for (size_t i = 0; i < name.size(); ++i) {
        char c = name[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                  (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-' || c == '+';
        if (!ok) name[i] = '_';
    }
    if (name.empty() || name == "." || name == "..") name = "plugin.so";

    // Use whatever name the caller supplied (e.g. libzeroxauto.so) as the
    // in-memory module identity, so plugins that inspect /proc/self/maps or
    // use dladdr on themselves see their real name.
    int fd = static_cast<int>(syscall(__NR_memfd_create, name.c_str(), 1U));
    if (fd < 0) {
        LOGE("memfd_create failed");
        return JNI_FALSE;
    }

    jbyte *buf = env->GetByteArrayElements(soBytes, nullptr);
    if (!buf) {
        close(fd);
        return JNI_FALSE;
    }

    ssize_t written = 0;
    while (written < len) {
        ssize_t n = write(fd, buf + written, static_cast<size_t>(len - written));
        if (n <= 0) break;
        written += n;
    }
    env->ReleaseByteArrayElements(soBytes, buf, JNI_ABORT);

    if (written != len) {
        close(fd);
        LOGE("memfd write incomplete");
        return JNI_FALSE;
    }

    // Pre-map the game's already-loaded libraries into this linker namespace
    // BEFORE the plugin runs. Plugins call dlopen("libUE4.so") by basename while
    // initialising their menu; without this the first lookup fails and the menu
    // reports UE4/ANOGS size 0 even though the libs are mapped in another ns.
    {
        struct PreloadCtx { int loaded; } preload{0};
        dl_iterate_phdr([](struct dl_phdr_info *info, size_t, void *data) -> int {
            auto *ctx = reinterpret_cast<PreloadCtx *>(data);
            if (info == nullptr || info->dlpi_name == nullptr) return 0;
            const char *path = info->dlpi_name;
            if (strncmp(path, "/data/app/", 10) != 0 || strstr(path, ".so") == nullptr) return 0;
            if (strstr(path, "libMundoEngine.so") != nullptr) return 0;
            if (strstr(path, "libUE4.so") == nullptr &&
                strstr(path, "libanogs.so") == nullptr &&
                strstr(path, "libtersafe.so") == nullptr &&
                strstr(path, "libgcloud.so") == nullptr) {
                return 0;
            }
            if (dlopen(path, RTLD_LAZY | RTLD_LOCAL) != nullptr) ++ctx->loaded;
            return 0;
        }, &preload);
        LOGI("Preloaded %d mapped game libs before plugin (%lld ms)", preload.loaded, nowMs() - tStart);
    }

    lseek(fd, 0, SEEK_SET);
    void *handle = nullptr;
#if defined(__ANDROID__)
    android_dlextinfo extinfo{};
    extinfo.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
    extinfo.library_fd = fd;
    handle = android_dlopen_ext(name.c_str(), RTLD_NOW, &extinfo);
#endif
    if (!handle) {
        char fdPath[64];
        snprintf(fdPath, sizeof(fdPath), "/proc/self/fd/%d", fd);
        handle = dlopen(fdPath, RTLD_NOW | RTLD_LOCAL);
    }
    close(fd);

    if (!handle) {
        LOGE("dlopen memfd failed: %s", dlerror());
        return JNI_FALSE;
    }
    LOGI("Loaded RAM-only .so via memfd: %s (%lld ms total)", name.c_str(), nowMs() - tStart);

    // The plugin was dlopened after the initial hook pass. Patch its fresh
    // GOT/PLT now, otherwise its open()/abort() calls bypass the urandom shim
    // and the self-kill guard (random_device crash).
    dl_iterate_phdr(phdrPltCallback, nullptr);
    dl_iterate_phdr(mundoAnogsCrashFixCallback, nullptr);
    LOGI("Patched PLT/GOT for memfd plugin (%lld ms)", nowMs() - tStart);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeApplyAnogsOffsets(
        JNIEnv *, jclass, jstring, jstring) {
    // Deprecated compatibility shim. Panel/host offsets are no longer consumed:
    // crash traps are discovered from libanogs.so itself at runtime.
    return triggerAnogsAutoFix();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeApplyAutoAnogsFix(JNIEnv *, jclass) {
    return triggerAnogsAutoFix();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeMappedGameLibCount(JNIEnv *, jclass) {
    struct CountCtx { int count; } ctx{0};
    dl_iterate_phdr([](struct dl_phdr_info *info, size_t, void *data) -> int {
        auto *c = reinterpret_cast<CountCtx *>(data);
        if (info != nullptr && info->dlpi_name != nullptr &&
            strncmp(info->dlpi_name, "/data/app/", 10) == 0 &&
            strstr(info->dlpi_name, ".so") != nullptr) {
            ++c->count;
        }
        return 0;
    }, &ctx);
    return static_cast<jint>(ctx.count);
}

extern "C" JNIEXPORT void JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeSetStreamproof(
        JNIEnv *, jclass, jboolean enabled) {
    gStreamproofEnabled.store(enabled == JNI_TRUE, std::memory_order_release);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeIsStreamproofEnabled(JNIEnv *, jclass) {
    return gStreamproofEnabled.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeGetEngineVersion(JNIEnv *env, jclass) {
    return env->NewStringUTF("FeaturesticMundoEngine/1.1.1-ScratchPLT");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeExemptHiddenApi(JNIEnv *env, jclass) {
    JavaVM *vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) return JNI_FALSE;
    bool ok = false;
    std::thread([vm, &ok]() {
        JNIEnv *tEnv = nullptr;
        if (vm->AttachCurrentThread(&tEnv, nullptr) == JNI_OK && tEnv != nullptr) {
            jclass vmRuntimeCls = tEnv->FindClass("dalvik/system/VMRuntime");
            if (vmRuntimeCls != nullptr) {
                jmethodID getRuntime = tEnv->GetStaticMethodID(
                        vmRuntimeCls, "getRuntime", "()Ldalvik/system/VMRuntime;");
                jmethodID setExempt = tEnv->GetMethodID(
                        vmRuntimeCls, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
                if (getRuntime != nullptr && setExempt != nullptr) {
                    jobject runtime = tEnv->CallStaticObjectMethod(vmRuntimeCls, getRuntime);
                    if (runtime != nullptr) {
                        jclass strCls = tEnv->FindClass("java/lang/String");
                        jobjectArray arr = tEnv->NewObjectArray(1, strCls, tEnv->NewStringUTF("L"));
                        tEnv->CallVoidMethod(runtime, setExempt, arr);
                        if (!tEnv->ExceptionCheck()) {
                            ok = true;
                        } else {
                            tEnv->ExceptionClear();
                        }
                        tEnv->DeleteLocalRef(arr);
                        tEnv->DeleteLocalRef(strCls);
                        tEnv->DeleteLocalRef(runtime);
                    }
                }
                tEnv->DeleteLocalRef(vmRuntimeCls);
            }
            vm->DetachCurrentThread();
        }
    }).join();
    LOGI("nativeExemptHiddenApi=%d", ok ? 1 : 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------------------
// Native panel verification (hardening): the panel RSA signature, nonce and
// expiry are checked inside libMundoEngine.so instead of in hookable Java.
// The verified state lives in native memory only.
// ---------------------------------------------------------------------------
static pthread_mutex_t sPanelAuthLock = PTHREAD_MUTEX_INITIALIZER;
static volatile long long sPanelVerifiedUntil = 0;
static std::string sExpectedNonce;

static bool b64Decode(const char *in, size_t len, std::vector<unsigned char> &out) {
    std::string clean;
    for (size_t i = 0; i < len; ++i) {
        char c = in[i];
        if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
        clean.push_back(c);
    }
    if (clean.empty() || clean.size() % 4 != 0) return false;
    out.assign(clean.size() / 4 * 3, 0);
    int n = EVP_DecodeBlock(out.data(),
                            reinterpret_cast<const unsigned char *>(clean.data()),
                            static_cast<int>(clean.size()));
    if (n < 0) return false;
    size_t pad = 0;
    for (size_t i = clean.size(); i > 0 && clean[i - 1] == '='; --i) ++pad;
    if (pad > 3 || static_cast<size_t>(n) < pad) return false;
    out.resize(static_cast<size_t>(n) - pad);
    return true;
}

static bool suspiciousEnvironment() {
    FILE *f = fopen("/proc/self/status", "r");
    if (f != nullptr) {
        char line[256];
        while (fgets(line, sizeof(line), f) != nullptr) {
            if (strncmp(line, "TracerPid:", 10) == 0) {
                long tracer = strtol(line + 10, nullptr, 10);
                fclose(f);
                if (tracer != 0) return true;
                break;
            }
        }
        fclose(f);
    }
    FILE *m = fopen("/proc/self/maps", "r");
    if (m != nullptr) {
        char line[512];
        while (fgets(line, sizeof(line), m) != nullptr) {
            if (strstr(line, "frida") != nullptr || strstr(line, "gum-js") != nullptr ||
                strstr(line, "xposed") != nullptr || strstr(line, "substrate") != nullptr ||
                strstr(line, "lspd") != nullptr) {
                fclose(m);
                return true;
            }
        }
        fclose(m);
    }
    return false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativePanelNonce(JNIEnv *env, jclass) {
    unsigned char b[16];
    if (RAND_bytes(b, sizeof(b)) != 1) {
        syscall(__NR_getrandom, b, sizeof(b), 0);
    }
    char hex[33];
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < sizeof(b); ++i) {
        hex[i * 2] = digits[b[i] >> 4];
        hex[i * 2 + 1] = digits[b[i] & 0x0f];
    }
    hex[32] = '\0';
    pthread_mutex_lock(&sPanelAuthLock);
    sExpectedNonce = hex;
    pthread_mutex_unlock(&sPanelAuthLock);
    return env->NewStringUTF(hex);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeVerifyPanelResponse(
        JNIEnv *env, jclass, jstring jPayload, jstring jSig, jstring jPub,
        jstring jNonce, jlong ts, jlong exp) {
    if (jPayload == nullptr || jSig == nullptr || jPub == nullptr || jNonce == nullptr)
        return JNI_FALSE;
    std::string payload = jstrToStr(env, jPayload);
    std::string sigStr = jstrToStr(env, jSig);
    std::string pubStr = jstrToStr(env, jPub);
    std::string nonce = jstrToStr(env, jNonce);

    std::string expected;
    pthread_mutex_lock(&sPanelAuthLock);
    expected = sExpectedNonce;
    sExpectedNonce.clear();
    pthread_mutex_unlock(&sPanelAuthLock);
    if (expected.empty() || expected != nonce) {
        LOGE("panel nonce mismatch (native)");
        return JNI_FALSE;
    }

    time_t now = time(nullptr);
    if (llabs(static_cast<long long>(now) - static_cast<long long>(ts)) > 300 ||
        static_cast<long long>(exp) <= static_cast<long long>(now)) {
        LOGE("panel response stale/expired (native)");
        return JNI_FALSE;
    }

    std::vector<unsigned char> pubDer, sigBytes;
    if (!b64Decode(pubStr.c_str(), pubStr.size(), pubDer) ||
        !b64Decode(sigStr.c_str(), sigStr.size(), sigBytes)) {
        LOGE("panel base64 decode failed (native)");
        return JNI_FALSE;
    }
    const unsigned char *p = pubDer.data();
    EVP_PKEY *pkey = d2i_PUBKEY(nullptr, &p, static_cast<long>(pubDer.size()));
    if (pkey == nullptr) {
        LOGE("panel pubkey decode failed (native)");
        return JNI_FALSE;
    }
    EVP_MD_CTX *ctx = EVP_MD_CTX_new();
    bool ok = false;
    if (ctx != nullptr && EVP_DigestVerifyInit(ctx, nullptr, EVP_sha256(), nullptr, pkey) == 1) {
        if (EVP_DigestVerifyUpdate(ctx, payload.data(), payload.size()) == 1) {
            ok = EVP_DigestVerifyFinal(ctx, sigBytes.data(), sigBytes.size()) == 1;
        }
    }
    if (ctx != nullptr) EVP_MD_CTX_free(ctx);
    EVP_PKEY_free(pkey);
    if (!ok) {
        LOGE("panel signature invalid (native)");
        return JNI_FALSE;
    }
    if (suspiciousEnvironment()) {
        LOGE("panel verify blocked: suspicious environment");
        return JNI_FALSE;
    }
    pthread_mutex_lock(&sPanelAuthLock);
    sPanelVerifiedUntil = static_cast<long long>(now) + 600;
    pthread_mutex_unlock(&sPanelAuthLock);
    LOGI("panel verified natively (RSA-SHA256)");
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_featurestic_mundo_core_MundoNative_nativeIsPanelVerified(JNIEnv *, jclass) {
    if (suspiciousEnvironment()) return JNI_FALSE;
    return sPanelVerifiedUntil > static_cast<long long>(time(nullptr)) ? JNI_TRUE : JNI_FALSE;
}

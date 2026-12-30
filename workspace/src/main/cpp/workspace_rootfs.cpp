#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#include <string>
#include <vector>

namespace {

constexpr size_t kMaxIoChunkBytes = 65536;
constexpr size_t kInitialReadlinkBytes = 256;
constexpr size_t kMaxReadlinkBytes = 65536;
constexpr int kStatFieldCount = 6;

inline jint neg_errno(int err) {
    return err > 0 ? -static_cast<jint>(err) : -EIO;
}

template <typename Fn>
auto retry_eintr(Fn &&fn) -> decltype(fn()) {
    decltype(fn()) rc;
    do {
        rc = fn();
    } while (rc < 0 && errno == EINTR);
    return rc;
}

bool copy_raw_bytes(JNIEnv *env, jbyteArray array, std::string &out) {
    if (array == nullptr) return false;
    const jsize len = env->GetArrayLength(array);
    if (len < 0) return false;
    out.resize(static_cast<size_t>(len));
    if (len > 0) {
        env->GetByteArrayRegion(array, 0, len, reinterpret_cast<jbyte *>(&out[0]));
        if (env->ExceptionCheck()) {
            out.clear();
            return false;
        }
    }
    return true;
}

bool copy_valid_segment(JNIEnv *env, jbyteArray array, std::string &out) {
    if (!copy_raw_bytes(env, array, out)) return false;
    if (out.empty()) return false;
    if (out == "." || out == "..") return false;
    for (char c : out) {
        if (c == '\0' || c == '/') return false;
    }
    return true;
}

bool copy_valid_abs_path(JNIEnv *env, jbyteArray array, std::string &out) {
    if (!copy_raw_bytes(env, array, out)) return false;
    if (out.empty() || out[0] != '/') return false;
    for (char c : out) {
        if (c == '\0') return false;
    }
    return true;
}

bool copy_valid_link_target(JNIEnv *env, jbyteArray array, std::string &out) {
    if (!copy_raw_bytes(env, array, out)) return false;
    if (out.empty()) return false;
    for (char c : out) {
        if (c == '\0') return false;
    }
    return true;
}

jint write_stat_fields(JNIEnv *env, jlongArray out_stat, const struct stat &st) {
    if (out_stat == nullptr || env->GetArrayLength(out_stat) < kStatFieldCount) {
        return -EINVAL;
    }
    jlong fields[kStatFieldCount];
    fields[0] = static_cast<jlong>(st.st_dev);
    fields[1] = static_cast<jlong>(st.st_ino);
    fields[2] = static_cast<jlong>(st.st_mode);
    fields[3] = static_cast<jlong>(st.st_uid);
    fields[4] = static_cast<jlong>(st.st_gid);
    fields[5] = static_cast<jlong>(st.st_size);
    env->SetLongArrayRegion(out_stat, 0, kStatFieldCount, fields);
    if (env->ExceptionCheck()) return -EIO;
    return 0;
}

void set_out_errno(JNIEnv *env, jintArray out_errno, int err) {
    if (env->ExceptionCheck()) return;
    if (out_errno != nullptr && env->GetArrayLength(out_errno) >= 1) {
        const jint v = static_cast<jint>(err);
        env->SetIntArrayRegion(out_errno, 0, 1, &v);
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_openRootDir(
        JNIEnv *env,
        jclass,
        jbyteArray pathBytes) {
    std::string path;
    if (!copy_valid_abs_path(env, pathBytes, path)) return -EINVAL;
    const int fd = retry_eintr([&]() {
        return openat(AT_FDCWD, path.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    });
    return fd >= 0 ? static_cast<jint>(fd) : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_openPathNoFollow(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int fd = retry_eintr([&]() {
        return openat(dirFd, name.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC);
    });
    return fd >= 0 ? static_cast<jint>(fd) : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_openDirNoFollow(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int fd = retry_eintr([&]() {
        return openat(dirFd, name.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    });
    return fd >= 0 ? static_cast<jint>(fd) : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_openFileReadNoFollow(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int fd = retry_eintr([&]() {
        return openat(dirFd, name.c_str(), O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    });
    return fd >= 0 ? static_cast<jint>(fd) : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_createFileExclusive(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int fd = retry_eintr([&]() {
        return openat(dirFd, name.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    });
    return fd >= 0 ? static_cast<jint>(fd) : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_mkdirAt(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes,
        jint mode) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int rc = retry_eintr([&]() {
        return mkdirat(dirFd, name.c_str(), static_cast<mode_t>(mode & 07777));
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_unlinkAt(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes,
        jboolean removeDir) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    const int flags = removeDir == JNI_TRUE ? AT_REMOVEDIR : 0;
    const int rc = retry_eintr([&]() {
        return unlinkat(dirFd, name.c_str(), flags);
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_renameAt(
        JNIEnv *env,
        jclass,
        jint oldDirFd,
        jbyteArray oldNameBytes,
        jint newDirFd,
        jbyteArray newNameBytes) {
    if (oldDirFd < 0 || newDirFd < 0) return -EBADF;
    std::string oldName;
    std::string newName;
    if (!copy_valid_segment(env, oldNameBytes, oldName)) return -EINVAL;
    if (!copy_valid_segment(env, newNameBytes, newName)) return -EINVAL;
    const int rc = retry_eintr([&]() {
        return renameat(oldDirFd, oldName.c_str(), newDirFd, newName.c_str());
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_readLinkAt(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes,
        jintArray outErrno) {
    if (dirFd < 0) {
        set_out_errno(env, outErrno, EBADF);
        return nullptr;
    }
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) {
        set_out_errno(env, outErrno, EINVAL);
        return nullptr;
    }
    size_t cap = kInitialReadlinkBytes;
    std::vector<char> buf;
    while (cap <= kMaxReadlinkBytes) {
        buf.resize(cap);
        const ssize_t n = retry_eintr([&]() {
            return readlinkat(dirFd, name.c_str(), buf.data(), buf.size());
        });
        if (n < 0) {
            set_out_errno(env, outErrno, errno);
            return nullptr;
        }
        if (static_cast<size_t>(n) < buf.size()) {
            jbyteArray result = env->NewByteArray(static_cast<jsize>(n));
            if (result == nullptr) {
                set_out_errno(env, outErrno, ENOMEM);
                return nullptr;
            }
            if (n > 0) {
                env->SetByteArrayRegion(result, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte *>(buf.data()));
                if (env->ExceptionCheck()) {
                    set_out_errno(env, outErrno, EIO);
                    return nullptr;
                }
            }
            set_out_errno(env, outErrno, 0);
            return result;
        }
        if (cap == kMaxReadlinkBytes) break;
        cap = (cap * 2 > kMaxReadlinkBytes) ? kMaxReadlinkBytes : cap * 2;
    }
    set_out_errno(env, outErrno, ENAMETOOLONG);
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_symlinkAt(
        JNIEnv *env,
        jclass,
        jbyteArray targetBytes,
        jint dirFd,
        jbyteArray linkNameBytes) {
    if (dirFd < 0) return -EBADF;
    std::string target;
    std::string linkName;
    if (!copy_valid_link_target(env, targetBytes, target)) return -EINVAL;
    if (!copy_valid_segment(env, linkNameBytes, linkName)) return -EINVAL;
    const int rc = retry_eintr([&]() {
        return symlinkat(target.c_str(), dirFd, linkName.c_str());
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_statFd(
        JNIEnv *env,
        jclass,
        jint fd,
        jlongArray outStat) {
    if (fd < 0) return -EBADF;
    struct stat st {};
    const int rc = retry_eintr([&]() {
        return fstat(fd, &st);
    });
    if (rc != 0) return neg_errno(errno);
    return write_stat_fields(env, outStat, st);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_statAtNoFollow(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jbyteArray nameBytes,
        jlongArray outStat) {
    if (dirFd < 0) return -EBADF;
    std::string name;
    if (!copy_valid_segment(env, nameBytes, name)) return -EINVAL;
    struct stat st {};
    const int rc = retry_eintr([&]() {
        return fstatat(dirFd, name.c_str(), &st, AT_SYMLINK_NOFOLLOW);
    });
    if (rc != 0) return neg_errno(errno);
    return write_stat_fields(env, outStat, st);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_fchmodFd(
        JNIEnv *,
        jclass,
        jint fd,
        jint mode) {
    if (fd < 0) return -EBADF;
    const int rc = retry_eintr([&]() {
        return fchmod(fd, static_cast<mode_t>(mode & 07777));
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_chmodProcSelfFd(
        JNIEnv *,
        jclass,
        jint fd,
        jint mode) {
    if (fd < 0) return -EBADF;
    struct stat st {};
    const int st_rc = retry_eintr([&]() {
        return fstat(fd, &st);
    });
    if (st_rc != 0) return neg_errno(errno);
    if (S_ISLNK(st.st_mode)) return -ELOOP;
    char proc_path[64];
    const int printed = snprintf(proc_path, sizeof(proc_path), "/proc/self/fd/%d", fd);
    if (printed <= 0 || static_cast<size_t>(printed) >= sizeof(proc_path)) return -EINVAL;
    const int rc = retry_eintr([&]() {
        return chmod(proc_path, static_cast<mode_t>(mode & 07777));
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_fsyncFd(
        JNIEnv *,
        jclass,
        jint fd) {
    if (fd < 0) return -EBADF;
    const int rc = retry_eintr([&]() {
        return fsync(fd);
    });
    return rc == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_readFd(
        JNIEnv *env,
        jclass,
        jint fd,
        jbyteArray buf,
        jint offset,
        jint len) {
    if (fd < 0) return -EBADF;
    if (buf == nullptr || offset < 0 || len < 0) return -EINVAL;
    const jsize arr_len = env->GetArrayLength(buf);
    if (offset > arr_len || len > arr_len - offset) return -EINVAL;
    if (len == 0) return 0;
    const size_t chunk = static_cast<size_t>(len) > kMaxIoChunkBytes ? kMaxIoChunkBytes : static_cast<size_t>(len);
    std::vector<jbyte> tmp(chunk);
    const ssize_t n = retry_eintr([&]() {
        return read(fd, tmp.data(), chunk);
    });
    if (n < 0) return neg_errno(errno);
    if (n > 0) {
        env->SetByteArrayRegion(buf, offset, static_cast<jsize>(n), tmp.data());
        if (env->ExceptionCheck()) return -EIO;
    }
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_writeFd(
        JNIEnv *env,
        jclass,
        jint fd,
        jbyteArray buf,
        jint offset,
        jint len) {
    if (fd < 0) return -EBADF;
    if (buf == nullptr || offset < 0 || len < 0) return -EINVAL;
    const jsize arr_len = env->GetArrayLength(buf);
    if (offset > arr_len || len > arr_len - offset) return -EINVAL;
    if (len == 0) return 0;
    const size_t chunk = static_cast<size_t>(len) > kMaxIoChunkBytes ? kMaxIoChunkBytes : static_cast<size_t>(len);
    std::vector<jbyte> tmp(chunk);
    env->GetByteArrayRegion(buf, offset, static_cast<jsize>(chunk), tmp.data());
    if (env->ExceptionCheck()) return -EIO;
    const ssize_t n = retry_eintr([&]() {
        return write(fd, tmp.data(), chunk);
    });
    if (n < 0) return neg_errno(errno);
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_closeFd(
        JNIEnv *,
        jclass,
        jint fd) {
    if (fd < 0) return -EBADF;
    return close(fd) == 0 ? 0 : neg_errno(errno);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_getUidAndGroups(
        JNIEnv *env,
        jclass) {
    const uid_t euid = geteuid();
    const gid_t egid = getegid();
    std::vector<gid_t> groups;
    for (int attempt = 0; attempt < 2; ++attempt) {
        const int count = getgroups(0, nullptr);
        if (count <= 0) {
            groups.clear();
            break;
        }
        groups.resize(static_cast<size_t>(count));
        const int actual = getgroups(count, groups.data());
        if (actual >= 0) {
            groups.resize(static_cast<size_t>(actual));
            break;
        }
        if (errno != EINVAL) {
            groups.clear();
            break;
        }
    }
    const jsize total = static_cast<jsize>(2 + groups.size());
    jlongArray out = env->NewLongArray(total);
    if (out == nullptr) return nullptr;
    std::vector<jlong> values(static_cast<size_t>(total));
    values[0] = static_cast<jlong>(euid);
    values[1] = static_cast<jlong>(egid);
    for (size_t i = 0; i < groups.size(); ++i) {
        values[2 + i] = static_cast<jlong>(groups[i]);
    }
    env->SetLongArrayRegion(out, 0, total, values.data());
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_openDirStream(
        JNIEnv *env,
        jclass,
        jint dirFd,
        jintArray outErrno) {
    if (dirFd < 0) {
        set_out_errno(env, outErrno, EBADF);
        return 0;
    }
    const int dup_fd = retry_eintr([&]() {
        return openat(dirFd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    });
    if (dup_fd < 0) {
        set_out_errno(env, outErrno, errno);
        return 0;
    }
    DIR *dir = fdopendir(dup_fd);
    if (dir == nullptr) {
        const int err = errno;
        close(dup_fd);
        set_out_errno(env, outErrno, err);
        return 0;
    }
    set_out_errno(env, outErrno, 0);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(dir));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_readDirBatch(
        JNIEnv *env,
        jclass,
        jlong dirPtr,
        jint maxEntries,
        jintArray outErrno) {
    if (dirPtr == 0 || maxEntries <= 0) {
        set_out_errno(env, outErrno, EINVAL);
        return nullptr;
    }
    DIR *dir = reinterpret_cast<DIR *>(static_cast<uintptr_t>(dirPtr));
    std::vector<std::string> names;
    names.reserve(static_cast<size_t>(maxEntries < 256 ? maxEntries : 256));
    while (static_cast<jint>(names.size()) < maxEntries) {
        errno = 0;
        struct dirent *ent = readdir(dir);
        if (ent == nullptr) {
            if (errno != 0) {
                set_out_errno(env, outErrno, errno);
                return nullptr;
            }
            break;
        }
        const char *dname = ent->d_name;
        if (dname[0] == '.' && (dname[1] == '\0' || (dname[1] == '.' && dname[2] == '\0'))) {
            continue;
        }
        names.emplace_back(dname);
    }
    jclass byteArrayClass = env->FindClass("[B");
    if (byteArrayClass == nullptr) {
        set_out_errno(env, outErrno, ENOMEM);
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(names.size()), byteArrayClass, nullptr);
    env->DeleteLocalRef(byteArrayClass);
    if (result == nullptr) {
        set_out_errno(env, outErrno, ENOMEM);
        return nullptr;
    }
    for (size_t i = 0; i < names.size(); ++i) {
        const std::string &n = names[i];
        jbyteArray item = env->NewByteArray(static_cast<jsize>(n.size()));
        if (item == nullptr) {
            set_out_errno(env, outErrno, ENOMEM);
            return nullptr;
        }
        if (!n.empty()) {
            env->SetByteArrayRegion(item, 0, static_cast<jsize>(n.size()), reinterpret_cast<const jbyte *>(n.data()));
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
        if (env->ExceptionCheck()) {
            set_out_errno(env, outErrno, EIO);
            return nullptr;
        }
    }
    set_out_errno(env, outErrno, 0);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRootfsJni_closeDirStream(
        JNIEnv *,
        jclass,
        jlong dirPtr) {
    if (dirPtr == 0) return -EINVAL;
    DIR *dir = reinterpret_cast<DIR *>(static_cast<uintptr_t>(dirPtr));
    return closedir(dir) == 0 ? 0 : neg_errno(errno);
}

#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/signalfd.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>
#include <vector>

#define LOG_TAG "RikkaWorkspacePty"

static char *copy_java_string(JNIEnv *env, jstring value) {
    if (value == nullptr) return nullptr;
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return nullptr;
    char *copy = strdup(chars);
    env->ReleaseStringUTFChars(value, chars);
    if (copy == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "strdup failed (out of memory)");
    }
    return copy;
}

static std::vector<char *> copy_java_string_array(JNIEnv *env, jobjectArray values) {
    std::vector<char *> result;
    if (values == nullptr) return result;
    const jsize length = env->GetArrayLength(values);
    result.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; i++) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        // nullptr 元素 (null jstring 或 strdup 失败) 不能进 vector:
        // execve 会把 nullptr 当作数组结束符, 提前截断 argv/envp
        char *copy = copy_java_string(env, value);
        if (copy != nullptr) {
            result.push_back(copy);
        }
        env->DeleteLocalRef(value);
    }
    return result;
}

static void free_string_vector(std::vector<char *> &values) {
    for (char *value: values) {
        free(value);
    }
    values.clear();
}

static int open_pty_master(char *slave_name, size_t slave_name_size) {
    const int master = posix_openpt(O_RDWR | O_CLOEXEC);
    if (master < 0) return -1;
    if (grantpt(master) != 0 || unlockpt(master) != 0 || ptsname_r(master, slave_name, slave_name_size) != 0) {
        close(master);
        return -1;
    }
    return master;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspacePtyJni_createSubprocess(
        JNIEnv *env,
        jclass,
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processId,
        jint rows,
        jint columns) {
    char slave_name[128] = {};
    const int master = open_pty_master(slave_name, sizeof(slave_name));
    if (master < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "open pty failed: %s", strerror(errno));
        return -1;
    }

    char *command = copy_java_string(env, cmd);
    if (command == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "command string is null");
        close(master);
        return -1;
    }
    char *working_dir = copy_java_string(env, cwd);
    std::vector<char *> java_args = copy_java_string_array(env, args);
    std::vector<char *> java_env = copy_java_string_array(env, envVars);

    std::vector<char *> argv;
    argv.reserve(java_args.size() + 2);
    argv.push_back(command);
    for (char *arg: java_args) {
        argv.push_back(arg);
    }
    argv.push_back(nullptr);

    java_env.push_back(nullptr);

    const pid_t pid = fork();
    if (pid < 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "fork failed: %s", strerror(errno));
        close(master);
        free(command);
        free(working_dir);
        free_string_vector(java_args);
        free_string_vector(java_env);
        return -1;
    }

    if (pid == 0) {
        setsid();
        const int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);

        winsize size = {};
        size.ws_row = static_cast<unsigned short>(rows);
        size.ws_col = static_cast<unsigned short>(columns);
        ioctl(slave, TIOCSWINSZ, &size);

        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close(master);

        if (working_dir != nullptr && working_dir[0] != '\0') {
            if (chdir(working_dir) != 0) _exit(127);
        }

        execve(command, argv.data(), java_env.data());
        _exit(127);
    }

    if (processId != nullptr) {
        jint process_ids[1] = {static_cast<jint>(pid)};
        env->SetIntArrayRegion(processId, 0, 1, process_ids);
    }

    free(command);
    free(working_dir);
    free_string_vector(java_args);
    free_string_vector(java_env);
    return master;
}

extern "C" JNIEXPORT void JNICALL
Java_me_rerere_workspace_WorkspacePtyJni_setPtyWindowSize(
        JNIEnv *,
        jclass,
        jint fd,
        jint rows,
        jint columns) {
    winsize size = {};
    size.ws_row = static_cast<unsigned short>(rows);
    size.ws_col = static_cast<unsigned short>(columns);
    ioctl(fd, TIOCSWINSZ, &size);
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspacePtyJni_waitFor(JNIEnv *, jclass, jint pid) {
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return status;
}

static bool write_all_fd(int fd, const void *buf, size_t len) {
    const auto *ptr = static_cast<const unsigned char *>(buf);
    size_t remaining = len;
    while (remaining > 0) {
        const ssize_t written = write(fd, ptr, remaining);
        if (written < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        ptr += written;
        remaining -= static_cast<size_t>(written);
    }
    return true;
}

static bool read_all_fd(int fd, void *buf, size_t len, size_t *bytes_read) {
    auto *ptr = static_cast<unsigned char *>(buf);
    size_t total = 0;
    while (total < len) {
        const ssize_t n = read(fd, ptr + total, len - total);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (bytes_read != nullptr) *bytes_read = total;
            return false;
        }
        if (n == 0) {
            break;
        }
        total += static_cast<size_t>(n);
    }
    if (bytes_read != nullptr) *bytes_read = total;
    return true;
}

static int exit_code_from_wait_status(int status) {
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

static void kill_and_reap_proot(pid_t proot_pid) {
    int status = 0;
    // Reap first if already exited; otherwise proot_pid is still our unreaped child so its PID cannot be reused.
    const pid_t early = waitpid(proot_pid, &status, WNOHANG);
    if (early == proot_pid) {
        _exit(exit_code_from_wait_status(status));
    }
    kill(proot_pid, SIGKILL);
    while (true) {
        const pid_t r = waitpid(proot_pid, &status, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r == proot_pid) {
            _exit(exit_code_from_wait_status(status));
        }
        _exit(137);
    }
}

struct BackgroundSupervisorHandshake {
    jint proot_pid;
    jint err_no;
};

struct KernelLinuxDirent64 {
    uint64_t d_ino;
    int64_t d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[1];
};

// Direct close(2) syscall for post-fork child processes: strictly async-signal-safe and bypasses
// Bionic fdsan ownership assertions (Android 10+) on inherited parent FDs and reused FD numbers.
static void raw_close_fd(int fd) {
    if (fd >= 0) {
        syscall(SYS_close, fd);
    }
}

static bool parse_nonneg_fd_name(const char *name, int *out_fd) {
    if (name == nullptr || name[0] == '\0') return false;
    long value = 0;
    for (const char *p = name; *p != '\0'; ++p) {
        if (*p < '0' || *p > '9') return false;
        if (value > (INT_MAX - (*p - '0')) / 10) return false;
        value = value * 10 + (*p - '0');
    }
    *out_fd = static_cast<int>(value);
    return true;
}

static bool relocate_fd_above_stdio(int *fd) {
    if (*fd < 0 || *fd > STDERR_FILENO) return true;
    const int moved = fcntl(*fd, F_DUPFD_CLOEXEC, STDERR_FILENO + 1);
    if (moved < 0) return false;
    raw_close_fd(*fd);
    *fd = moved;
    return true;
}

static void close_inherited_fds_except(int keep1, int keep2, int keep3) {
    auto is_kept = [&](int fd) {
        return fd == keep1 || fd == keep2 || fd == keep3;
    };

    const int dir_fd = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir_fd >= 0) {
        alignas(8) unsigned char buf[4096];
        for (int pass = 0; pass < 4; ++pass) {
            if (pass > 0 && lseek(dir_fd, 0, SEEK_SET) < 0) {
                break;
            }
            bool closed_any = false;
            while (true) {
                const long nread = syscall(SYS_getdents64, dir_fd, buf, sizeof(buf));
                if (nread < 0) {
                    if (errno == EINTR) continue;
                    break;
                }
                if (nread == 0) break;

                long pos = 0;
                while (pos + static_cast<long>(offsetof(KernelLinuxDirent64, d_name)) < nread) {
                    const auto *entry = reinterpret_cast<const KernelLinuxDirent64 *>(buf + pos);
                    if (entry->d_reclen == 0 || pos + entry->d_reclen > nread) break;
                    int fd = -1;
                    if (parse_nonneg_fd_name(entry->d_name, &fd) && fd != dir_fd && !is_kept(fd)) {
                        raw_close_fd(fd);
                        closed_any = true;
                    }
                    pos += entry->d_reclen;
                }
            }
            if (!closed_any) break;
        }
        raw_close_fd(dir_fd);
        return;
    }

    int max_fd = 4096;
    struct rlimit rl = {};
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_cur != RLIM_INFINITY && rl.rlim_cur > 0) {
        const rlim_t capped = rl.rlim_cur > 65536 ? 65536 : rl.rlim_cur;
        max_fd = static_cast<int>(capped);
    }
    for (int fd = 0; fd < max_fd; ++fd) {
        if (!is_kept(fd)) {
            raw_close_fd(fd);
        }
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceBackgroundJni_createBackgroundSupervisor(
        JNIEnv *env,
        jclass,
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray outResult) {
    if (outResult == nullptr || env->GetArrayLength(outResult) < 4) {
        return -EINVAL;
    }

    char *command = copy_java_string(env, cmd);
    if (command == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "background command string is null");
        return -EINVAL;
    }
    char *working_dir = copy_java_string(env, cwd);
    std::vector<char *> java_args = copy_java_string_array(env, args);
    std::vector<char *> java_env = copy_java_string_array(env, envVars);

    std::vector<char *> argv;
    argv.reserve(java_args.size() + 2);
    argv.push_back(command);
    for (char *arg: java_args) {
        argv.push_back(arg);
    }
    argv.push_back(nullptr);
    java_env.push_back(nullptr);

    int ctrl_pipe[2] = {-1, -1};
    int out_pipe[2] = {-1, -1};
    int ready_pipe[2] = {-1, -1};

    auto cleanup_parent = [&]() {
        if (ctrl_pipe[0] >= 0) close(ctrl_pipe[0]);
        if (ctrl_pipe[1] >= 0) close(ctrl_pipe[1]);
        if (out_pipe[0] >= 0) close(out_pipe[0]);
        if (out_pipe[1] >= 0) close(out_pipe[1]);
        if (ready_pipe[0] >= 0) close(ready_pipe[0]);
        if (ready_pipe[1] >= 0) close(ready_pipe[1]);
        free(command);
        free(working_dir);
        free_string_vector(java_args);
        free_string_vector(java_env);
    };

    if (pipe2(ctrl_pipe, O_CLOEXEC) != 0 ||
        pipe2(out_pipe, O_CLOEXEC) != 0 ||
        pipe2(ready_pipe, O_CLOEXEC) != 0) {
        const int err = errno != 0 ? errno : EIO;
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "background pipe2 failed: %s", strerror(err));
        cleanup_parent();
        return -err;
    }

    const pid_t supervisor_pid = fork();
    if (supervisor_pid < 0) {
        const int err = errno != 0 ? errno : EAGAIN;
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "background supervisor fork failed: %s", strerror(err));
        cleanup_parent();
        return -err;
    }

    if (supervisor_pid == 0) {
        // Strictly async-signal-safe syscalls only inside forked supervisor process.
        // Close unused pipe ends first to free FD slots, relocate kept pipes above stdio, then close
        // every other inherited FD so this resident process never leaks parent sockets/PTYs/pipes.
        raw_close_fd(ctrl_pipe[1]);
        raw_close_fd(out_pipe[0]);
        raw_close_fd(ready_pipe[0]);

        if (!relocate_fd_above_stdio(&ctrl_pipe[0]) ||
            !relocate_fd_above_stdio(&out_pipe[1]) ||
            !relocate_fd_above_stdio(&ready_pipe[1])) {
            BackgroundSupervisorHandshake hs = {-1, errno != 0 ? errno : EMFILE};
            write_all_fd(ready_pipe[1], &hs, sizeof(hs));
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(ctrl_pipe[0]);
            raw_close_fd(out_pipe[1]);
            _exit(127);
        }

        close_inherited_fds_except(ctrl_pipe[0], out_pipe[1], ready_pipe[1]);

        const int supervisor_null = open("/dev/null", O_RDWR);
        if (supervisor_null >= 0) {
            if (supervisor_null != STDIN_FILENO) dup2(supervisor_null, STDIN_FILENO);
            if (supervisor_null != STDOUT_FILENO) dup2(supervisor_null, STDOUT_FILENO);
            if (supervisor_null != STDERR_FILENO) dup2(supervisor_null, STDERR_FILENO);
            if (supervisor_null > STDERR_FILENO) raw_close_fd(supervisor_null);
        }

        struct sigaction dfl_sa = {};
        dfl_sa.sa_handler = SIG_DFL;
        sigemptyset(&dfl_sa.sa_mask);
        dfl_sa.sa_flags = 0;
        sigaction(SIGCHLD, &dfl_sa, nullptr);

        // Ignore SIGPIPE in supervisor so a sudden App death during handshake returns EPIPE instead of killing supervisor before cleanup.
        struct sigaction ign_sa = {};
        ign_sa.sa_handler = SIG_IGN;
        sigemptyset(&ign_sa.sa_mask);
        ign_sa.sa_flags = 0;
        sigaction(SIGPIPE, &ign_sa, nullptr);

        sigset_t watch_mask;
        sigset_t old_mask;
        sigemptyset(&watch_mask);
        sigaddset(&watch_mask, SIGCHLD);
        sigaddset(&watch_mask, SIGTERM);
        sigprocmask(SIG_BLOCK, &watch_mask, &old_mask);

        const int sfd = signalfd(-1, &watch_mask, SFD_NONBLOCK | SFD_CLOEXEC);
        if (sfd < 0) {
            BackgroundSupervisorHandshake hs = {-1, errno != 0 ? errno : EIO};
            write_all_fd(ready_pipe[1], &hs, sizeof(hs));
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(ctrl_pipe[0]);
            raw_close_fd(out_pipe[1]);
            _exit(127);
        }

        int exec_err_pipe[2] = {-1, -1};
        if (pipe2(exec_err_pipe, O_CLOEXEC) != 0) {
            BackgroundSupervisorHandshake hs = {-1, errno != 0 ? errno : EIO};
            write_all_fd(ready_pipe[1], &hs, sizeof(hs));
            raw_close_fd(sfd);
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(ctrl_pipe[0]);
            raw_close_fd(out_pipe[1]);
            _exit(127);
        }

        const pid_t proot_pid = fork();
        if (proot_pid < 0) {
            BackgroundSupervisorHandshake hs = {-1, errno != 0 ? errno : EAGAIN};
            write_all_fd(ready_pipe[1], &hs, sizeof(hs));
            raw_close_fd(exec_err_pipe[0]);
            raw_close_fd(exec_err_pipe[1]);
            raw_close_fd(sfd);
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(ctrl_pipe[0]);
            raw_close_fd(out_pipe[1]);
            _exit(127);
        }

        if (proot_pid == 0) {
            // Restore normal signal mask and default SIGPIPE disposition for PRoot & guest commands.
            sigaction(SIGPIPE, &dfl_sa, nullptr);
            sigprocmask(SIG_SETMASK, &old_mask, nullptr);

            raw_close_fd(exec_err_pipe[0]);
            raw_close_fd(sfd);
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(ctrl_pipe[0]);

            setpgid(0, 0);

            const int dev_null = open("/dev/null", O_RDONLY);
            if (dev_null >= 0) {
                if (dev_null != STDIN_FILENO) dup2(dev_null, STDIN_FILENO);
                if (dev_null > STDERR_FILENO) raw_close_fd(dev_null);
            } else {
                raw_close_fd(STDIN_FILENO);
            }

            if (dup2(out_pipe[1], STDOUT_FILENO) < 0 || dup2(out_pipe[1], STDERR_FILENO) < 0) {
                const int err = errno != 0 ? errno : EIO;
                write_all_fd(exec_err_pipe[1], &err, sizeof(err));
                raw_close_fd(exec_err_pipe[1]);
                _exit(127);
            }
            if (out_pipe[1] > STDERR_FILENO) {
                raw_close_fd(out_pipe[1]);
            }

            if (working_dir != nullptr && working_dir[0] != '\0') {
                if (chdir(working_dir) != 0) {
                    const int err = errno != 0 ? errno : ENOENT;
                    write_all_fd(exec_err_pipe[1], &err, sizeof(err));
                    raw_close_fd(exec_err_pipe[1]);
                    _exit(127);
                }
            }

            execve(command, argv.data(), java_env.data());
            const int err = errno != 0 ? errno : ENOEXEC;
            write_all_fd(exec_err_pipe[1], &err, sizeof(err));
            raw_close_fd(exec_err_pipe[1]);
            _exit(127);
        }

        // Supervisor does not hold out_pipe write end so App sees EOF immediately when PRoot exits.
        raw_close_fd(out_pipe[1]);
        raw_close_fd(exec_err_pipe[1]);

        int exec_err = 0;
        size_t err_bytes = 0;
        read_all_fd(exec_err_pipe[0], &exec_err, sizeof(exec_err), &err_bytes);
        raw_close_fd(exec_err_pipe[0]);

        if (err_bytes > 0) {
            BackgroundSupervisorHandshake hs = {-1, exec_err != 0 ? exec_err : ENOEXEC};
            write_all_fd(ready_pipe[1], &hs, sizeof(hs));
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(sfd);
            raw_close_fd(ctrl_pipe[0]);
            int status = 0;
            while (waitpid(proot_pid, &status, 0) < 0 && errno == EINTR) {}
            _exit(127);
        }

        BackgroundSupervisorHandshake hs = {static_cast<jint>(proot_pid), 0};
        if (!write_all_fd(ready_pipe[1], &hs, sizeof(hs))) {
            raw_close_fd(ready_pipe[1]);
            raw_close_fd(sfd);
            raw_close_fd(ctrl_pipe[0]);
            kill_and_reap_proot(proot_pid);
        }
        raw_close_fd(ready_pipe[1]);

        struct pollfd pfds[2] = {};
        pfds[0].fd = ctrl_pipe[0];
        pfds[0].events = POLLIN;
        pfds[1].fd = sfd;
        pfds[1].events = POLLIN;

        int status = 0;
        while (true) {
            const pid_t reaped = waitpid(proot_pid, &status, WNOHANG);
            if (reaped == proot_pid) {
                raw_close_fd(sfd);
                raw_close_fd(ctrl_pipe[0]);
                _exit(exit_code_from_wait_status(status));
            }
            if (reaped < 0 && errno != EINTR) {
                raw_close_fd(sfd);
                raw_close_fd(ctrl_pipe[0]);
                _exit(1);
            }

            const int poll_rc = poll(pfds, 2, -1);
            if (poll_rc < 0) {
                if (errno == EINTR) continue;
                raw_close_fd(sfd);
                raw_close_fd(ctrl_pipe[0]);
                kill_and_reap_proot(proot_pid);
            }

            if (pfds[1].revents & POLLIN) {
                struct signalfd_siginfo info = {};
                bool got_term = false;
                while (read(sfd, &info, sizeof(info)) == static_cast<ssize_t>(sizeof(info))) {
                    if (info.ssi_signo == SIGTERM) {
                        got_term = true;
                    }
                }
                const pid_t done = waitpid(proot_pid, &status, WNOHANG);
                if (done == proot_pid) {
                    raw_close_fd(sfd);
                    raw_close_fd(ctrl_pipe[0]);
                    _exit(exit_code_from_wait_status(status));
                }
                if (got_term) {
                    raw_close_fd(sfd);
                    raw_close_fd(ctrl_pipe[0]);
                    kill_and_reap_proot(proot_pid);
                }
            }

            if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL)) {
                unsigned char cmd_byte = 0;
                const ssize_t n = (pfds[0].revents & POLLIN) ? read(ctrl_pipe[0], &cmd_byte, 1) : 0;
                if (n <= 0 || cmd_byte == 'K') {
                    raw_close_fd(sfd);
                    raw_close_fd(ctrl_pipe[0]);
                    kill_and_reap_proot(proot_pid);
                }
            }
        }
    }

    // Parent (App) process.
    close(ctrl_pipe[0]);
    ctrl_pipe[0] = -1;
    close(out_pipe[1]);
    out_pipe[1] = -1;
    close(ready_pipe[1]);
    ready_pipe[1] = -1;

    BackgroundSupervisorHandshake hs = {-1, EIO};
    size_t hs_bytes = 0;
    const bool read_ok = read_all_fd(ready_pipe[0], &hs, sizeof(hs), &hs_bytes);
    close(ready_pipe[0]);
    ready_pipe[0] = -1;

    if (!read_ok || hs_bytes != sizeof(hs) || hs.proot_pid <= 0) {
        const int err = hs.err_no != 0 ? hs.err_no : EIO;
        close(ctrl_pipe[1]);
        ctrl_pipe[1] = -1;
        close(out_pipe[0]);
        out_pipe[0] = -1;
        int status = 0;
        while (waitpid(supervisor_pid, &status, 0) < 0 && errno == EINTR) {}
        cleanup_parent();
        return -err;
    }

    jint result[4] = {
        static_cast<jint>(supervisor_pid),
        hs.proot_pid,
        static_cast<jint>(ctrl_pipe[1]),
        static_cast<jint>(out_pipe[0]),
    };
    env->SetIntArrayRegion(outResult, 0, 4, result);

    // Ownership of ctrl_pipe[1] and out_pipe[0] transferred to Java caller.
    ctrl_pipe[1] = -1;
    out_pipe[0] = -1;
    cleanup_parent();
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceBackgroundJni_waitForSupervisor(JNIEnv *, jclass, jint pid) {
    int status = 0;
    while (true) {
        const pid_t r = waitpid(pid, &status, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) return -1;
        return exit_code_from_wait_status(status);
    }
}

// SPDX-License-Identifier: Apache-2.0
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

enum { CHILD_FDS = 7, BROKER_REPLY_FD = 7, CANCEL_FD = 7, DESCRIPTOR_COUNT = 8, MAX_ARG_BYTES = 65536 };

static int reap(pid_t pid, int result) {
    // The leader remains waitable until signalled, preventing PID/group reuse.
    if (kill(-pid, SIGKILL) < 0 && errno != ESRCH && result == 0) result = -errno;
    int status;
    pid_t observed;
    do {
        observed = waitpid(pid, &status, 0);
    } while (observed < 0 && errno == EINTR);
    if (observed < 0) return -errno;
    if (result != 0) return result;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    return WIFSIGNALED(status) ? 128 + WTERMSIG(status) : -EIO;
}

static int supervise(pid_t pid, struct pollfd *cancel) {
    struct timespec deadline;
    if (clock_gettime(CLOCK_MONOTONIC, &deadline) < 0) return reap(pid, -errno);
    deadline.tv_sec += 60;
    for (;;) {
        int readiness = poll(cancel, 1, 20);
        if (readiness > 0) return reap(pid, -ECANCELED);
        if (readiness < 0 && errno != EINTR) return reap(pid, -errno);
        siginfo_t child = {0};
        if (waitid(P_PID, (id_t)pid, &child, WEXITED | WNOHANG | WNOWAIT) == 0) {
            if (child.si_pid == pid) return reap(pid, 0);
        } else if (errno != EINTR) {
            // Do not signal a PID whose owned leader was already reaped.
            if (errno == ECHILD) return -ECHILD;
            return reap(pid, -errno);
        }
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) < 0) return reap(pid, -errno);
        if (now.tv_sec > deadline.tv_sec ||
                (now.tv_sec == deadline.tv_sec && now.tv_nsec >= deadline.tv_nsec)) {
            return reap(pid, -ETIMEDOUT);
        }
    }
}

// JNI's GetStringUTFChars uses modified UTF-8; argv needs ordinary UTF-8.
static int utf8(JNIEnv *env, jstring string, char **out) {
    if (string == NULL) return -EINVAL;
    jsize length = (*env)->GetStringLength(env, string);
    if (length >= MAX_ARG_BYTES) return -E2BIG;
    const jchar *chars = (*env)->GetStringChars(env, string, NULL);
    if (chars == NULL) return -ENOMEM;
    char *value = malloc((size_t)length * 3 + 1);
    int result = -ENOMEM;
    if (value != NULL) {
        char *end = value;
        result = -EINVAL;
        for (jsize i = 0; i < length; i++) {
            unsigned code = chars[i];
            if (code == 0 || (code >= 0xdc00 && code <= 0xdfff)) goto release;
            if (code >= 0xd800 && code <= 0xdbff) {
                if (++i == length || chars[i] < 0xdc00 || chars[i] > 0xdfff) goto release;
                code = 0x10000 + ((code - 0xd800) << 10) + (chars[i] - 0xdc00);
            }
            if (code < 0x80) {
                *end++ = (char)code;
            } else {
                if (code < 0x800) {
                    *end++ = (char)(0xc0 | (code >> 6));
                } else {
                    if (code >= 0x10000) {
                        *end++ = (char)(0xf0 | (code >> 18));
                        *end++ = (char)(0x80 | ((code >> 12) & 0x3f));
                    } else {
                        *end++ = (char)(0xe0 | (code >> 12));
                    }
                    *end++ = (char)(0x80 | ((code >> 6) & 0x3f));
                }
                *end++ = (char)(0x80 | (code & 0x3f));
            }
        }
        if (end - value >= MAX_ARG_BYTES) {
            result = -E2BIG;
        } else {
            *end = '\0';
            *out = value;
            result = 0;
        }
    }
release:
    (*env)->ReleaseStringChars(env, string, chars);
    if (result != 0) free(value);
    return result;
}

static int validate_paths(const char *guard, const char *node) {
    Dl_info library;
    if (!dladdr((const void *)validate_paths, &library) || library.dli_fname[0] != '/') return -ENOEXEC;
    const char *base = strrchr(library.dli_fname, '/') + 1;
    size_t directory_length = (size_t)(base - library.dli_fname);
    if (strcmp(base, "libskill_launcher.so") ||
        strncmp(guard, library.dli_fname, directory_length) ||
        strncmp(node, library.dli_fname, directory_length) ||
        strcmp(guard + directory_length, "libskill_guard.so") ||
        strcmp(node + directory_length, "libskill_node.so")) return -EACCES;
    return 0;
}

static int validate_fd(int fd, int mode, int regular) {
    struct stat status;
    if (fstat(fd, &status) < 0) return -errno;
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0) return -errno;
    if ((flags & O_ACCMODE) != mode || (flags & O_PATH) ||
        (regular ? !S_ISREG(status.st_mode) : !S_ISFIFO(status.st_mode))) return -EACCES;
    return 0;
}

static int spawn_node(pid_t *pid, char *const argv[], const jint descriptors[]) {
    char parent[64];
    snprintf(parent, sizeof(parent), "LUMYNOID_SKILL_PARENT=%ld", (long)getpid());
    char *environment[] = {parent, NULL};
    posix_spawn_file_actions_t actions;
    int error = posix_spawn_file_actions_init(&actions);
    if (error) return -error;
    // Keep the reply pipe off stdin: Node initializes stdio as nonblocking streams.
    error = posix_spawn_file_actions_addclose(&actions, descriptors[CANCEL_FD]);
    if (!error) error = posix_spawn_file_actions_addopen(&actions, STDIN_FILENO, "/dev/null", O_RDONLY, 0);
    int staged[CHILD_FDS] = {0};
    for (int target = 0; !error && target < CHILD_FDS; target++) {
        if (target != STDERR_FILENO) {
            staged[target] = fcntl(descriptors[target], F_DUPFD_CLOEXEC, DESCRIPTOR_COUNT);
            if (staged[target] < 0) {
                error = errno;
                break;
            }
        }
        int from = target == STDERR_FILENO ? staged[STDOUT_FILENO] : staged[target];
        int destination = target == STDIN_FILENO ? BROKER_REPLY_FD : target;
        error = posix_spawn_file_actions_adddup2(&actions, from, destination);
    }
    if (!error) {
        posix_spawnattr_t attributes;
        error = posix_spawnattr_init(&attributes);
        if (!error) {
            sigset_t empty;
            sigemptyset(&empty);
            error = posix_spawnattr_setsigmask(&attributes, &empty);
            if (!error) error = posix_spawnattr_setpgroup(&attributes, 0);
            if (!error) error = posix_spawnattr_setflags(&attributes, POSIX_SPAWN_SETPGROUP | POSIX_SPAWN_SETSIGMASK);
            if (!error) error = posix_spawn(pid, argv[0], &actions, &attributes, argv, environment);
            posix_spawnattr_destroy(&attributes);
        }
    }
    posix_spawn_file_actions_destroy(&actions);
    for (int i = 0; i < CHILD_FDS; i++) {
        if (staged[i] >= DESCRIPTOR_COUNT) close(staged[i]);
    }
    return -error;
}

JNIEXPORT jint JNICALL
Java_dev_lusalhi_lumynoid_userland_skill_SkillRuntimeService_launch(
        JNIEnv *env, jobject service, jstring guard, jstring node, jstring bootstrap, jstring spec,
        jintArray external_fds) {
    (void)service;
    if (!external_fds || (*env)->GetArrayLength(env, external_fds) != DESCRIPTOR_COUNT) return -EBADF;
    jint descriptors[DESCRIPTOR_COUNT];
    (*env)->GetIntArrayRegion(env, external_fds, 0, DESCRIPTOR_COUNT, descriptors);
    if ((*env)->ExceptionCheck(env)) return -EINVAL;
    if (descriptors[CANCEL_FD] < CHILD_FDS || descriptors[STDOUT_FILENO] != descriptors[STDERR_FILENO]) return -EBADF;
    for (int i = 0; i < DESCRIPTOR_COUNT; i++) {
        if (i == STDERR_FILENO) continue;
        for (int j = 0; j < i; j++) {
            if (descriptors[j] == descriptors[i]) return -EBADF;
        }
        int mode = i == STDOUT_FILENO || i == 6 ? O_WRONLY : O_RDONLY;
        int result = validate_fd(descriptors[i], mode, i >= 3 && i <= 5);
        if (result != 0) return result;
    }
    struct pollfd cancel = {.fd = descriptors[CANCEL_FD], .events = POLLIN};
    int readiness;
    do {
        readiness = poll(&cancel, 1, 0);
    } while (readiness < 0 && errno == EINTR);
    if (readiness != 0) return readiness > 0 ? -ECANCELED : -errno;

    jstring strings[] = {guard, node, bootstrap, spec};
    char *values[4] = {NULL};
    int result = 0;
    for (size_t i = 0; i < sizeof(strings) / sizeof(strings[0]) && result == 0; i++) {
        result = utf8(env, strings[i], &values[i]);
    }
    pid_t pid;
    if (result == 0) result = validate_paths(values[0], values[1]);
    if (result == 0) {
        char *argv[] = {values[1], "--jitless", "--no-addons", "--no-warnings", "--eval", values[2], "--", values[3], NULL};
        result = spawn_node(&pid, argv, descriptors);
    }
    for (size_t i = 0; i < sizeof(values) / sizeof(values[0]); i++) free(values[i]);
    return result == 0 ? supervise(pid, &cancel) : result;
}

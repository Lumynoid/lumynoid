// SPDX-License-Identifier: Apache-2.0
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/sched.h>
#include <linux/seccomp.h>
#include <linux/sockios.h>
#include <signal.h>
#include <stddef.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#define DENY(error) BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (error))
#define DENY_SYSCALL(nr) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (nr), 0, 1), DENY(EPERM)
#define LOAD_ARG0 BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0]))
#define ALLOW BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)

static int close_inherited_fds(void) {
    DIR *directory = opendir("/proc/self/fd");
    if (directory == NULL) return -1;
    int listing = dirfd(directory);
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(directory);
        if (entry == NULL) break;
        if (entry->d_name[0] == '.') continue;
        int fd = atoi(entry->d_name);
        if (fd > 7 && fd != listing && close(fd) < 0 && errno != EINTR) {
            closedir(directory);
            return -1;
        }
    }
    int error = errno;
    return closedir(directory) == 0 && error == 0 ? 0 : -1;
}

static int seal_process(pid_t tgid) {
    // App-isolated UID and SELinux are the filesystem/Android sandbox. This layer
    // removes transports and process creation even if skill code bypasses JS APIs.
    const unsigned thread_flags = CLONE_VM | CLONE_FS | CLONE_FILES | CLONE_SIGHAND |
        CLONE_THREAD | CLONE_SYSVSEM | CLONE_SETTLS | CLONE_PARENT_SETTID |
        CLONE_CHILD_CLEARTID | CLONE_CHILD_SETTID;
    struct sock_filter instructions[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        DENY_SYSCALL(__NR_socket),
        DENY_SYSCALL(__NR_socketpair),
        DENY_SYSCALL(__NR_bind),
        DENY_SYSCALL(__NR_listen),
        DENY_SYSCALL(__NR_accept),
        DENY_SYSCALL(__NR_accept4),
        DENY_SYSCALL(__NR_connect),
        DENY_SYSCALL(__NR_sendto),
        DENY_SYSCALL(__NR_recvfrom),
        DENY_SYSCALL(__NR_sendmsg),
        DENY_SYSCALL(__NR_recvmsg),
        DENY_SYSCALL(__NR_sendmmsg),
        DENY_SYSCALL(__NR_recvmmsg),
        DENY_SYSCALL(__NR_shutdown),
        DENY_SYSCALL(__NR_io_uring_setup),
        DENY_SYSCALL(__NR_io_uring_enter),
        DENY_SYSCALL(__NR_io_uring_register),
        DENY_SYSCALL(__NR_seccomp),
        DENY_SYSCALL(__NR_perf_event_open),
        DENY_SYSCALL(__NR_execve),
        DENY_SYSCALL(__NR_execveat),
        DENY_SYSCALL(__NR_setsid),
        DENY_SYSCALL(__NR_setpgid),
        DENY_SYSCALL(__NR_unshare),
        DENY_SYSCALL(__NR_setns),
        DENY_SYSCALL(__NR_pidfd_open),
        DENY_SYSCALL(__NR_pidfd_getfd),
        DENY_SYSCALL(__NR_pidfd_send_signal),
        DENY_SYSCALL(__NR_ptrace),
        DENY_SYSCALL(__NR_process_vm_readv),
        DENY_SYSCALL(__NR_process_vm_writev),
        DENY_SYSCALL(__NR_tkill),
        DENY_SYSCALL(__NR_rt_sigqueueinfo),
        DENY_SYSCALL(__NR_bpf),
        DENY_SYSCALL(__NR_open_by_handle_at),
        // glibc/libuv callers that probe clone3 need ENOSYS to use the filtered clone ABI.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone3, 0, 1), DENY(ENOSYS),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_clone, 0, 8),
        LOAD_ARG0,
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, CLONE_THREAD, 0, 5),
        BPF_STMT(BPF_ALU | BPF_AND | BPF_K, ~thread_flags),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0]) + 4),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 0, 1),
        ALLOW,
        DENY(EPERM),
        // JITless Node already has all executable mappings needed by the runtime.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_mmap, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_mprotect, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_pkey_mprotect, 0, 4),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, PROT_EXEC, 1, 0),
        ALLOW,
        DENY(EPERM),
        // All signal syscalls that remain accept a positive, exact TGID only.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_kill, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_tgkill, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_rt_tgsigqueueinfo, 0, 4),
        LOAD_ARG0,
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (unsigned)tgid, 0, 1),
        ALLOW,
        DENY(EPERM),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl, 0, 7),
        LOAD_ARG0,
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_PDEATHSIG, 4, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_DUMPABLE, 3, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_PTRACER, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, PR_SET_MM, 1, 0),
        ALLOW,
        DENY(EPERM),
        // No external SIGIO recipients or alternate Android Binder transport.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_fcntl, 0, 10),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, F_SETOWN, 7, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, F_SETOWN_EX, 6, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, F_SETSIG, 5, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, F_NOTIFY, 4, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, F_SETFL, 0, 2),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[2])),
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, O_ASYNC, 1, 0),
        ALLOW,
        DENY(EPERM),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_ioctl, 0, 11),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[1])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, FIOSETOWN, 8, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SIOCSPGRP, 7, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TIOCSPGRP, 6, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TIOCSTI, 5, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, TIOCSIG, 4, 0),
        BPF_STMT(BPF_ALU | BPF_AND | BPF_K, 0xff00),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 'b' << 8, 2, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 'r' << 8, 1, 0),
        ALLOW,
        DENY(EPERM),
        ALLOW,
    };
    struct sock_fprog program = {
        .len = sizeof(instructions) / sizeof(instructions[0]),
        .filter = instructions,
    };
    if (prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) < 0) return -1;
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0L, 0L);
}

// The patched executable has a direct DT_NEEDED edge to this DSO. The trusted
// loader runs this before Node's main; no exec exception is needed in the filter.
__attribute__((constructor)) static void guard_node(void) {
    const char *value = getenv("LUMYNOID_SKILL_PARENT");
    char *end;
    long parent = value == NULL ? 0 : strtol(value, &end, 10);
    if (parent <= 1 || *end != '\0' || parent != getppid() ||
        prctl(PR_SET_PDEATHSIG, SIGKILL, 0L, 0L, 0L) < 0 || parent != getppid() ||
        prctl(PR_SET_DUMPABLE, 0L, 0L, 0L, 0L) < 0 || unsetenv("LUMYNOID_SKILL_PARENT") < 0 ||
        close_inherited_fds() < 0 ||
        // OpenSSL lazily opens the platform zlib by SONAME. Map that fixed dependency before sealing exec mappings.
        dlopen("libz.so", RTLD_NOW | RTLD_LOCAL) == NULL || seal_process(getpid()) < 0) {
        static const char message[] = "skill runtime guard could not establish isolation\n";
        (void)write(STDERR_FILENO, message, sizeof(message) - 1);
        _exit(125);
    }
}

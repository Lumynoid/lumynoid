// SPDX-License-Identifier: Apache-2.0
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <signal.h>
#include <sys/prctl.h>
#endif

#include <rvvm/rvvm.h>
#include <rvvm/rvvm_board.h>
#include <rvvm/rvvm_fdt.h>
#include "ns16550a.h"

#define MIB (UINT64_C(1024) * 1024)
#define RAM_SIZE (512 * MIB)
#define INITRD_OFFSET (128 * MIB)
#define KERNEL_OFFSET (2 * MIB)

extern const unsigned char firmware_start[], firmware_end[];
extern const unsigned char kernel_start[], kernel_end[];
extern const unsigned char initrd_start[], initrd_end[];

static size_t span(const unsigned char* start, const unsigned char* end) {
    return (uintptr_t)end - (uintptr_t)start;
}

static bool denied(const char* path, int access) {
    int fd = open(path, access | O_CLOEXEC | O_NOFOLLOW);
    if (fd >= 0) {
        close(fd);
        return false;
    }
    return errno == EACCES || errno == EPERM || errno == ENOENT;
}

static size_t console_write(chardev_t* device, const void* bytes, size_t size) {
    (void)device;
    ssize_t written;
    do {
        written = write(STDOUT_FILENO, bytes, size);
    } while (written < 0 && errno == EINTR);
    return written > 0 ? (size_t)written : 0;
}

static void address_property(rvvm_fdt_node_t* node, const char* name, uint64_t address) {
    uint32_t cells[] = {(uint32_t)(address >> 32), (uint32_t)address};
    rvvm_fdt_prop_set_cells(node, name, cells, 2);
}

static bool boot_images(rvvm_machine_t* guest) {
    uint64_t base = rvvm_get_opt(guest, RVVM_OPT_MEM_BASE);
    size_t firmware = span(firmware_start, firmware_end);
    size_t kernel = span(kernel_start, kernel_end);
    size_t initrd = span(initrd_start, initrd_end);
    if (!firmware || firmware > KERNEL_OFFSET || !kernel || kernel > INITRD_OFFSET - KERNEL_OFFSET
            || !initrd || initrd > RAM_SIZE / 2) return false;
    rvvm_fdt_node_t* chosen = rvvm_fdt_find(rvvm_get_fdt_root(guest), "chosen");
    if (!chosen || !rvvm_write_ram(guest, base, firmware_start, firmware)
            || !rvvm_write_ram(guest, base + KERNEL_OFFSET, kernel_start, kernel)
            || !rvvm_write_ram(guest, base + INITRD_OFFSET, initrd_start, initrd)) return false;
    address_property(chosen, "linux,initrd-start", base + INITRD_OFFSET);
    address_property(chosen, "linux,initrd-end", base + INITRD_OFFSET + initrd);
    rvvm_set_cmdline(guest, "console=ttyS0 rdinit=/init quiet panic=0");
    return true;
}

int main(int argc, char** argv) {
#ifdef __ANDROID__
    if (argc != 2) return 2;
    pid_t parent = getppid();
    if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGKILL, 0L, 0L, 0L) != 0 || getppid() != parent) {
        perror("Bind launcher lifetime to isolated service");
        return 2;
    }
#else
    if (argc > 2) return 2;
#endif
    setvbuf(stdout, NULL, _IONBF, 0);
    printf("RUNNER_UID=%lu\n", (unsigned long)getuid());
    if (argc == 2) {
        bool blocked_read = denied(argv[1], O_RDONLY);
        bool blocked_write = denied(argv[1], O_WRONLY);
        printf("PRIVATE_READ=%s\nPRIVATE_WRITE=%s\n", blocked_read ? "DENIED" : "NOT_DENIED",
               blocked_write ? "DENIED" : "NOT_DENIED");
        if (!blocked_read || !blocked_write) return 3;
    }

    rvvm_machine_t* guest = rvvm_create_machine(RAM_SIZE, 1, "rv64");
    if (!guest) return 4;
    rvvm_irq_dev_t* plic = rvvm_riscv_plic_init(guest, 0x0c000000);
    bool ready = plic && rvvm_riscv_clint_init(guest, 0x02000000) && rvvm_syscon_init(guest, 0x00100000)
            && boot_images(guest);
    chardev_t serial = {.write = console_write};
    if (ready) ready = rvvm_ns16550a_init(guest, &serial, 0x10000000, 0, plic, 10) != NULL;
    if (!ready || !rvvm_start_machine(guest)) {
        fputs("Guest boot setup failed\n", stderr);
        rvvm_free_machine(guest);
        return 5;
    }
    rvvm_run_eventloop();
    rvvm_free_machine(guest);
    return 0;
}

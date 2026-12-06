// SPDX-License-Identifier: Apache-2.0
.section .rodata,"a",%progbits
.balign 16
.global firmware_start, firmware_end, kernel_start, kernel_end, initrd_start, initrd_end
.hidden firmware_start, firmware_end, kernel_start, kernel_end, initrd_start, initrd_end
firmware_start:
.incbin "firmware.bin"
firmware_end:
.balign 16
kernel_start:
.incbin "kernel.bin"
kernel_end:
.balign 16
initrd_start:
.incbin "initramfs.gz"
initrd_end:
.section .note.GNU-stack,"",%progbits

/* Zero-dependency ARM64 Linux kernel EVIOCGRAB JNI shim for Android 15-17+ (16KB page aligned). */

/* Linux ARM64 syscall number for ioctl (asm-generic/unistd.h) */
#define SYS_IOCTL_AARCH64 29L
/* Linux input.h: _IOW('E', 0x90, int) == 0x40044590 */
#define EVIOCGRAB_REQ 0x40044590UL

static inline long raw_ioctl_aarch64(int fd, unsigned long req, unsigned long arg) {
    register long x0 __asm__("x0") = (long)fd;
    register long x1 __asm__("x1") = (long)req;
    register long x2 __asm__("x2") = (long)arg;
    register long x8 __asm__("x8") = SYS_IOCTL_AARCH64;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
}

/*
 * JNI entrypoint:
 *   package io.github.akane599.umbra.server;
 *   class PanelServer { private static native int nativeEvdevGrab(int fd, int grab); }
 * Returns 0 on success, or negative Linux errno (e.g. -16 EBUSY, -13 EACCES, -9 EBADF).
 */
__attribute__((visibility("default")))
int Java_io_github_akane599_umbra_server_PanelServer_nativeEvdevGrab(
    void *env, void *clazz, int fd, int grab
) {
    (void)env;
    (void)clazz;
    if (fd < 0) return -9; /* -EBADF */
    long rc = raw_ioctl_aarch64(fd, EVIOCGRAB_REQ, grab ? 1UL : 0UL);
    return (int)rc;
}

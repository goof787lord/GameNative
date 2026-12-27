/*
 * Preload for games installed with placeholder files (see OnDemandInstall.kt).
 *
 * A placeholder has its final size, no data, and the sticky bit. Before a process reads or maps one,
 * this library asks the app over an abstract unix socket to download the file, and waits. The app
 * writes into the same inode and then clears the bit, so descriptors that are already open stay valid.
 *
 * It hooks reads and not opens: wineserver opens files for every Wine process on one thread, and a
 * download there would stop them all. Wine reads in the thread that asked.
 *
 * GN_ONDEMAND_SOCKET  abstract socket name; without it the library passes everything through.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))
#define CONNECT_TRIES 50

static struct sockaddr_un g_addr;
static socklen_t g_addr_len; /* 0: disabled */

__attribute__((constructor)) static void ondemand_init(void)
{
    const char *name = getenv("GN_ONDEMAND_SOCKET");
    size_t len = name ? strlen(name) : 0;
    if (!len || len > sizeof(g_addr.sun_path) - 1) return;
    g_addr.sun_family = AF_UNIX;
    memcpy(g_addr.sun_path + 1, name, len);
    g_addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + len);
}

static int connect_app(void)
{
    for (int i = 0; i < CONNECT_TRIES; i++) {
        int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (s < 0) return -1;
        if (connect(s, (struct sockaddr *)&g_addr, g_addr_len) == 0) return s;
        close(s);
        struct timespec pause = {0, 100000000};
        nanosleep(&pause, NULL);
    }
    return -1;
}

/* Sends the path of fd and waits for the answer. Returns 1 once the file has its data. */
static int request(int fd)
{
    char link[32], path[4097];
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    ssize_t len = syscall(SYS_readlinkat, AT_FDCWD, link, path, sizeof(path) - 1);
    if (len <= 0) return 0;
    path[len++] = '\n';

    int s = connect_app();
    if (s < 0) return 0;
    int ok = 0;
    for (ssize_t done = 0; done < len;) {
        ssize_t n = send(s, path + done, (size_t)(len - done), MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) goto out;
        done += n;
    }
    char answer = 0;
    ssize_t n;
    do n = recv(s, &answer, 1, 0); while (n < 0 && errno == EINTR);
    ok = n == 1 && answer == '1';
out:
    close(s);
    return ok;
}

/* Returns 0 when fd can be read now, or -1 with errno set to EIO. */
static int ensure(int fd)
{
    struct stat st;
    if (!g_addr_len || fd < 0) return 0;
    int saved = errno;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & S_ISVTX) && !request(fd)) {
        errno = EIO;
        return -1;
    }
    errno = saved;
    return 0;
}

EXPORT ssize_t read(int fd, void *buf, size_t n)
{
    if (ensure(fd)) return -1;
    return syscall(SYS_read, fd, buf, n);
}

EXPORT ssize_t pread(int fd, void *buf, size_t n, off_t off)
{
    if (ensure(fd)) return -1;
    return syscall(SYS_pread64, fd, buf, n, off);
}

EXPORT ssize_t pread64(int fd, void *buf, size_t n, off64_t off)
{
    if (ensure(fd)) return -1;
    return syscall(SYS_pread64, fd, buf, n, off);
}

EXPORT ssize_t readv(int fd, const struct iovec *iov, int count)
{
    if (ensure(fd)) return -1;
    return syscall(SYS_readv, fd, iov, count);
}

EXPORT ssize_t preadv(int fd, const struct iovec *iov, int count, off_t off)
{
    if (ensure(fd)) return -1;
    return syscall(SYS_preadv, fd, iov, (long)count, (long)off, 0L);
}

EXPORT ssize_t preadv64(int fd, const struct iovec *iov, int count, off64_t off)
{
    return preadv(fd, iov, count, off);
}

EXPORT void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off)
{
    if (!(flags & MAP_ANONYMOUS) && ensure(fd)) return MAP_FAILED;
    /* dlsym can map memory itself, before the next mmap is known. */
    static __typeof__(&mmap) real;
    static __thread int resolving;
    if (!real && g_addr_len && !resolving) {
        resolving = 1;
        real = (__typeof__(&mmap))dlsym(RTLD_NEXT, "mmap");
        resolving = 0;
    }
    if (real) return real(addr, len, prot, flags, fd, off);
    return (void *)syscall(SYS_mmap, addr, len, prot, flags, fd, off);
}

EXPORT void *mmap64(void *addr, size_t len, int prot, int flags, int fd, off64_t off)
{
    return mmap(addr, len, prot, flags, fd, off);
}

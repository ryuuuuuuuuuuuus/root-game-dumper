/* Stand-in for a running game: loads libraries and holds Unity-style metadata in memory. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <unistd.h>

static void load(const char *dir, const char *name, int from_memfd) {
    char path[4096], fdpath[64];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    if (from_memfd) { /* maps then shows no .so name, like a library mapped from an APK */
        int in = open(path, O_RDONLY), fd = memfd_create("blob", 0);
        char buf[65536];
        ssize_t n;
        if (in < 0 || fd < 0) { perror("memfd"); exit(1); }
        while ((n = read(in, buf, sizeof buf)) > 0)
            if (write(fd, buf, n) != n) { perror("write"); exit(1); }
        snprintf(fdpath, sizeof fdpath, "/proc/self/fd/%d", fd);
    }
    if (!dlopen(from_memfd ? fdpath : path, RTLD_NOW)) { fprintf(stderr, "%s\n", dlerror()); exit(1); }
}

/* Header of (offset, size[, count]) tables, then patterned data. */
static void metadata(unsigned char *at, int version, int header, int entry, uint32_t data) {
    uint32_t off = header;
    *(uint32_t *)at = 0xFAB11BAF;
    *(uint32_t *)(at + 4) = version;
    for (int p = 8; p < header; p += entry) {
        uint32_t size = p == 8 ? data : 0;
        *(uint32_t *)(at + p) = off;
        *(uint32_t *)(at + p + 4) = size;
        off += size;
    }
    for (uint32_t i = 0; i < data; i++) at[header + i] = (unsigned char)(i * 7 + version);
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    load(argv[1], "libil2cpp.so", 0);
    load(argv[1], "hidden.bin", 1);
    load(argv[1], "evil.bin", 1);
    unsigned char *m = mmap(NULL, 1 << 20, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    metadata(m + 4096, 31, 256, 8, 5000);
    metadata(m + 65536, 39, 380, 12, 9000);
    printf("%lx %lx\n", (unsigned long)(m + 4096), (unsigned long)(m + 65536));
    fflush(stdout);
    pause();
    return 0;
}
